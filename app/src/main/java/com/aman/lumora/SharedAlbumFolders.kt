package com.aman.lumora

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import java.security.MessageDigest

/** Publishes a Lumora logical album to shared MediaStore storage for other apps and pickers. */
object SharedAlbumFolders {
    data class Result(
        val relativePath: String,
        val photos: List<GalleryPhoto>,
        val deletableSources: List<Uri>,
        val originalCount: Int
    )

    fun publish(context: Context, album: AlbumSummary): Result {
        require(Build.VERSION.SDK_INT >= 29) { "Creating a shared album folder requires Android 10 or newer." }
        require(album.photos.isNotEmpty()) { "Add at least one photo or video before showing this album in other apps." }
        val resolver = context.contentResolver
        val folderName = album.name.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
            .trim('.', ' ').take(70).ifBlank { "Lumora album" }
        val base = "Pictures/Lumora/$folderName"
        var relativePath = "$base/"
        var suffix = 2
        while (folderExists(context, relativePath)) {
            relativePath = "$base ($suffix)/"
            suffix++
        }
        val created = mutableListOf<Uri>()
        val outputPhotos = mutableListOf<GalleryPhoto>()
        try {
            album.photos.distinctBy { it.uri.toString() }.forEach { source ->
                val collection = if (source.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                    else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, source.name.substringAfterLast('/').ifBlank { "media" })
                    put(MediaStore.MediaColumns.MIME_TYPE, source.mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                    if (!source.isVideo) put(MediaStore.Images.ImageColumns.DATE_TAKEN, source.dateSeconds * 1000)
                }
                val destination = resolver.insert(collection, values)
                    ?: error("Android couldn't create ${source.name} in the shared album folder.")
                created += destination
                val sourceDigest = MessageDigest.getInstance("SHA-256")
                var sourceLength = 0L
                resolver.openInputStream(source.uri)?.use { input ->
                    resolver.openOutputStream(destination, "w")?.use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            sourceDigest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            sourceLength += count
                        }
                        output.flush()
                    } ?: error("Android couldn't write ${source.name}.")
                } ?: error("Lumora couldn't read ${source.name}.")
                val destinationDigest = MessageDigest.getInstance("SHA-256")
                var destinationLength = 0L
                resolver.openInputStream(destination)?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        destinationDigest.update(buffer, 0, count)
                        destinationLength += count
                    }
                } ?: error("Lumora couldn't verify ${source.name}.")
                check(sourceLength == destinationLength && sourceDigest.digest().contentEquals(destinationDigest.digest())) {
                    "${source.name} failed verification. Original files were not changed."
                }
                val published = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
                check(resolver.update(destination, published, null, null) == 1) {
                    "Android couldn't publish ${source.name} to the shared folder."
                }
                val id = ContentUris.parseId(destination)
                val key = if (source.isVideo) "ms:video:$id" else "ms:$id"
                outputPhotos += GalleryPhoto(
                    key = key, uri = destination, name = source.name, dateSeconds = source.dateSeconds,
                    albumKey = "shared:${relativePath.lowercase().hashCode()}", albumName = album.name,
                    folderPath = relativePath.trim('/'), isVideo = source.isVideo, mimeType = source.mimeType
                )
            }
            val deletable = album.photos.map { it.uri }.distinct()
                .filter { it.scheme == "content" && it.authority == "media" }
            return Result(relativePath, outputPhotos, deletable, album.photos.distinctBy { it.uri.toString() }.size)
        } catch (error: Throwable) {
            created.forEach { uri -> runCatching { resolver.delete(uri, null, null) } }
            throw error
        }
    }

    fun isHiddenFromOtherApps(context: Context, relativePath: String): Boolean {
        val files = MediaStore.Files.getContentUri("external")
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        return context.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID), selection,
            arrayOf(relativePath, ".nomedia"), null)?.use { it.moveToFirst() } ?: false
    }

    fun setVisibleToOtherApps(context: Context, relativePath: String, visible: Boolean): Boolean {
        require(Build.VERSION.SDK_INT >= 29)
        val files = MediaStore.Files.getContentUri("external")
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?"
        val args = arrayOf(relativePath, ".nomedia")
        val existing = mutableListOf<Uri>()
        context.contentResolver.query(files, arrayOf(MediaStore.MediaColumns._ID), selection, args, null)?.use { cursor ->
            while (cursor.moveToNext()) existing += ContentUris.withAppendedId(files, cursor.getLong(0))
        }
        return if (visible) {
            existing.all { context.contentResolver.delete(it, null, null) > 0 }
        } else if (existing.isNotEmpty()) true else {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, ".nomedia")
                put(MediaStore.MediaColumns.MIME_TYPE, "application/octet-stream")
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            }
            context.contentResolver.insert(files, values) != null
        }
    }

    private fun folderExists(context: Context, relativePath: String): Boolean {
        return context.contentResolver.query(MediaStore.Files.getContentUri("external"),
            arrayOf(MediaStore.MediaColumns._ID), "${MediaStore.MediaColumns.RELATIVE_PATH}=?",
            arrayOf(relativePath), null)?.use { it.moveToFirst() } ?: false
    }
}
