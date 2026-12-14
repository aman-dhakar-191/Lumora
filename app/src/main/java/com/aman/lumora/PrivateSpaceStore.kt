package com.aman.lumora

import android.content.Context
import android.media.MediaDataSource
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.MediaStore
import android.os.Build
import android.os.Environment
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.security.MessageDigest
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.CipherInputStream
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted, app-private storage for Private Space.
 *
 * Media is stored in [SecureMediaFormat] (per-file keys wrapped by the Keystore, 64 KiB
 * authenticated segments). The index of albums, names and folder paths is itself encrypted
 * in the same format, so nothing readable about private albums sits on disk. Photos are
 * decrypted into memory for display, and videos are streamed through [MediaDataSource], so
 * no plaintext copy is written. Files from Lumora 1.x are upgraded in place after unlock.
 */
class PrivateSpaceStore(private val context: Context, private val wrapper: KeyWrapper = KeystoreKeyWrapper.shared) {
    data class Album(val id: String, val name: String, val itemCount: Int, val videoCount: Int, val importedAt: Long, val sourceLumoraAlbumId: String? = null)

    data class Item(
        val id: String,
        val albumId: String,
        val name: String,
        val relativePath: String,
        val file: File,
        val isVideo: Boolean,
        val sha256: String?,
        /** Where an item added straight into an album came from (e.g. DCIM/Camera), for moving it back. */
        val originPath: String = ""
    )

    /** One source file that was encrypted and verified, kept until the owner confirms deleting it. */
    data class VerifiedSource(
        val uri: Uri, val name: String, val length: Long, val lastModified: Long,
        val itemId: String, val sha256: String
    )

    data class ImportResult(val album: Album, val verifiedSources: List<VerifiedSource>, val sourceFolderName: String, val sourceTreeUri: Uri)

    data class DeleteResult(val deleted: Int, val kept: Int, val folderRemoved: Boolean = false)

    data class DecryptResult(val restored: Int, val failed: Int, val encryptedRemoved: Boolean)

    private val root = File(context.filesDir, "private_space").apply { mkdirs() }
    private val indexFile = File(root, "index.lmr")
    private val legacyIndexFile = File(root, "index.json")
    private val legacyKeyAlias = "com.aman.lumora.private-space.aes"

    // ---- Index -------------------------------------------------------------------------------

    fun albums(): List<Album> = readIndex().optJSONArray("albums").objects().map { item ->
        val photos = item.optJSONArray("photos").objects()
        Album(item.getString("id"), item.getString("name"), photos.size,
            photos.count { isVideoName(it.optString("name")) }, item.optLong("importedAt"),
            item.optString("sourceLumoraAlbumId").takeIf { it.isNotBlank() })
    }.sortedByDescending { it.importedAt }

    fun items(albumId: String): List<Item> {
        val album = readIndex().optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId } ?: return emptyList()
        return album.optJSONArray("photos").objects().mapNotNull { item ->
            val file = File(root, item.optString("storedName"))
            if (!file.isFile) null else Item(item.getString("id"), albumId, item.getString("name"),
                item.optString("relativePath"), file, isVideoName(item.getString("name")),
                item.optString("sha256").takeIf { it.isNotBlank() }, item.optString("originPath"))
        }
    }

    @Synchronized
    fun renameAlbum(albumId: String, name: String) {
        val clean = name.trim().take(80)
        require(clean.isNotEmpty()) { "Album name can't be empty" }
        val index = readIndex()
        index.optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId }?.put("name", clean)
        writeIndex(index)
    }

    /** Removes a private album and its encrypted files. Originals were handled at import time. */
    @Synchronized
    fun deleteAlbum(albumId: String) {
        val index = readIndex()
        val kept = JSONArray()
        index.optJSONArray("albums").objects().forEach { item ->
            if (item.optString("id") == albumId) File(root, albumId).deleteRecursively() else kept.put(item)
        }
        index.put("albums", kept)
        writeIndex(index)
    }

    /**
     * Encrypts a selected Lumora album without changing its source. The caller may choose
     * Copy & Encrypt (leave originals) or Move & Encrypt (delete only after verification).
     * Folder paths and filenames are retained in the encrypted album index.
     */
    @Synchronized
    fun importGalleryAlbum(
        albumName: String,
        photos: List<GalleryPhoto>,
        sourceLumoraAlbumId: String? = null,
        onProgress: (done: Int, total: Int, phase: String) -> Unit = { _, _, _ -> }
    ): ImportResult {
        require(photos.isNotEmpty()) { "This album has no media to encrypt" }
        data class Pending(val photo: GalleryPhoto, val relative: String)
        val pending = photos.distinctBy { it.key }.map { photo ->
            val relative = photo.folderPath.trim('/').replace('\\', '/')
            Pending(photo, relative)
        }
        val albumId = UUID.randomUUID().toString()
        val albumDir = File(root, albumId).apply { mkdirs() }
        val entries = JSONArray()
        val verified = mutableListOf<VerifiedSource>()
        try {
            pending.forEachIndexed { i, entry ->
                onProgress(i, pending.size, "Encrypting")
                val photoId = UUID.randomUUID().toString()
                val destination = File(albumDir, "$photoId.lumora")
                val partial = File(albumDir, "$photoId.part")
                val written = context.contentResolver.openInputStream(entry.photo.uri)?.use { input ->
                    FileOutputStream(partial).use { out ->
                        SecureMediaFormat.encrypt(input, out, wrapper).also { out.fd.sync() }
                    }
                } ?: error("Couldn't read ${entry.photo.name}")
                check(partial.renameTo(destination)) { "Couldn't save ${entry.photo.name}" }
                onProgress(i, pending.size, "Verifying")
                val (plainLength, hash) = SecureMediaFormat.sha256Of(destination, wrapper)
                check(plainLength == written.plainLength && hash == written.sha256) {
                    "${entry.photo.name} didn't verify after encryption"
                }
                entries.put(JSONObject()
                    .put("id", photoId)
                    .put("name", entry.photo.name)
                    .put("relativePath", entry.relative)
                    .put("storedName", "$albumId/${destination.name}")
                    .put("size", written.plainLength)
                    .put("sha256", written.sha256))
                verified += VerifiedSource(entry.photo.uri, entry.photo.name, written.plainLength,
                    entry.photo.dateSeconds, photoId, written.sha256)
            }
            onProgress(pending.size, pending.size, "Saving")
            val importedAt = System.currentTimeMillis()
            val index = readIndex()
            val albums = index.optJSONArray("albums") ?: JSONArray()
            albums.put(JSONObject().put("id", albumId).put("name", albumName).put("importedAt", importedAt)
                .put("sourceLumoraAlbumId", sourceLumoraAlbumId ?: "").put("photos", entries))
            index.put("albums", albums)
            writeIndex(index)
            val saved = items(albumId)
            check(saved.size == verified.size) { "The encrypted album didn't save correctly" }
            val album = Album(albumId, albumName, saved.size, saved.count { it.isVideo }, importedAt, sourceLumoraAlbumId)
            return ImportResult(album, verified, albumName, Uri.EMPTY)
        } catch (error: Throwable) {
            albumDir.deleteRecursively()
            throw error
        }
    }

    /**
     * Encrypts more photos into an existing private album, so the album never has to leave
     * Private Space. Each item is encrypted, decrypted again and checked before the album index
     * changes; if anything fails, only the new encrypted files are removed and the album stays
     * as it was. Originals are untouched here: the caller removes them after this returns.
     */
    @Synchronized
    fun addToAlbum(
        albumId: String,
        photos: List<GalleryPhoto>,
        onProgress: (done: Int, total: Int, phase: String) -> Unit = { _, _, _ -> }
    ): ImportResult {
        val sources = photos.distinctBy { it.key }
        require(sources.isNotEmpty()) { "Pick at least one photo or video" }
        require(albums().any { it.id == albumId }) { "That private album no longer exists" }
        val albumDir = File(root, albumId).apply { mkdirs() }
        val written = mutableListOf<File>()
        val newIds = mutableSetOf<String>()
        var indexed = false
        try {
            val entries = JSONArray()
            val verified = mutableListOf<VerifiedSource>()
            sources.forEachIndexed { i, photo ->
                onProgress(i, sources.size, "Encrypting")
                val photoId = UUID.randomUUID().toString()
                val destination = File(albumDir, "$photoId.lumora")
                val partial = File(albumDir, "$photoId.part")
                written += partial
                val result = context.contentResolver.openInputStream(photo.uri)?.use { input ->
                    FileOutputStream(partial).use { out ->
                        SecureMediaFormat.encrypt(input, out, wrapper).also { out.fd.sync() }
                    }
                } ?: error("Couldn't read ${photo.name}")
                written += destination
                check(partial.renameTo(destination)) { "Couldn't save ${photo.name}" }
                onProgress(i, sources.size, "Verifying")
                val (plainLength, hash) = SecureMediaFormat.sha256Of(destination, wrapper)
                check(plainLength == result.plainLength && hash == result.sha256) {
                    "${photo.name} didn't verify after encryption, so nothing was added"
                }
                entries.put(JSONObject()
                    .put("id", photoId)
                    .put("name", photo.name)
                    .put("relativePath", "")
                    .put("originPath", photo.folderPath.trim('/').replace('\\', '/'))
                    .put("storedName", "$albumId/${destination.name}")
                    .put("size", result.plainLength)
                    .put("sha256", result.sha256))
                newIds += photoId
                verified += VerifiedSource(photo.uri, photo.name, result.plainLength, photo.dateSeconds, photoId, result.sha256)
            }
            onProgress(sources.size, sources.size, "Saving")
            val index = readIndex()
            val album = index.optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId }
                ?: error("That private album no longer exists")
            val list = album.optJSONArray("photos") ?: JSONArray().also { album.put("photos", it) }
            for (i in 0 until entries.length()) list.put(entries.getJSONObject(i))
            writeIndex(index)
            indexed = true
            // Read the index back: every new item must be there before any original may be deleted.
            val saved = items(albumId).map { it.id }.toSet()
            check(saved.containsAll(newIds)) { "The private album didn't save correctly, so nothing was added" }
            val updated = albums().first { it.id == albumId }
            return ImportResult(updated, verified, updated.name, Uri.EMPTY)
        } catch (error: Throwable) {
            if (indexed) runCatching { removeItems(albumId, newIds) }
            written.forEach { it.delete() }
            throw error
        }
    }

    private fun removeItems(albumId: String, ids: Set<String>) {
        val index = readIndex()
        val album = index.optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId } ?: return
        val kept = JSONArray()
        album.optJSONArray("photos").objects().forEach { if (it.optString("id") !in ids) kept.put(it) }
        album.put("photos", kept)
        writeIndex(index)
    }

    /**
     * Move mode: re-hash each original immediately before deletion and compare it with the
     * verified encrypted copy. Android/provider deletion restrictions are treated as "kept";
     * no original is removed unless the encrypted copy and source bytes both match.
     */
    /**
     * Returns only MediaStore sources whose current bytes still match their verified encrypted copy.
     * The caller can pass these to MediaStore.createDeleteRequest on Android 11+.
     */
    fun verifiedMediaStoreSources(result: ImportResult): List<Uri> {
        val stored = items(result.album.id).associateBy { it.id }
        return result.verifiedSources.filter { source ->
            if (source.uri.scheme != "content" || source.uri.authority != "media") return@filter false
            runCatching {
                val encrypted = stored[source.itemId]
                val encryptedMatches = encrypted != null &&
                    SecureMediaFormat.sha256Of(encrypted.file, wrapper) == (source.length to source.sha256)
                val sourceHash = context.contentResolver.openInputStream(source.uri)?.use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                encryptedMatches && sourceHash == source.sha256
            }.getOrDefault(false)
        }.map { it.uri }
    }

    fun deleteVerifiedGallerySources(
        result: ImportResult,
        onProgress: (Int, Int) -> Unit = { _, _ -> },
        skipUris: Set<Uri> = emptySet()
    ): DeleteResult {
        val stored = items(result.album.id).associateBy { it.id }
        var deleted = 0
        var kept = 0
        result.verifiedSources.forEachIndexed { index, source ->
            onProgress(index, result.verifiedSources.size)
            if (source.uri in skipUris) return@forEachIndexed
            val removed = try {
                val encrypted = stored[source.itemId]
                val encryptedMatches = encrypted != null &&
                    SecureMediaFormat.sha256Of(encrypted.file, wrapper) == (source.length to source.sha256)
                val sourceHash = context.contentResolver.openInputStream(source.uri)?.use { input ->
                    val digest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        digest.update(buffer, 0, count)
                    }
                    digest.digest().joinToString("") { "%02x".format(it) }
                }
                encryptedMatches && sourceHash == source.sha256 &&
                    context.contentResolver.delete(source.uri, null, null) > 0
            } catch (_: Exception) {
                false
            }
            if (removed) deleted++ else kept++
        }
        return DeleteResult(deleted, kept, false)
    }

    // ---- Import, verification and Move & Encrypt ---------------------------------------------

    /**
     * Encrypts every supported file in the picked folder (nested folders included), then
     * decrypts each encrypted copy again and checks its SHA-256 and length against what was
     * read from the source. The album is only saved if every file verifies; otherwise all
     * encrypted copies are removed and nothing else is touched. Originals are never deleted
     * here: see [deleteVerifiedOriginals].
     */
    @Synchronized
    fun importFolder(treeUri: Uri, onProgress: (done: Int, total: Int, phase: String) -> Unit = { _, _, _ -> }): ImportResult {
        val source = DocumentFile.fromTreeUri(context, treeUri) ?: error("The selected folder is no longer available")
        require(source.isDirectory) { "Select a folder to import" }
        data class Pending(val doc: DocumentFile, val name: String, val relative: String)
        val pending = mutableListOf<Pending>()
        fun visit(directory: DocumentFile, relative: String) {
            directory.listFiles().forEach { child ->
                val name = child.name ?: return@forEach
                if (child.isDirectory) visit(child, if (relative.isEmpty()) name else "$relative/$name")
                else if (child.isFile && isSupportedMedia(name)) pending += Pending(child, name, relative)
            }
        }
        visit(source, "")
        require(pending.isNotEmpty()) { "That folder has no photos or videos Lumora can import" }

        val albumId = UUID.randomUUID().toString()
        val albumName = source.name ?: "Imported album"
        val albumDir = File(root, albumId).apply { mkdirs() }
        val entries = JSONArray()
        val verified = mutableListOf<VerifiedSource>()
        try {
            pending.forEachIndexed { i, entry ->
                onProgress(i, pending.size, "Encrypting")
                val lengthBefore = entry.doc.length()
                val modifiedBefore = entry.doc.lastModified()
                val photoId = UUID.randomUUID().toString()
                val destination = File(albumDir, "$photoId.lumora")
                val partial = File(albumDir, "$photoId.part")
                val written = context.contentResolver.openInputStream(entry.doc.uri)?.use { input ->
                    FileOutputStream(partial).use { out ->
                        SecureMediaFormat.encrypt(input, out, wrapper).also { out.fd.sync() }
                    }
                } ?: error("Couldn't read ${entry.name}")
                check(partial.renameTo(destination)) { "Couldn't save ${entry.name}" }

                onProgress(i, pending.size, "Verifying")
                val (plainLength, hash) = SecureMediaFormat.sha256Of(destination, wrapper)
                check(plainLength == written.plainLength && hash == written.sha256) {
                    "${entry.name} didn't verify after encryption, so nothing was imported"
                }
                check(lengthBefore <= 0 || lengthBefore == written.plainLength) {
                    "${entry.name} changed while it was being read, so nothing was imported"
                }
                entries.put(JSONObject()
                    .put("id", photoId)
                    .put("name", entry.name)
                    .put("relativePath", entry.relative)
                    .put("storedName", "$albumId/${destination.name}")
                    .put("size", written.plainLength)
                    .put("sha256", written.sha256))
                verified += VerifiedSource(entry.doc.uri, entry.name, written.plainLength, modifiedBefore, photoId, written.sha256)
            }
            onProgress(pending.size, pending.size, "Saving")
            val importedAt = System.currentTimeMillis()
            val index = readIndex()
            val albums = index.optJSONArray("albums") ?: JSONArray()
            albums.put(JSONObject().put("id", albumId).put("name", albumName).put("importedAt", importedAt).put("photos", entries))
            index.put("albums", albums)
            writeIndex(index)
            // Read the index back: the album must be there before anything may be deleted.
            val saved = items(albumId)
            check(saved.size == verified.size) { "The private album didn't save correctly, so nothing was imported" }
            val album = Album(albumId, albumName, saved.size, saved.count { it.isVideo }, importedAt)
            return ImportResult(album, verified, albumName, treeUri)
        } catch (error: Throwable) {
            albumDir.deleteRecursively()
            throw error
        }
    }

    /**
     * Deletes originals that [importFolder] encrypted and verified. Before each delete the
     * encrypted copy is checked again, and a source whose size or date changed since import is
     * kept. Folders are left in place.
     */
    fun deleteVerifiedOriginals(result: ImportResult, onProgress: (Int, Int) -> Unit = { _, _ -> }): DeleteResult {
        val stored = items(result.album.id).associateBy { it.id }
        var deleted = 0
        var kept = 0
        result.verifiedSources.forEachIndexed { i, source ->
            onProgress(i, result.verifiedSources.size)
            val ok = try {
                // The encrypted copy must still exist and still decrypt to the same bytes.
                val copy = stored[source.itemId]
                val copyOk = copy != null && SecureMediaFormat.sha256Of(copy.file, wrapper) == (source.length to source.sha256)
                val doc = DocumentFile.fromSingleUri(context, source.uri)
                val unchanged = doc != null && doc.exists() && doc.length() == source.length &&
                    (source.lastModified == 0L || doc.lastModified() == source.lastModified)
                copyOk && unchanged && DocumentsContract.deleteDocument(context.contentResolver, source.uri)
            } catch (_: Exception) {
                false
            }
            if (ok) deleted++ else kept++
        }
        // With every original gone, remove the folder too, so other gallery apps don't keep
        // showing an empty album. Only a folder with no files left at all is removed.
        val folderRemoved = kept == 0 && runCatching {
            val folder = DocumentFile.fromTreeUri(context, result.sourceTreeUri)
            folder != null && folder.isDirectory && !folder.hasAnyFile() && folder.delete()
        }.getOrDefault(false)
        return DeleteResult(deleted, kept, folderRemoved)
    }

    private fun DocumentFile.hasAnyFile(): Boolean = listFiles().any { !it.isDirectory || it.hasAnyFile() }

    // ---- Decrypt ---------------------------------------------------------------------------------

    /**
     * Writes every item of a private album back into the picked folder (keeping its sub-folders),
     * reads each written file back and checks it against the encrypted copy. Only when every item
     * verifies is the encrypted album removed; otherwise it stays as it was.
     */
    fun decryptAlbum(albumId: String, treeUri: Uri, itemIds: Set<String>? = null, onProgress: (Int, Int) -> Unit = { _, _ -> }): DecryptResult {
        val target = DocumentFile.fromTreeUri(context, treeUri) ?: error("The selected folder is no longer available")
        require(target.isDirectory && target.canWrite()) { "Lumora can't write to that folder. Pick another one." }
        val list = items(albumId).filter { itemIds == null || it.id in itemIds }
        require(list.isNotEmpty()) { "There's nothing here to decrypt" }
        val verified = mutableSetOf<String>()
        list.forEachIndexed { i, item ->
            onProgress(i, list.size)
            if (runCatching { restore(item, target) }.getOrDefault(false)) verified += item.id
        }
        val failed = list.size - verified.size
        if (itemIds == null) {
            if (failed == 0) deleteAlbum(albumId)
        } else {
            // Selected items: each one whose written copy checked out leaves Private Space; the rest stay.
            removeItemsAndFiles(albumId, verified)
        }
        return DecryptResult(verified.size, failed, failed == 0)
    }

    /**
     * Removes items from a private album after their decrypted copies were verified. The index is
     * updated first, then the encrypted files go. An album left with nothing in it is removed.
     */
    @Synchronized
    fun removeItemsAndFiles(albumId: String, ids: Set<String>) {
        if (ids.isEmpty()) return
        val files = items(albumId).filter { it.id in ids }.map { it.file }
        removeItems(albumId, ids)
        files.forEach { it.delete() }
        if (items(albumId).isEmpty()) deleteAlbum(albumId)
    }

    /** Restore into the shared media library; keep encryption unless every file verifies. */
    fun restoreAlbumToMediaStore(albumId: String, itemIds: Set<String>? = null, onProgress: (Int, Int) -> Unit = { _, _ -> }): Pair<Album, List<Uri>> {
        val album = albums().firstOrNull { it.id == albumId } ?: error("Encrypted album not found")
        val list = items(albumId).filter { itemIds == null || it.id in itemIds }
        require(list.isNotEmpty()) { "There's nothing here to move out" }
        val restored = mutableListOf<Uri>()
        try {
            list.forEachIndexed { index, item ->
                onProgress(index, list.size)
                val extension = item.name.substringAfterLast('.', "").lowercase()
                val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
                    ?: if (item.isVideo) "video/*" else "image/*"
                val collection = if (item.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                val relativePath = originalFolder(item)
                    // One folder for photos and videos alike, so the album comes back as one album.
                    ?: (Environment.DIRECTORY_PICTURES + "/Lumora/" + album.name.replace('/', '_').ifBlank { "Restored" } + "/" +
                        item.relativePath.trim('/').let { if (it.isEmpty()) "" else "$it/" })
                val values = android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
                    put(MediaStore.MediaColumns.MIME_TYPE, mime)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                        put(MediaStore.MediaColumns.IS_PENDING, 1)
                    }
                }
                val uri = context.contentResolver.insert(collection, values) ?: error("Couldn't create " + item.name + " in the media library")
                restored += uri
                val digest = MessageDigest.getInstance("SHA-256")
                var length = 0L
                context.contentResolver.openOutputStream(uri, "w")?.use { out ->
                    if (SecureMediaFormat.isCurrentFormat(item.file)) {
                        SecureMediaFormat.Reader(item.file, wrapper).use { reader ->
                            for (segment in 0 until reader.segmentCount) {
                                val bytes = reader.segment(segment)
                                out.write(bytes); digest.update(bytes); length += bytes.size
                            }
                        }
                    } else {
                        legacyStream(item.file).use { input ->
                            val buffer = ByteArray(64 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                out.write(buffer, 0, count); digest.update(buffer, 0, count); length += count
                            }
                        }
                    }
                } ?: error("Couldn't write " + item.name)
                val expected = item.sha256 ?: digest.digest().toHex()
                val check = MessageDigest.getInstance("SHA-256")
                var readLength = 0L
                context.contentResolver.openInputStream(uri)?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check.update(buffer, 0, count); readLength += count
                    }
                } ?: error("Couldn't verify " + item.name)
                check(readLength == length && check.digest().toHex() == expected) { item.name + " failed restore verification" }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    context.contentResolver.update(uri, android.content.ContentValues().apply {
                        put(MediaStore.MediaColumns.IS_PENDING, 0)
                    }, null, null)
                }
            }
            if (itemIds == null) deleteAlbum(albumId) else removeItemsAndFiles(albumId, list.map { it.id }.toSet())
            return album to restored
        } catch (error: Throwable) {
            restored.forEach { runCatching { context.contentResolver.delete(it, null, null) } }
            throw error
        }
    }

    /**
     * The phone folder an item came from (e.g. DCIM/Camera/), when it is one the media library
     * accepts for that kind of file; otherwise null, and the item goes to Pictures/Lumora/<album>.
     */
    private fun originalFolder(item: Item): String? {
        val path = item.originPath.ifBlank { item.relativePath }.trim('/')
        if (path.isEmpty() || path.split('/').any { it == ".." || it.isBlank() }) return null
        val top = path.substringBefore('/')
        val allowed = if (item.isVideo) setOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_PICTURES)
            else setOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES)
        return if (top in allowed) "$path/" else null
    }

    private fun restore(item: Item, target: DocumentFile): Boolean {
        var dir = target
        for (part in item.relativePath.split('/').filter { it.isNotBlank() }) {
            dir = dir.findFile(part)?.takeIf { it.isDirectory } ?: dir.createDirectory(part) ?: return false
        }
        val extension = item.name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (item.isVideo) "video/*" else "image/*"
        val doc = dir.createFile(mime, item.name) ?: return false
        val resolver = context.contentResolver
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            var length = 0L
            resolver.openOutputStream(doc.uri, "w")?.use { out ->
                if (SecureMediaFormat.isCurrentFormat(item.file)) {
                    SecureMediaFormat.Reader(item.file, wrapper).use { reader ->
                        for (s in 0 until reader.segmentCount) {
                            val chunk = reader.segment(s)
                            out.write(chunk); digest.update(chunk); length += chunk.size
                        }
                    }
                } else {
                    legacyStream(item.file).use { input ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n); digest.update(buffer, 0, n); length += n
                        }
                    }
                }
            } ?: return false.also { doc.delete() }
            val expected = item.sha256 ?: digest.digest().toHex()
            // Read the written file back: it has to match the encrypted copy byte for byte.
            val check = MessageDigest.getInstance("SHA-256")
            var readBack = 0L
            resolver.openInputStream(doc.uri)?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    check.update(buffer, 0, n); readBack += n
                }
            } ?: return false.also { doc.delete() }
            val ok = readBack == length && check.digest().toHex() == expected
            if (!ok) doc.delete()
            return ok
        } catch (error: Exception) {
            doc.delete()
            throw error
        }
    }

    // ---- Reading -------------------------------------------------------------------------------

    /** Decrypts a photo into memory. Nothing is written to disk. */
    fun readBytes(item: Item): ByteArray =
        if (SecureMediaFormat.isCurrentFormat(item.file)) SecureMediaFormat.decryptBytes(item.file, wrapper)
        else legacyDecrypt(item.file)

    /** Streams a video for MediaPlayer / MediaMetadataRetriever without a plaintext copy. */
    fun openVideo(item: Item): MediaDataSource {
        check(SecureMediaFormat.isCurrentFormat(item.file)) { "This video is still being upgraded. Try again in a moment." }
        val reader = SecureMediaFormat.Reader(item.file, wrapper)
        return object : MediaDataSource() {
            override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int) = reader.readAt(position, buffer, offset, size)
            override fun getSize() = reader.plainLength
            override fun close() = reader.close()
        }
    }

    /** True when files from Lumora 1.x still need upgrading to the current format. */
    fun hasLegacyItems(): Boolean = albums().any { album -> items(album.id).any { !SecureMediaFormat.isCurrentFormat(it.file) } }

    /**
     * Re-encrypts files from Lumora 1.x into the current format. Each file is written to a
     * temporary file, verified, and only then swapped in; a file that fails stays as it was.
     */
    fun upgradeLegacyItems(onProgress: (Int, Int) -> Unit = { _, _ -> }): Int {
        val legacy = albums().flatMap { items(it.id) }.filterNot { SecureMediaFormat.isCurrentFormat(it.file) }
        var upgraded = 0
        legacy.forEachIndexed { i, item ->
            onProgress(i, legacy.size)
            val temp = File(item.file.parentFile, item.file.name + ".upgrade")
            try {
                val written = legacyStream(item.file).use { input ->
                    FileOutputStream(temp).use { out -> SecureMediaFormat.encrypt(input, out, wrapper).also { out.fd.sync() } }
                }
                val (length, hash) = SecureMediaFormat.sha256Of(temp, wrapper)
                if (length == written.plainLength && hash == written.sha256 && temp.renameTo(item.file)) {
                    upgraded++
                    synchronized(this) {
                        val index = readIndex()
                        index.optJSONArray("albums").objects().flatMap { it.optJSONArray("photos").objects() }
                            .firstOrNull { it.optString("id") == item.id }?.put("sha256", hash)?.put("size", length)
                        writeIndex(index)
                    }
                }
            } catch (_: Throwable) {
                // Keep the 1.x file; it can still be opened and will be tried again next unlock.
            } finally {
                temp.delete()
            }
        }
        return upgraded
    }

    // ---- Internals -----------------------------------------------------------------------------

    @Synchronized
    private fun readIndex(): JSONObject {
        if (indexFile.isFile) return JSONObject(String(SecureMediaFormat.decryptBytes(indexFile, wrapper), Charsets.UTF_8))
        if (legacyIndexFile.isFile) {
            // Lumora 1.x kept the index as plain JSON. Encrypt it and remove the readable copy.
            val legacy = JSONObject(legacyIndexFile.readText())
            writeIndex(legacy)
            legacyIndexFile.delete()
            return legacy
        }
        return JSONObject().put("albums", JSONArray())
    }

    @Synchronized
    private fun writeIndex(index: JSONObject) {
        val temp = File(root, "index.lmr.tmp")
        FileOutputStream(temp).use { out ->
            out.write(SecureMediaFormat.encryptBytes(index.toString().toByteArray(Charsets.UTF_8), wrapper))
            out.fd.sync()
        }
        if (!temp.renameTo(indexFile)) {
            indexFile.delete()
            check(temp.renameTo(indexFile)) { "Couldn't save the private index" }
        }
    }

    private fun legacyKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        return store.getKey(legacyKeyAlias, null) as? SecretKey ?: error("The 1.x Private Space key is missing")
    }

    private fun legacyStream(file: File): java.io.InputStream {
        val input = file.inputStream()
        try {
            val iv = ByteArray(12)
            require(input.read(iv) == iv.size) { "Invalid encrypted media file" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, legacyKey(), GCMParameterSpec(128, iv))
            return CipherInputStream(input, cipher)
        } catch (error: Throwable) {
            input.close()
            throw error
        }
    }

    private fun legacyDecrypt(file: File): ByteArray = legacyStream(file).use { it.readBytes() }

    private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

    companion object {
        private val imageTypes = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp")
        private val videoTypes = setOf("mp4", "mkv", "mov", "webm", "3gp", "m4v")

        fun isVideoName(name: String) = name.substringAfterLast('.', "").lowercase() in videoTypes
        fun isSupportedMedia(name: String) = name.substringAfterLast('.', "").lowercase().let { it in imageTypes || it in videoTypes }

        /** Removes plaintext previews that Lumora 1.x left in the cache. Call at app start. */
        fun wipeLegacyPreviews(context: Context) {
            context.cacheDir.listFiles()?.filter { it.name.startsWith("private-preview-") }?.forEach { it.delete() }
        }
    }
}
