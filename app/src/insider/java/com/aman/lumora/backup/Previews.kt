// Small pictures of files that are only in a backup, so the owner can see what they are before removing them.
// Each is made by fetching the photo once; the small copy is kept encrypted in Lumora's cache.
package com.aman.lumora.backup

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.exifinterface.media.ExifInterface
import com.aman.lumora.KeystoreKeyWrapper
import com.aman.lumora.SealedThumbnails
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File
import kotlin.coroutines.coroutineContext

class Previews(context: Context, private val target: BackupTarget) {
    private val store = SealedThumbnails(File(context.cacheDir, "backup_tiles"), File(context.cacheDir, "backup_tiles.key"),
        KeystoreKeyWrapper.shared)
    private val temp = File(context.cacheDir, "backup-preview.tmp")
    private val one = Mutex() // one download at a time

    /** Only photos of a sensible size: a video would have to be fetched whole. */
    fun possible(file: RemoteFile) = file.meta.optString("mime").startsWith("image/") && file.size <= 40L * 1024 * 1024

    /** The picture, fetched when [fetch] allows and it isn't kept already. */
    suspend fun load(file: RemoteFile, fetch: Boolean): Bitmap? = withContext(Dispatchers.IO) {
        if (!possible(file)) return@withContext null
        store.get(file.sha)?.let { return@withContext BitmapFactory.decodeByteArray(it, 0, it.size) }
        if (!fetch) return@withContext null
        one.withLock {
            val job = coroutineContext
            try {
                temp.outputStream().use { out -> target.download(file, out) { job.ensureActive() } }
                shrink(temp)?.also { small ->
                    store.put(file.sha, ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray())
                }
            } catch (e: java.io.IOException) {
                null
            } finally {
                temp.delete()
            }
        }
    }

    private fun shrink(file: File): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, bounds)
        var sample = 1
        while (minOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= SIDE) sample *= 2
        val bitmap = BitmapFactory.decodeFile(file.path, BitmapFactory.Options().apply { inSampleSize = sample }) ?: return null
        val degrees = runCatching { ExifInterface(file.path).rotationDegrees }.getOrDefault(0)
        if (degrees == 0) return bitmap
        return Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, Matrix().apply { postRotate(degrees.toFloat()) }, true)
    }

    private companion object {
        const val SIDE = 320
    }
}
