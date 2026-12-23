package com.aman.lumora

import android.content.ContentResolver
import java.security.MessageDigest
import java.io.File
import java.io.ByteArrayOutputStream
import android.webkit.MimeTypeMap
import android.provider.DocumentsContract
import android.media.MediaMetadataRetriever
import android.graphics.ImageDecoder
import android.graphics.BitmapFactory
import android.content.Context
import android.graphics.Bitmap
import android.graphics.drawable.BitmapDrawable
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.provider.MediaStore
import android.util.Size
import androidx.annotation.RequiresApi
import coil.ImageLoader
import coil.decode.DataSource
import coil.fetch.DrawableResult
import coil.fetch.FetchResult
import coil.fetch.Fetcher
import coil.request.ImageRequest
import coil.request.Options
import coil.size.Dimension
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.Executors
import kotlin.coroutines.resume

/*
 * Grid tiles and covers use Android's own saved thumbnails. Without this every tile is decoded
 * from the full photo or video each time it comes on screen, which is far too slow to keep up
 * with scrolling.
 */

/** Anything bigger than this is a viewer asking for the picture itself. */
private const val LARGEST_TILE_PX = 720

/** One size for every tile, so a cached thumbnail serves them all. */
private const val THUMBNAIL_PX = 512

private const val FULL_QUALITY = "lumora_full_quality"

/**
 * For viewers: decode the picture itself, and keep it apart in the memory cache so a tile's
 * thumbnail is never handed out in its place.
 */
fun ImageRequest.Builder.fullQuality(): ImageRequest.Builder = setParameter(FULL_QUALITY, true, memoryCacheKey = "full")

private val workers = Executors.newFixedThreadPool(6)

/** Runs [work] in the tile queue. One that is cancelled while waiting never starts. */
private suspend fun <T> queued(work: (CancellationSignal) -> T?): T? = suspendCancellableCoroutine { waiting ->
    val signal = CancellationSignal()
    // A tile that scrolls away gives up its place in the queue.
    waiting.invokeOnCancellation { signal.cancel() }
    workers.execute {
        if (!waiting.isActive) return@execute
        waiting.resume(runCatching { work(signal) }.getOrNull())
    }
}

class MediaThumbnailFetcher private constructor(private val uri: Uri, private val context: Context) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val bitmap = queued { signal -> context.contentResolver.loadThumbnail(uri, Size(THUMBNAIL_PX, THUMBNAIL_PX), signal) }
            ?: return null
        return tileResult(context, bitmap)
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            if (data.scheme != ContentResolver.SCHEME_CONTENT || !wantsTile(options)) return null
            return when (data.authority) {
                MediaStore.AUTHORITY -> MediaThumbnailFetcher(data, options.context)
                // Hidden albums reached through a folder the owner granted.
                EXTERNAL_STORAGE -> LocalTileFetcher(options.context, data, null)
                else -> null
            }
        }
    }
}

private const val EXTERNAL_STORAGE = "com.android.externalstorage.documents"

private fun wantsTile(options: Options): Boolean {
    if (options.parameters.value<Boolean>(FULL_QUALITY) == true) return false
    val width = (options.size.width as? Dimension.Pixels)?.px ?: return false
    val height = (options.size.height as? Dimension.Pixels)?.px ?: return false
    return maxOf(width, height) <= LARGEST_TILE_PX
}

// Not marked as sampled: a tall screenshot's thumbnail is narrower than its tile, and would
// otherwise be fetched again every time instead of coming from memory.
private fun tileResult(context: Context, bitmap: Bitmap) =
    DrawableResult(BitmapDrawable(context.resources, bitmap), isSampled = false, dataSource = DataSource.DISK)

/** Saved tiles for files Android keeps no thumbnail of, such as hidden albums. Encrypted on disk. */
object HiddenTiles {
    @Volatile private var store: SealedThumbnails? = null

    fun of(context: Context): SealedThumbnails = store ?: synchronized(this) {
        store ?: SealedThumbnails(File(context.cacheDir, "tiles"), File(context.filesDir, "tiles.key"),
            KeystoreKeyWrapper.shared).also { store = it }
    }

    /** Called whenever something enters Private Space, so no saved tile of it stays behind. */
    fun wipe(context: Context) = of(context).wipe()
}

/** A tile for a file path or a granted document: made once, saved encrypted, then read back. */
class LocalTileFetcher(private val context: Context, private val uri: Uri?, private val file: File?) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        val bitmap = queued { _ ->
            val name = stamp() ?: return@queued null
            val tiles = HiddenTiles.of(context)
            tiles.get(name)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
                ?: make()?.also { made ->
                    val out = ByteArrayOutputStream()
                    made.compress(if (made.hasAlpha()) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG, 85, out)
                    tiles.put(name, out.toByteArray())
                }
        } ?: return null
        return tileResult(context, bitmap)
    }

    /** Changes whenever the file does, so a stale tile is never shown. */
    private fun stamp(): String? {
        val source = if (file != null) {
            if (!file.isFile) return null
            "${file.absolutePath}|${file.lastModified()}|${file.length()}"
        } else {
            val columns = arrayOf(DocumentsContract.Document.COLUMN_LAST_MODIFIED, DocumentsContract.Document.COLUMN_SIZE)
            context.contentResolver.query(uri!!, columns, null, null, null)?.use {
                if (it.moveToFirst()) "$uri|${it.getLong(0)}|${it.getLong(1)}" else null
            } ?: return null
        }
        return MessageDigest.getInstance("SHA-256").digest(source.toByteArray()).toHex()
    }

    private fun make(): Bitmap? {
        val mime = if (file != null) MimeTypeMap.getSingleton().getMimeTypeFromExtension(file.extension.lowercase())
            else context.contentResolver.getType(uri!!)
        return when {
            mime == null -> null
            mime.startsWith("video/") -> videoFrame()
            mime.startsWith("image/") && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P -> picture()
            else -> null
        }
    }

    @RequiresApi(Build.VERSION_CODES.P)
    private fun picture(): Bitmap {
        val source = if (file != null) ImageDecoder.createSource(file) else ImageDecoder.createSource(context.contentResolver, uri!!)
        return ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
            val longest = maxOf(info.size.width, info.size.height)
            if (longest > THUMBNAIL_PX) decoder.setTargetSampleSize(longest / THUMBNAIL_PX)
        }
    }

    private fun videoFrame(): Bitmap? {
        val retriever = MediaMetadataRetriever()
        return try {
            if (file != null) retriever.setDataSource(file.absolutePath) else retriever.setDataSource(context, uri)
            if (Build.VERSION.SDK_INT >= 27)
                retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, THUMBNAIL_PX, THUMBNAIL_PX)
            else retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
        } finally {
            retriever.release()
        }
    }

    /** Coil turns file:// addresses into [File] before choosing a fetcher. */
    class Factory : Fetcher.Factory<File> {
        override fun create(data: File, options: Options, imageLoader: ImageLoader): Fetcher? =
            if (wantsTile(options)) LocalTileFetcher(options.context, null, data) else null
    }
}
