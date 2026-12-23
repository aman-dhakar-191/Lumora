package com.aman.lumora

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import androidx.core.content.ContextCompat
import androidx.documentfile.provider.DocumentFile
import java.io.File

/**
 * Puts photos into a phone album, which on Android is a folder such as `DCIM/Camera`.
 * Copy writes a new file and leaves the original alone. Move changes the file's folder through
 * the media library, so it stays the same item and Lumora albums keep it.
 */
object PhoneAlbums {
    /**
     * A folder to add to: [relativePath] keeps Android's case, e.g. `Pictures/Trips`. A hidden
     * (Lumora-only) album also has [hiddenTreeUri], the folder access Lumora already holds, so
     * Lumora writes there directly and never asks Android to list the new files.
     */
    data class Target(
        val name: String,
        val relativePath: String,
        val volume: String = "",
        val hiddenTreeUri: String? = null,
        /** Set when the folder belongs to a Lumora album, so the files that land there join the album. */
        val lumoraAlbumId: String? = null
    )

    data class Result(
        val done: Int = 0,
        /** Already in that folder, so nothing was done. */
        val skipped: Int = 0,
        val failedKeys: List<String> = emptyList(),
        /** Failed only because Android needs All files access to write into that folder. */
        val needsAllFiles: Int = 0,
        /** Asked to move, but they could only be copied (for example items another app shared). */
        val copiedInstead: Int = 0,
        /** Moved into a hidden album: originals Android has to approve removing, once copied. */
        val removeAfter: List<Uri> = emptyList(),
        /** File names now in the target folder (added or already there), so a Lumora album can list them. */
        val placedNames: List<String> = emptyList(),
        /** Items that left their old place, so they also leave the Lumora albums that listed them there. */
        val movedKeys: List<String> = emptyList(),
        /** Items that leave their old place only once Android approves removing the originals. */
        val movedAfterRemoval: List<String> = emptyList(),
        /** Not reached because the owner tapped Cancel. */
        val stopped: List<String> = emptyList()
    )

    fun target(album: AlbumSummary, hiddenTreeUri: String? = null) =
        Target(album.name, album.relativePath.trim('/'), album.volume, hiddenTreeUri)

    /** Where Lumora albums keep their files, so Copy and Move work as they do for phone albums. */
    const val LUMORA_ALBUMS_FOLDER = "Pictures/Lumora"

    /**
     * A folder for a Lumora album: Pictures/Lumora/<name>, with " 2", " 3"… when [taken] says that
     * folder already belongs to something else.
     */
    fun lumoraAlbumFolder(name: String, taken: (String) -> Boolean): String {
        val clean = cleanFolderName(name).ifBlank { "Album" }
        var candidate = "$LUMORA_ALBUMS_FOLDER/$clean"
        var n = 2
        while (taken(candidate)) candidate = "$LUMORA_ALBUMS_FOLDER/$clean $n".also { n++ }
        return candidate
    }

    private fun cleanFolderName(name: String) =
        name.replace(Regex("[\\\\/:*?\"<>|]"), " ").replace(Regex("\\s+"), " ").trim().trimStart('.').take(80).trim()

    /** A new phone album goes in Pictures, where every gallery looks. */
    fun newAlbumTarget(name: String): Target? {
        val clean = cleanFolderName(name)
        if (clean.isBlank()) return null
        return Target(clean, "Pictures/$clean")
    }

    /** Move needs Android 11's write request, which asks the owner once for every photo. */
    val canMove: Boolean get() = Build.VERSION.SDK_INT >= 30

    /** Android 9 and older write folders directly, which needs the storage write permission. */
    fun needsLegacyWritePermission(context: Context): Boolean = Build.VERSION.SDK_INT < 29 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    fun isInFolder(photo: GalleryPhoto, target: Target): Boolean =
        target.relativePath.isNotBlank() &&
        photo.relativePath.trim('/').equals(target.relativePath.trim('/'), ignoreCase = true) &&
            (target.volume.isBlank() || photo.volume.isBlank() || photo.volume == target.volume)

    private fun isMediaStore(uri: Uri) = uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY

    /** The media library items a move would change, so Android can ask for them in one request. */
    fun movableUris(photos: List<GalleryPhoto>, target: Target): List<Uri> =
        photos.filter { !isInFolder(it, target) && isMediaStore(it.uri) }.map { it.uri }

    fun transfer(
        context: Context,
        photos: List<GalleryPhoto>,
        target: Target,
        move: Boolean,
        stop: () -> Boolean = { false },
        onProgress: (done: Int, total: Int) -> Unit = { _, _ -> }
    ): Result {
        val stopped = mutableListOf<String>()
        var done = 0; var skipped = 0; var needsAllFiles = 0; var copiedInstead = 0
        val failed = mutableListOf<String>()
        val removeAfter = mutableListOf<Uri>()
        val placed = mutableListOf<String>()
        val moved = mutableListOf<String>()
        val movedAfterRemoval = mutableListOf<String>()
        val hiddenNames = target.hiddenTreeUri?.let { hiddenFolderNames(context, Uri.parse(it)) }
        photos.forEachIndexed { index, photo ->
            if (stop()) { stopped += photo.key; return@forEachIndexed }
            onProgress(index, photos.size)
            if (isInFolder(photo, target)) { skipped++; placed += photo.name; return@forEachIndexed }
            if (hiddenNames != null) {
                if (!copyIntoHidden(context, photo, Uri.parse(target.hiddenTreeUri), hiddenNames)) { failed += photo.key; return@forEachIndexed }
                done++
                if (move) when {
                    canMove && isMediaStore(photo.uri) -> { removeAfter += photo.uri; movedAfterRemoval += photo.key }
                    removeOriginal(context, photo) -> moved += photo.key
                    else -> copiedInstead++
                }
                return@forEachIndexed
            }
            if (move && canMove && isMediaStore(photo.uri)) {
                val name = moveOne(context, photo, target)
                if (name != null) { done++; placed += name; moved += photo.key } else failed += photo.key
                return@forEachIndexed
            }
            when (copyOne(context, photo, target, placed)) {
                // A move from a place the media library doesn't manage (a hidden album, a file
                // address) copies, then removes the original, so only one file is left.
                Outcome.Done -> {
                    done++
                    if (move) { if (removeOriginal(context, photo)) moved += photo.key else copiedInstead++ }
                }
                Outcome.NeedsAllFiles -> { needsAllFiles++; failed += photo.key }
                Outcome.Failed -> failed += photo.key
            }
        }
        onProgress(photos.size, photos.size)
        return Result(done, skipped, failed, needsAllFiles, copiedInstead, removeAfter, placed, moved, movedAfterRemoval, stopped = stopped)
    }

    /** One line for the snackbar. */
    fun summary(result: Result, target: Target, move: Boolean): String {
        val verb = if (move) "Moved" else "Copied"
        val parts = mutableListOf<String>()
        if (result.done > 0) parts += "$verb ${result.done} to ${target.name}."
        if (result.copiedInstead > 0) parts += "${were(result.copiedInstead)} copied instead, because Lumora can't move them from where they are."
        if (result.skipped > 0) parts += "${were(result.skipped)} already in ${target.name}."
        if (result.failedKeys.isNotEmpty()) parts += "${result.failedKeys.size} couldn't be ${if (move) "moved" else "copied"}. " +
            "${if (result.failedKeys.size == 1) "It's" else "They're"} still selected."
        return parts.joinToString(" ").ifBlank { "Nothing was added to ${target.name}." }
    }

    private fun were(n: Int) = if (n == 1) "1 was" else "$n were"

    private enum class Outcome { Done, Failed, NeedsAllFiles }

    /** Deletes an original that isn't in the media library: a file address or a document. */
    private fun removeOriginal(context: Context, photo: GalleryPhoto): Boolean = when {
        photo.uri.scheme == "file" -> File(photo.uri.path.orEmpty()).delete()
        runCatching { DocumentsContract.isDocumentUri(context, photo.uri) }.getOrDefault(false) ->
            runCatching { DocumentsContract.deleteDocument(context.contentResolver, photo.uri) }.getOrDefault(false)
        else -> false
    }

    /** Names already in a hidden folder, so copies never overwrite a photo. */
    private fun hiddenFolderNames(context: Context, tree: Uri): MutableSet<String> {
        val names = if (tree.scheme == "file") File(tree.path.orEmpty()).list()?.toList().orEmpty()
            else runCatching { DocumentFile.fromTreeUri(context, tree)?.listFiles()?.mapNotNull { it.name } }.getOrNull().orEmpty()
        return names.map { it.lowercase() }.toMutableSet()
    }

    /** Writes into a hidden album's folder through the access Lumora holds; nothing asks Android to list it. */
    private fun copyIntoHidden(context: Context, photo: GalleryPhoto, tree: Uri, names: MutableSet<String>): Boolean {
        val name = candidates(fileName(photo)).first { it.lowercase() !in names }
        val resolver = context.contentResolver
        if (tree.scheme == "file") {
            val dir = File(tree.path ?: return false)
            if (!dir.isDirectory) return false
            val out = File(dir, name)
            return try {
                val copied = resolver.openInputStream(photo.uri)?.use { input -> out.outputStream().use { input.copyTo(it) }; true } ?: false
                if (!copied) { out.delete(); return false }
                if (photo.dateSeconds > 0) out.setLastModified(photo.dateSeconds * 1000)
                names += name.lowercase()
                true
            } catch (_: Exception) { out.delete(); false }
        }
        val folder = runCatching { DocumentFile.fromTreeUri(context, tree) }.getOrNull() ?: return false
        val document = runCatching { folder.createFile(mimeOf(photo, name), name) }.getOrNull() ?: return false
        return try {
            val copied = resolver.openInputStream(photo.uri)?.use { input ->
                resolver.openOutputStream(document.uri, "w")?.use { input.copyTo(it); true }
            } ?: false
            if (!copied) { document.delete(); return false }
            names += (document.name ?: name).lowercase()
            true
        } catch (_: Exception) { document.delete(); false }
    }

    private fun copyOne(context: Context, photo: GalleryPhoto, target: Target, placed: MutableList<String>): Outcome {
        val name = fileName(photo)
        if (Build.VERSION.SDK_INT >= 29) {
            val saved = runCatching { insertCopy(context, photo, target, name) }.getOrNull()
            if (saved != null) { placed += saved; return Outcome.Done }
        }
        // Android lets the media library write only into folders like DCIM, Pictures and Movies.
        // Other folders, WhatsApp's for example, need All files access.
        if (canWriteFiles(context)) {
            val saved = fileCopy(context, photo, target, name) ?: return Outcome.Failed
            placed += saved
            return Outcome.Done
        }
        return if (Build.VERSION.SDK_INT >= 30) Outcome.NeedsAllFiles else Outcome.Failed
    }

    private fun canWriteFiles(context: Context): Boolean = when {
        Build.VERSION.SDK_INT >= 30 -> LumoraOnlyFolders.hasAllFilesAccess()
        Build.VERSION.SDK_INT == 29 -> false
        else -> !needsLegacyWritePermission(context)
    }

    @androidx.annotation.RequiresApi(29)
    private fun insertCopy(context: Context, photo: GalleryPhoto, target: Target, name: String): String? {
        val resolver = context.contentResolver
        val volume = target.volume.ifBlank { MediaStore.VOLUME_EXTERNAL_PRIMARY }
        val collection = if (photo.isVideo) MediaStore.Video.Media.getContentUri(volume) else MediaStore.Images.Media.getContentUri(volume)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeOf(photo, name))
            put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath.trim('/') + "/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            // Keeps the copy in its place in the timeline instead of at the top.
            if (photo.dateSeconds > 0) put(MediaStore.MediaColumns.DATE_TAKEN, photo.dateSeconds * 1000)
        }
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            val copied = resolver.openInputStream(photo.uri)?.use { input ->
                resolver.openOutputStream(uri, "w")?.use { output -> input.copyTo(output); true }
            } ?: false
            if (!copied) { resolver.delete(uri, null, null); return null }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            // Android may rename the copy when the name is taken, so read back the name it kept.
            resolver.query(uri, arrayOf(MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            } ?: name
        } catch (_: Exception) {
            runCatching { resolver.delete(uri, null, null) }
            null
        }
    }

    private fun fileCopy(context: Context, photo: GalleryPhoto, target: Target, name: String): String? {
        val dir = File(volumeRoot(target.volume) ?: return null, target.relativePath.trim('/'))
        if (!dir.isDirectory && !dir.mkdirs()) return null
        val out = uniqueFile(dir, name)
        return try {
            val copied = context.contentResolver.openInputStream(photo.uri)?.use { input ->
                out.outputStream().use { input.copyTo(it) }; true
            } ?: false
            if (!copied) { out.delete(); return null }
            if (photo.dateSeconds > 0) out.setLastModified(photo.dateSeconds * 1000)
            LumoraOnlyFolders.scanAndWait(context, listOf(out.absolutePath))
            out.name
        } catch (_: Exception) {
            out.delete()
            null
        }
    }

    /** Moves one library item and returns its name in the new folder, or null when it couldn't. */
    private fun moveOne(context: Context, photo: GalleryPhoto, target: Target): String? {
        if (target.volume.isNotBlank() && photo.volume.isNotBlank() && target.volume != photo.volume) return null
        val name = freeName(context, target, fileName(photo))
        val viaMediaStore = runCatching {
            context.contentResolver.update(photo.uri, ContentValues().apply {
                put(MediaStore.MediaColumns.RELATIVE_PATH, target.relativePath.trim('/') + "/")
                if (name != photo.name) put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            }, null, null) > 0
        }.getOrDefault(false)
        if (viaMediaStore) return name
        if (!LumoraOnlyFolders.hasAllFilesAccess() || photo.relativePath.isBlank()) return null
        val root = volumeRoot(photo.volume) ?: return null
        val source = File(File(root, photo.relativePath.trim('/')), photo.name)
        val dir = File(volumeRoot(target.volume) ?: return null, target.relativePath.trim('/'))
        if (!source.isFile || (!dir.isDirectory && !dir.mkdirs())) return null
        val dest = uniqueFile(dir, photo.name)
        if (!source.renameTo(dest)) return null
        LumoraOnlyFolders.scanAndWait(context, listOf(source.absolutePath, dest.absolutePath))
        return dest.name
    }

    /** A name not yet used in the target folder, checked on disk and in the media library. */
    private fun freeName(context: Context, target: Target, name: String): String {
        val dir = volumeRoot(target.volume)?.let { File(it, target.relativePath.trim('/')) }
        fun taken(candidate: String): Boolean {
            if (dir != null && File(dir, candidate).exists()) return true
            if (Build.VERSION.SDK_INT < 29) return false
            return runCatching {
                context.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.MediaColumns._ID),
                    "${MediaStore.MediaColumns.RELATIVE_PATH}=? AND ${MediaStore.MediaColumns.DISPLAY_NAME}=?",
                    arrayOf(target.relativePath.trim('/') + "/", candidate), null)?.use { it.moveToFirst() } ?: false
            }.getOrDefault(false)
        }
        return candidates(name).first { !taken(it) }
    }

    private fun uniqueFile(dir: File, name: String): File = File(dir, candidates(name).first { !File(dir, it).exists() })

    private fun candidates(name: String): Sequence<String> {
        val base = name.substringBeforeLast('.', name)
        val ext = name.substringAfterLast('.', "")
        return sequenceOf(name) + generateSequence(2) { it + 1 }.map { n -> if (ext.isEmpty()) "$base ($n)" else "$base ($n).$ext" }
    }

    private fun fileName(photo: GalleryPhoto): String {
        val raw = photo.name.replace('/', ' ').trim().ifBlank { "Lumora_${System.currentTimeMillis()}" }
        if ('.' in raw) return raw
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(photo.mimeType) ?: if (photo.isVideo) "mp4" else "jpg"
        return "$raw.$ext"
    }

    private fun mimeOf(photo: GalleryPhoto, name: String): String {
        if ('*' !in photo.mimeType && '/' in photo.mimeType) return photo.mimeType
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "").lowercase())
            ?: if (photo.isVideo) "video/mp4" else "image/jpeg"
    }

    /** Where a volume's files live; the media library names SD cards in lower case, the folder is upper case. */
    private fun volumeRoot(volume: String): File? {
        if (volume.isBlank() || volume == "external" || volume == "external_primary") return Environment.getExternalStorageDirectory()
        return File("/storage").listFiles()?.firstOrNull { it.name.equals(volume, ignoreCase = true) }
    }
}
