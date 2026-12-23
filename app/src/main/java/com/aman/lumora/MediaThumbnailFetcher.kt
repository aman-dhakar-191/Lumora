package com.aman.lumora

import android.content.ContentResolver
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

/** Null when Android can't make one; the usual decoding then takes over. */
@RequiresApi(Build.VERSION_CODES.Q)
private suspend fun loadSystemThumbnail(resolver: ContentResolver, uri: Uri): Bitmap? =
    suspendCancellableCoroutine { waiting ->
        val signal = CancellationSignal()
        // A tile that scrolls away gives up its place in the queue.
        waiting.invokeOnCancellation { signal.cancel() }
        workers.execute {
            if (!waiting.isActive) return@execute
            val bitmap = runCatching { resolver.loadThumbnail(uri, Size(THUMBNAIL_PX, THUMBNAIL_PX), signal) }.getOrNull()
            waiting.resume(bitmap)
        }
    }

class MediaThumbnailFetcher private constructor(private val uri: Uri, private val context: Context) : Fetcher {

    override suspend fun fetch(): FetchResult? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        val bitmap = loadSystemThumbnail(context.contentResolver, uri) ?: return null
        // Not marked as sampled: a tall screenshot's thumbnail is narrower than its tile, and
        // would otherwise be fetched again every time instead of coming from memory.
        return DrawableResult(BitmapDrawable(context.resources, bitmap), isSampled = false, dataSource = DataSource.DISK)
    }

    class Factory : Fetcher.Factory<Uri> {
        override fun create(data: Uri, options: Options, imageLoader: ImageLoader): Fetcher? {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
            if (data.scheme != ContentResolver.SCHEME_CONTENT || data.authority != MediaStore.AUTHORITY) return null
            if (options.parameters.value<Boolean>(FULL_QUALITY) == true) return null
            val width = (options.size.width as? Dimension.Pixels)?.px ?: return null
            val height = (options.size.height as? Dimension.Pixels)?.px ?: return null
            if (maxOf(width, height) > LARGEST_TILE_PX) return null
            return MediaThumbnailFetcher(data, options.context)
        }
    }
}
