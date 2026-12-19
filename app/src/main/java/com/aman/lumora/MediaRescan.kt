package com.aman.lumora

import android.content.Context
import android.media.MediaScannerConnection
import android.os.Environment
import android.provider.MediaStore
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import kotlin.coroutines.resume

/**
 * Asks Android to index photos and videos it hasn't listed yet, such as files an app or a
 * browser saved into Download without telling the media library. Lumora reads the media
 * library, so a file it doesn't know about can't show in any gallery until it is indexed.
 *
 * Folders with a `.nomedia` marker (Lumora's hidden albums among them) and dot folders are
 * never walked, and Android's scanner skips them too, so nothing hidden becomes visible.
 */
object MediaRescan {
    /** The shared folders where downloads and app saves land. */
    private val roots = listOf(
        Environment.DIRECTORY_DOWNLOADS, Environment.DIRECTORY_PICTURES, Environment.DIRECTORY_DCIM,
        Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_DOCUMENTS
    )
    private val mediaExtensions = setOf(
        "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "avif", "bmp", "dng",
        "mp4", "m4v", "mkv", "webm", "3gp", "mov"
    )
    private const val MAX_DEPTH = 6
    private const val MAX_FILES = 400
    private const val MAX_WALK = 30_000

    /** Scans and waits up to [timeoutMs] for Android to finish; returns how many paths it asked about. */
    suspend fun run(context: Context, timeoutMs: Long = 15_000): Int {
        val storage = Environment.getExternalStorageDirectory()
        val folders = roots.map { File(storage, it) }.filter { it.isDirectory }
        // With All files access Lumora can see files the media library hasn't indexed, so it asks
        // about exactly those. Without it Android shows apps only indexed files, so Lumora asks
        // Android to look through the folders itself.
        val paths = if (LumoraOnlyFolders.hasAllFilesAccess()) unindexedFiles(context, folders) else folders.map { it.absolutePath }
        if (paths.isEmpty()) return 0
        withTimeoutOrNull(timeoutMs) { scan(context, paths) }
        return paths.size
    }

    private suspend fun scan(context: Context, paths: List<String>) = suspendCancellableCoroutine { cont ->
        var left = paths.size
        runCatching {
            MediaScannerConnection.scanFile(context.applicationContext, paths.toTypedArray(), null) { _, _ ->
                synchronized(this) {
                    left--
                    if (left == 0 && cont.isActive) cont.resume(Unit)
                }
            }
        }.onFailure { if (cont.isActive) cont.resume(Unit) }
    }

    private fun unindexedFiles(context: Context, folders: List<File>): List<String> {
        val onDisk = ArrayList<File>()
        folders.forEach { walk(it, 0, onDisk) }
        if (onDisk.isEmpty()) return emptyList()
        val known = HashSet<String>()
        @Suppress("DEPRECATION")
        val data = MediaStore.MediaColumns.DATA
        runCatching {
            context.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(data), null, null, null)?.use { c ->
                while (c.moveToNext()) c.getString(0)?.let { known += it.lowercase() }
            }
        }
        return onDisk.asSequence().map { it.absolutePath }.filter { it.lowercase() !in known }.take(MAX_FILES).toList()
    }

    private fun walk(folder: File, depth: Int, into: MutableList<File>) {
        if (depth > MAX_DEPTH || into.size >= MAX_WALK) return
        if (folder.name.startsWith(".") || File(folder, ".nomedia").exists()) return
        val children = folder.listFiles() ?: return
        for (child in children) {
            if (child.isDirectory) walk(child, depth + 1, into)
            else if (!child.name.startsWith(".") && child.extension.lowercase() in mediaExtensions && child.length() > 0) into += child
        }
    }
}
