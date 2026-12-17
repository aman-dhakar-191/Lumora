package com.aman.lumora.agent

import android.content.ContentUris
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Size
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
) {
    val isScreenshot: Boolean
        get() = relativePath.contains("screenshot", ignoreCase = true) || name.startsWith("Screenshot", ignoreCase = true)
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
                into += AgentItem(
                    id = if (video) "ms:video:$mediaId" else "ms:$mediaId",
                    uri = ContentUris.withAppendedId(collection, mediaId),
                    name = c.getString(iName) ?: if (video) "Video" else "Photo",
                    dateSeconds = if (taken > 0) taken / 1000 else c.getLong(iAdded),
                    isVideo = video,
                    mimeType = c.getString(iMime) ?: if (video) "video/*" else "image/*",
                    sizeBytes = if (iSize >= 0) c.getLong(iSize) else 0L,
                    width = if (iW >= 0) c.getInt(iW) else 0,
                    height = if (iH >= 0) c.getInt(iH) else 0,
                    durationMs = if (iDur >= 0) c.getLong(iDur) else 0L,
                    relativePath = relative,
                    albumName = c.getString(iBucketName)?.ifBlank { null } ?: relative.substringAfterLast('/').ifBlank { "Other" },
                    albumKey = "device:" + (c.getString(iBucket) ?: "unknown"),
                    isFavorite = iFav >= 0 && c.getInt(iFav) == 1,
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
                context.contentResolver.loadThumbnail(item.uri, Size(maxSide, maxSide), null)
            } else if (item.isVideo) {
                @Suppress("DEPRECATION")
                MediaStore.Video.Thumbnails.getThumbnail(context.contentResolver,
                    ContentUris.parseId(item.uri), MediaStore.Video.Thumbnails.MINI_KIND, null) ?: return null
            } else {
                decodeSampled(context, item.uri, maxSide) ?: return null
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

    private fun decodeSampled(context: Context, uri: Uri, maxSide: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= maxSide) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        return context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
    }
}

/** Tells the open Lumora screen that an agent changed Lumora's albums, so it reloads them before saving its own copy. */
object LibraryChanges {
    val version = kotlinx.coroutines.flow.MutableStateFlow(0)
    fun changed() { version.value = version.value + 1 }
}
