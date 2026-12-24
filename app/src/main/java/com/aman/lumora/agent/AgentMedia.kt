package com.aman.lumora.agent

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
import androidx.exifinterface.media.ExifInterface
import com.aman.lumora.Library
import com.aman.lumora.LibraryStore
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * One photo or video as agents see it. [id] is Lumora's stable key ("ms:123" for a photo, "ms:video:123" for a video),
 * the same key Lumora albums store.
 */
data class AgentItem(
    val id: String,
    val uri: Uri,
    val name: String,
    /** When it was taken, else added, in epoch seconds. */
    val dateSeconds: Long,
    val isVideo: Boolean,
    val mimeType: String,
    val sizeBytes: Long,
    val width: Int,
    val height: Int,
    val durationMs: Long,
    /** Android's folder, case kept, e.g. `DCIM/Camera`. */
    val relativePath: String,
    /** The phone album's name (the folder's name), e.g. `Camera`. */
    val albumName: String,
    /** The phone album's id, e.g. "device:-1739773001". */
    val albumKey: String,
    val isFavorite: Boolean,
    /** The media library's own date, which the search index uses to tell whether a file changed. */
    val indexDate: Long = dateSeconds,
    /** When the file reached the phone (downloaded, received or copied), in epoch seconds; 0 when unknown. */
    val addedSeconds: Long = 0L,
) {
    val isScreenshot: Boolean
        get() = relativePath.contains("screenshot", ignoreCase = true) || name.startsWith("Screenshot", ignoreCase = true)
}

/** The items in a date range, newest first, and how many more only reached the phone in it. */
class DateRange<T>(val items: List<T>, val arrivedOnly: Int)

/**
 * Keeps [items] dated from [start] (inclusive) to [end] (exclusive), either by when they were taken
 * or, with [byAdded], by when they reached the phone. A recording downloaded today can have been made
 * weeks ago, so a search by taken date also counts what arrived in the range but was taken outside it.
 */
fun <T> inDateRange(
    items: List<T>,
    taken: (T) -> Long,
    added: (T) -> Long,
    start: Long?,
    end: Long?,
    byAdded: Boolean,
): DateRange<T> {
    fun arrived(item: T) = added(item).takeIf { it > 0 } ?: taken(item)
    fun inRange(seconds: Long) = (start == null || seconds >= start) && (end == null || seconds < end)
    if (byAdded) return DateRange(items.filter { inRange(arrived(it)) }.sortedByDescending { arrived(it) }, 0)
    val matches = items.filter { inRange(taken(it)) }
    val others = if (start == null && end == null) 0 else items.count { !inRange(taken(it)) && inRange(arrived(it)) }
    return DateRange(matches, others)
}

/**
 * What agents may see of the phone's media: only what Android's media library lists, minus Lumora's hidden albums.
 * Private Space and Hidden Space live in Lumora's own encrypted or private files and are never read here.
 */
object AgentMedia {
    /** Folders hidden in Lumora (lower case, no slashes at the ends). Their media is never shown to agents. */
    fun hiddenFolders(library: Library): Set<String> =
        library.lumoraOnly.map { it.folderPath.trim('/').lowercase() }.toSet()

    fun library(context: Context): Library = LibraryStore(context).load()

    /** Every photo and video agents may see, newest first. */
    fun all(context: Context, library: Library = library(context)): List<AgentItem> {
        val hidden = hiddenFolders(library)
        val out = ArrayList<AgentItem>()
        query(context, video = false, hidden = hidden, into = out)
        try {
            query(context, video = true, hidden = hidden, into = out)
        } catch (_: SecurityException) {
            // No video access: photos only.
        }
        return out.sortedByDescending { it.dateSeconds }
    }

    /** Looks items up by id among what agents may see. Unknown or hidden ids are left out. */
    fun byIds(context: Context, ids: Collection<String>, all: List<AgentItem> = all(context)): Pair<List<AgentItem>, List<String>> {
        val map = all.associateBy { it.id }
        val found = ids.mapNotNull { map[it] }
        return found to ids.filter { it !in map }
    }

    private fun query(context: Context, video: Boolean, hidden: Set<String>, into: MutableList<AgentItem>) {
        val usePath = Build.VERSION.SDK_INT >= 29
        @Suppress("DEPRECATION")
        val pathColumn = if (usePath) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
        val collection = if (video) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val cols = mutableListOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATE_ADDED,
            MediaStore.MediaColumns.MIME_TYPE,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.WIDTH,
            MediaStore.MediaColumns.HEIGHT,
            MediaStore.MediaColumns.BUCKET_ID,
            MediaStore.MediaColumns.BUCKET_DISPLAY_NAME,
            pathColumn,
        )
        if (usePath) cols += MediaStore.MediaColumns.DATA
        if (video) cols += MediaStore.Video.VideoColumns.DURATION
        if (Build.VERSION.SDK_INT >= 29) cols += MediaStore.MediaColumns.DATE_TAKEN
        else cols += MediaStore.Images.ImageColumns.DATE_TAKEN
        if (Build.VERSION.SDK_INT >= 30) cols += MediaStore.MediaColumns.IS_FAVORITE
        context.contentResolver.query(collection, cols.toTypedArray(), null, null, "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { c ->
            fun idx(name: String) = c.getColumnIndex(name)
            val iId = idx(MediaStore.MediaColumns._ID)
            val iName = idx(MediaStore.MediaColumns.DISPLAY_NAME)
            val iAdded = idx(MediaStore.MediaColumns.DATE_ADDED)
            val iMime = idx(MediaStore.MediaColumns.MIME_TYPE)
            val iSize = idx(MediaStore.MediaColumns.SIZE)
            val iW = idx(MediaStore.MediaColumns.WIDTH)
            val iH = idx(MediaStore.MediaColumns.HEIGHT)
            val iBucket = idx(MediaStore.MediaColumns.BUCKET_ID)
            val iBucketName = idx(MediaStore.MediaColumns.BUCKET_DISPLAY_NAME)
            val iPath = idx(pathColumn)
            @Suppress("DEPRECATION")
            val iData = idx(MediaStore.MediaColumns.DATA)
            val iDur = if (video) idx(MediaStore.Video.VideoColumns.DURATION) else -1
            val iTaken = idx(if (Build.VERSION.SDK_INT >= 29) MediaStore.MediaColumns.DATE_TAKEN else MediaStore.Images.ImageColumns.DATE_TAKEN)
            val iFav = if (Build.VERSION.SDK_INT >= 30) idx(MediaStore.MediaColumns.IS_FAVORITE) else -1
            while (c.moveToNext()) {
                val raw = c.getString(iPath).orEmpty()
                val relative = (if (usePath) raw else relativeFromAbsolute(File(raw).parent.orEmpty())).trim('/')
                val folder = relative.lowercase()
                if (folder in hidden || hidden.any { folder.startsWith("$it/") }) continue
                // Dot folders are hidden by convention; agents never see them.
                if (relative.split('/').any { it.startsWith(".") }) continue
                val mediaId = c.getLong(iId)
                val taken = if (iTaken >= 0) c.getLong(iTaken) else 0L
                val fileName = c.getString(iName) ?: if (video) "Video" else "Photo"
                val added = c.getLong(iAdded)
                into += AgentItem(
                    id = if (video) "ms:video:$mediaId" else "ms:$mediaId",
                    uri = ContentUris.withAppendedId(collection, mediaId),
                    name = fileName,
                    dateSeconds = com.aman.lumora.DateGuess.resolve(taken / 1000, fileName, added).seconds,
                    isVideo = video,
                    mimeType = c.getString(iMime) ?: if (video) "video/*" else "image/*",
                    sizeBytes = if (iSize >= 0) c.getLong(iSize) else 0L,
                    width = if (iW >= 0) c.getInt(iW) else 0,
                    height = if (iH >= 0) c.getInt(iH) else 0,
                    durationMs = if (iDur >= 0) c.getLong(iDur) else 0L,
                    relativePath = relative,
                    albumName = com.aman.lumora.withStorageLabel(
                        c.getString(iBucketName)?.ifBlank { null } ?: relative.substringAfterLast('/').ifBlank { "Other" },
                        if (iData >= 0) c.getString(iData) else raw),
                    albumKey = "device:" + (c.getString(iBucket) ?: "unknown"),
                    isFavorite = iFav >= 0 && c.getInt(iFav) == 1,
                    indexDate = if (taken > 0) taken / 1000 else added,
                    addedSeconds = added,
                )
            }
        }
    }

    private fun relativeFromAbsolute(absolute: String): String {
        @Suppress("DEPRECATION")
        val root = android.os.Environment.getExternalStorageDirectory().absolutePath
        return if (absolute.startsWith(root)) absolute.removePrefix(root).trim('/') else absolute.trim('/')
    }

    /**
     * A small JPEG of [item] whose longest side is at most [maxSide] pixels, for an agent to look at.
     * Videos give a frame. Returns null when Android can't make one.
     */
    fun preview(context: Context, item: AgentItem, maxSide: Int = 512, quality: Int = 70): ByteArray? {
        val bitmap: Bitmap = try {
            if (Build.VERSION.SDK_INT >= 29) {
                val thumb = context.contentResolver.loadThumbnail(item.uri, Size(maxSide, maxSide), null)
                // Android's thumbnail cache (or a camera's embedded EXIF thumbnail) can be far smaller than asked,
                // for example 240x320 for a 12 MP photo. Then decode the photo itself at the size asked for.
                val got = maxOf(thumb.width, thumb.height)
                val original = maxOf(item.width, item.height)
                if (!item.isVideo && got < maxSide * 9 / 10 && (original == 0 || original > got)) {
                    decodeOriented(context, item.uri, maxSide) ?: thumb
                } else thumb
            } else if (item.isVideo) {
                @Suppress("DEPRECATION")
                MediaStore.Video.Thumbnails.getThumbnail(context.contentResolver,
                    ContentUris.parseId(item.uri), MediaStore.Video.Thumbnails.MINI_KIND, null) ?: return null
            } else {
                decodeOriented(context, item.uri, maxSide) ?: return null
            }
        } catch (_: Exception) {
            return null
        }
        val scaled = scaleDown(bitmap, maxSide)
        return ByteArrayOutputStream().use { out ->
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, out)
            out.toByteArray()
        }
    }

    private fun scaleDown(b: Bitmap, maxSide: Int): Bitmap {
        val longest = maxOf(b.width, b.height)
        if (longest <= maxSide) return b
        val f = maxSide.toFloat() / longest
        return Bitmap.createScaledBitmap(b, (b.width * f).toInt().coerceAtLeast(1), (b.height * f).toInt().coerceAtLeast(1), true)
    }

    /**
     * Decodes a photo turned the way it was taken (EXIF orientation applied). With [maxSide], it is decoded at the
     * smallest power-of-two step that is still at least [maxSide] on its longest side; without, at full size.
     */
    private fun decodeOriented(context: Context, uri: Uri, maxSide: Int?): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        if (maxSide != null && bounds.outWidth > 0) {
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        }
        if (Build.VERSION.SDK_INT >= 28) {
            return try {
                ImageDecoder.decodeBitmap(ImageDecoder.createSource(context.contentResolver, uri)) { decoder, _, _ ->
                    decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                    if (sample > 1) decoder.setTargetSampleSize(sample)
                }
            } catch (_: Exception) {
                null
            }
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
        val orientation = try {
            context.contentResolver.openInputStream(uri)?.use {
                ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            } ?: ExifInterface.ORIENTATION_NORMAL
        } catch (_: Exception) {
            ExifInterface.ORIENTATION_NORMAL
        }
        val m = Matrix()
        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> m.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> m.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> m.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> m.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> m.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> { m.postRotate(90f); m.postScale(-1f, 1f) }
            ExifInterface.ORIENTATION_TRANSVERSE -> { m.postRotate(270f); m.postScale(-1f, 1f) }
            else -> return raw
        }
        return Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
    }

    /** A photo's own file for an agent: [original] when the picture is the phone's file untouched (apart from location). */
    class PhotoFile(
        val bytes: ByteArray,
        val mimeType: String,
        val width: Int,
        val height: Int,
        val original: Boolean,
        val locationRemoved: Boolean,
        val note: String?,
    )

    private val gpsTags = listOf(
        ExifInterface.TAG_GPS_VERSION_ID, ExifInterface.TAG_GPS_LATITUDE_REF, ExifInterface.TAG_GPS_LATITUDE,
        ExifInterface.TAG_GPS_LONGITUDE_REF, ExifInterface.TAG_GPS_LONGITUDE, ExifInterface.TAG_GPS_ALTITUDE_REF,
        ExifInterface.TAG_GPS_ALTITUDE, ExifInterface.TAG_GPS_TIMESTAMP, ExifInterface.TAG_GPS_SATELLITES,
        ExifInterface.TAG_GPS_STATUS, ExifInterface.TAG_GPS_MEASURE_MODE, ExifInterface.TAG_GPS_DOP,
        ExifInterface.TAG_GPS_SPEED_REF, ExifInterface.TAG_GPS_SPEED, ExifInterface.TAG_GPS_TRACK_REF,
        ExifInterface.TAG_GPS_TRACK, ExifInterface.TAG_GPS_IMG_DIRECTION_REF, ExifInterface.TAG_GPS_IMG_DIRECTION,
        ExifInterface.TAG_GPS_MAP_DATUM, ExifInterface.TAG_GPS_DEST_LATITUDE_REF, ExifInterface.TAG_GPS_DEST_LATITUDE,
        ExifInterface.TAG_GPS_DEST_LONGITUDE_REF, ExifInterface.TAG_GPS_DEST_LONGITUDE, ExifInterface.TAG_GPS_DEST_BEARING_REF,
        ExifInterface.TAG_GPS_DEST_BEARING, ExifInterface.TAG_GPS_DEST_DISTANCE_REF, ExifInterface.TAG_GPS_DEST_DISTANCE,
        ExifInterface.TAG_GPS_PROCESSING_METHOD, ExifInterface.TAG_GPS_AREA_INFORMATION, ExifInterface.TAG_GPS_DATESTAMP,
        ExifInterface.TAG_GPS_DIFFERENTIAL, ExifInterface.TAG_GPS_H_POSITIONING_ERROR,
    )

    /**
     * The photo's own file at full size for an agent, with its GPS location taken out. JPEG, PNG and WebP keep their
     * picture untouched (only the location tags go). Other formats with a location, and files over [maxBytes], are
     * saved again as a JPEG at full size, smaller only when even that doesn't fit.
     */
    fun photoFile(context: Context, item: AgentItem, maxBytes: Int): PhotoFile {
        val resolver = context.contentResolver
        val mime = item.mimeType.lowercase()
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val rotated = try {
            resolver.openInputStream(item.uri)?.use { ExifInterface(it).rotationDegrees % 180 != 0 } ?: false
        } catch (_: Exception) {
            false
        }
        val w = if (rotated) bounds.outHeight else bounds.outWidth
        val h = if (rotated) bounds.outWidth else bounds.outHeight

        if (item.sizeBytes <= maxBytes.toLong()) {
            val bytes = resolver.openInputStream(item.uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("Lumora couldn't open this photo.")
            if (bytes.size <= maxBytes) {
                val hasGps = try {
                    ExifInterface(bytes.inputStream()).let { e -> gpsTags.any { e.getAttribute(it) != null } }
                } catch (_: Exception) {
                    true // Can't tell, so treat it as having a location and take it out below.
                }
                if (!hasGps) return PhotoFile(bytes, item.mimeType, w, h, original = true, locationRemoved = false, note = null)
                if (mime == "image/jpeg" || mime == "image/png" || mime == "image/webp") {
                    withoutGps(context, bytes, mime)?.takeIf { it.size <= maxBytes }?.let {
                        return PhotoFile(it, item.mimeType, w, h, original = true, locationRemoved = true, note = null)
                    }
                }
            }
        }

        // Re-save as JPEG: needed for location in HEIC and similar formats, or when the file is too big to send.
        var bitmap = decodeOriented(context, item.uri, null) ?: throw IllegalStateException("Lumora couldn't read this photo.")
        repeat(4) { attempt ->
            for (q in intArrayOf(92, 85)) {
                val out = ByteArrayOutputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, q, it); it.toByteArray() }
                if (out.size <= maxBytes) {
                    val full = attempt == 0
                    return PhotoFile(out, "image/jpeg", bitmap.width, bitmap.height, original = false, locationRemoved = true,
                        note = if (full) "Saved again as a full-size JPEG (quality $q) without location data."
                        else "The original (${w}x$h) was too big to send, so this is a JPEG at ${bitmap.width}x${bitmap.height}.")
                }
            }
            val f = 0.75f
            bitmap = Bitmap.createScaledBitmap(bitmap, (bitmap.width * f).toInt().coerceAtLeast(1), (bitmap.height * f).toInt().coerceAtLeast(1), true)
        }
        throw IllegalStateException("Lumora couldn't make this photo small enough to send.")
    }

    /** [bytes] with every GPS tag removed, or null if the format can't be saved that way. */
    private fun withoutGps(context: Context, bytes: ByteArray, mime: String): ByteArray? {
        val dir = File(context.cacheDir, "agent").apply { mkdirs() }
        val ext = when (mime) { "image/png" -> "png"; "image/webp" -> "webp"; else -> "jpg" }
        val tmp = File(dir, "photo-${System.nanoTime()}.$ext")
        return try {
            tmp.writeBytes(bytes)
            val exif = ExifInterface(tmp)
            gpsTags.forEach { exif.setAttribute(it, null) }
            exif.saveAttributes()
            val check = ExifInterface(tmp)
            if (gpsTags.any { check.getAttribute(it) != null }) null else tmp.readBytes()
        } catch (_: Exception) {
            null
        } finally {
            tmp.delete()
        }
    }
}

/** Tells the open Lumora screen that an agent changed Lumora's albums, so it reloads them before saving its own copy. */
object LibraryChanges {
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun changed() { version.value = version.value + 1 }
}
