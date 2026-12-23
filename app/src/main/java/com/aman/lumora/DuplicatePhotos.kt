package com.aman.lumora

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import androidx.core.content.ContextCompat
import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Rules for finding and removing exact copies that need nothing from Android, so they can be unit tested. */
object CopyRules {
    /**
     * Groups the [items] whose contents are identical. Only items of the same size are read, and
     * [quick] (a hash of the start of a file) rules most of them out before [full] reads them whole.
     * An item that can't be read (null) is left out.
     */
    fun <T> groupExact(
        items: List<T>,
        size: (T) -> Long,
        quick: (T) -> String?,
        full: (T) -> String?,
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): List<List<T>> {
        val sameSize = items.groupBy(size).filter { it.key > 0 && it.value.size > 1 }.values
        val total = sameSize.sumOf { it.size }
        var done = 0
        val result = mutableListOf<List<T>>()
        for (bucket in sameSize) {
            val starts = bucket.mapNotNull { item ->
                onProgress(done, total)
                done++
                quick(item)?.let { it to item }
            }.groupBy({ it.first }, { it.second })
            for (alike in starts.values) {
                if (alike.size < 2) continue
                result += alike.mapNotNull { item -> full(item)?.let { it to item } }
                    .groupBy({ it.first }, { it.second }).values.filter { it.size > 1 }
            }
        }
        onProgress(total, total)
        return result
    }

    private val copyName = Regex("( \\(\\d+\\)| - copy|_copy)(\\.[^.]*)?$", RegexOption.IGNORE_CASE)

    /**
     * Sorts the copy to keep first: the one in the camera folder, then the one that has been on the
     * phone longest, then one whose name doesn't look like a copy, then the shortest folder.
     */
    fun <T> keepOrder(folder: (T) -> String, name: (T) -> String, addedSeconds: (T) -> Long): Comparator<T> =
        compareBy<T> { if (folder(it).trim('/').startsWith("dcim/camera", ignoreCase = true)) 0 else 1 }
            .thenBy { addedSeconds(it).takeIf { added -> added > 0 } ?: Long.MAX_VALUE }
            .thenBy { if (copyName.containsMatchIn(name(it))) 1 else 0 }
            .thenBy { folder(it).length }
            .thenBy { name(it).lowercase() }

    /** The [marked] keys that can go: a set of copies never loses all of them, its first one stays. */
    fun safeDeletions(groups: List<List<String>>, marked: Set<String>): List<String> = groups.flatMap { keys ->
        val going = keys.filter { it in marked }
        if (going.size == keys.size) going.drop(1) else going
    }
}

/**
 * The albums that listed a deleted copy list the copy that was kept instead, so no album loses a
 * photo. [gone] maps each deleted copy to the one that stays.
 */
fun Library.withStandIns(gone: Map<String, String>): Library = gone.entries.fold(this) { library, (removed, kept) ->
    library.albums.filter { removed in it.items }.fold(library) { next, album -> next.addTo(album.id, listOf(kept)) }
}

/**
 * Finds photos and videos that are exact copies of each other: same size and same contents,
 * whatever their names. It looks at what the gallery shows, hidden albums included, and never at
 * Private Space or Recently deleted. Nothing is deleted here.
 */
object DuplicatePhotos {
    /** Copies of one file, the one to keep first. [bytes] is the size of each. */
    data class Group(val items: List<GalleryPhoto>, val bytes: Long) {
        val extraBytes: Long get() = bytes * (items.size - 1)
    }

    private const val QUICK_BYTES = 64 * 1024

    /** [check] is called between reads and throws to stop the scan. */
    fun scan(context: Context, photos: List<GalleryPhoto>, check: () -> Unit, onProgress: (done: Int, total: Int) -> Unit): List<Group> {
        // Photo picker items are only shown, not owned. One file listed twice must never count as two copies.
        val files = photos.filterNot { RecentlyDeleted.isPicked(it) }.distinctBy { identity(it) }
        val sizes = HashMap<String, Long>(files.size * 2)
        fun size(photo: GalleryPhoto) = sizes.getOrPut(photo.key) {
            if (photo.sizeBytes > 0) photo.sizeBytes else { check(); lengthOf(context, photo.uri) }
        }
        val order = CopyRules.keepOrder<GalleryPhoto>({ it.relativePath.ifBlank { it.folderPath } }, { it.name }, { it.addedSeconds })
        return CopyRules.groupExact(files, ::size,
            quick = { hashOf(context, it.uri, QUICK_BYTES.toLong(), check) },
            full = { hashOf(context, it.uri, Long.MAX_VALUE, check) },
            onProgress = onProgress
        ).map { copies -> Group(copies.sortedWith(order), size(copies.first())) }
            .sortedByDescending { it.extraBytes }
    }

    private fun identity(photo: GalleryPhoto): String {
        val place = if (RecentlyDeleted.isHiddenFile(photo)) "hidden:" + photo.relativePath.trim('/') else photo.albumKey
        return "$place/${photo.name}".lowercase()
    }

    private fun lengthOf(context: Context, uri: Uri): Long = runCatching {
        if (uri.scheme == "file") File(uri.path!!).length()
        else context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
    }.getOrDefault(0L)

    private fun open(context: Context, uri: Uri): InputStream? {
        // Without this Android blanks the location inside a file, and two files that differ only there
        // would read the same.
        val original = if (Build.VERSION.SDK_INT >= 29 && RecentlyDeleted.isMediaStore(uri) &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_MEDIA_LOCATION) == PackageManager.PERMISSION_GRANTED
        ) runCatching { context.contentResolver.openInputStream(MediaStore.setRequireOriginal(uri)) }.getOrNull() else null
        return original ?: context.contentResolver.openInputStream(uri)
    }

    private fun hashOf(context: Context, uri: Uri, limit: Long, check: () -> Unit): String? {
        check()
        val input = runCatching { open(context, uri) }.getOrNull() ?: return null
        return input.use {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(QUICK_BYTES)
            var read = 0L
            while (read < limit) {
                check()
                // Never past the limit, however the reads are cut up, so equal files hash alike.
                val want = minOf(buffer.size.toLong(), limit - read).toInt()
                val n = runCatching { input.read(buffer, 0, want) }.getOrNull() ?: return@use null
                if (n < 0) break
                digest.update(buffer, 0, n)
                read += n
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}
