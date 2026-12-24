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
    data class Album(
        val id: String, val name: String, val itemCount: Int, val videoCount: Int, val importedAt: Long,
        val sourceLumoraAlbumId: String? = null,
        /** The item the owner chose as cover, while it is still in the album; null means the newest item. */
        val coverItemId: String? = null
    )

    data class Item(
        val id: String,
        val albumId: String,
        val name: String,
        val relativePath: String,
        val file: File,
        val isVideo: Boolean,
        val sha256: String?,
        /** Where an item added straight into an album came from (e.g. DCIM/Camera), for moving it back. */
        val originPath: String = "",
        /** Plain size in bytes as recorded at import; 0 when unknown (older albums). */
        val size: Long = 0L,
        /** When the photo or video was taken, in seconds; 0 until known. Albums sort by it, newest first. */
        val dateSeconds: Long = 0L
    )

    /** One source file that was encrypted and verified, kept until the owner confirms deleting it. */
    data class VerifiedSource(
        val uri: Uri, val name: String, val length: Long, val lastModified: Long,
        val itemId: String, val sha256: String
    )

    data class ImportResult(val album: Album, val verifiedSources: List<VerifiedSource>, val sourceFolderName: String, val sourceTreeUri: Uri)

    /** [keptNames] are the originals that stayed where they were, so the owner can be told which. */
    data class DeleteResult(val deleted: Int, val kept: Int, val folderRemoved: Boolean = false, val keptNames: List<String> = emptyList())

    /**
     * What Move out did: [uris] covers every item now outside Private Space, [skipped] of them
     * because the exact same file (same name, size and bytes) was already in the folder.
     */
    data class RestoreResult(val album: Album, val uris: List<Uri>, val skipped: Int, val folders: List<String>)

    data class DecryptResult(val restored: Int, val failed: Int, val encryptedRemoved: Boolean)

    private val root = File(context.filesDir, "private_space").apply { mkdirs() }
    private val indexFile = File(root, "index.lmr")
    /** Each item's tile, encrypted like everything else here and named by the item's random id. */
    val thumbnails = SealedThumbnails(File(root, "thumbs"), File(root, "thumbs.key"), wrapper)
    private val legacyIndexFile = File(root, "index.json")
    private val legacyKeyAlias = "com.aman.lumora.private-space.aes"

    // ---- Index -------------------------------------------------------------------------------

    fun albums(): List<Album> = readIndex().optJSONArray("albums").objects().map { item ->
        val photos = item.optJSONArray("photos").objects()
        val coverId = item.optString("coverId").takeIf { id -> id.isNotBlank() && photos.any { it.optString("id") == id } }
        Album(item.getString("id"), item.getString("name"), photos.size,
            photos.count { isVideoName(it.optString("name")) }, item.optLong("importedAt"),
            item.optString("sourceLumoraAlbumId").takeIf { it.isNotBlank() }, coverId)
    }.sortedByDescending { it.importedAt }

    fun items(albumId: String): List<Item> {
        val album = readIndex().optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId } ?: return emptyList()
        return album.optJSONArray("photos").objects().mapNotNull { item -> itemFrom(albumId, item) }
    }

    private fun itemFrom(albumId: String, item: JSONObject): Item? {
        val file = File(root, item.optString("storedName"))
        return if (!file.isFile) null else Item(item.getString("id"), albumId, item.getString("name"),
            item.optString("relativePath"), file, isVideoName(item.getString("name")),
            item.optString("sha256").takeIf { it.isNotBlank() }, item.optString("originPath"), item.optLong("size"), item.optLong("date"))
    }

    /**
     * Each album's cover, read from the index in one go: the item the owner chose while it is
     * still there, otherwise the newest item (the first one the album shows).
     */
    fun coverItems(): Map<String, Item> = readIndex().optJSONArray("albums").objects().mapNotNull { album ->
        val albumId = album.getString("id")
        val photos = album.optJSONArray("photos").objects()
        val chosen = album.optString("coverId").takeIf { it.isNotBlank() }
            ?.let { id -> photos.firstOrNull { it.optString("id") == id } }?.let { itemFrom(albumId, it) }
        val cover = chosen ?: photos.mapNotNull { itemFrom(albumId, it) }
            .sortedWith(compareByDescending<Item> { it.dateSeconds }.thenBy { it.name.lowercase() }).firstOrNull()
        cover?.let { albumId to it }
    }.toMap()

    /** Makes [itemId] the album's cover, or goes back to the newest item when it is null. Kept in the encrypted index. */
    @Synchronized
    fun setCover(albumId: String, itemId: String?) {
        val index = readIndex()
        val album = index.optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId } ?: return
        if (itemId == null) album.remove("coverId") else album.put("coverId", itemId)
        writeIndex(index)
    }

    /** Newest first, photos and videos together, the same order as the gallery outside. */
    fun sortedItems(albumId: String): List<Item> =
        items(albumId).sortedWith(compareByDescending<Item> { it.dateSeconds }.thenBy { it.name.lowercase() })

    /**
     * Older private albums didn't record when each item was taken, and items added without a capture
     * date were given the day they were copied to the phone. Works each one out once, from the file
     * name (IMG_20231201_123456 and the like) or the photo's EXIF or the video's own date, reading
     * the encrypted file in memory only, and saves it in the index. Returns how many dates changed.
     */
    @Synchronized
    fun fillMissingDates(albumId: String): Int {
        val index = readIndex()
        val entries = index.optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId }
            ?.optJSONArray("photos").objects()
        var changed = 0
        var marked = false
        entries.forEach { entry ->
            val saved = entry.optLong("date")
            if (saved > 0 && entry.optBoolean("dateChecked")) return@forEach
            val item = itemFrom(albumId, entry) ?: return@forEach
            fun own() = runCatching { dateFromContent(item) }.getOrNull()
            val date = when {
                saved <= 0L -> DateGuess.fromName(item.name) ?: own()
                // The file's own date is the better one when it has one; otherwise the name's.
                DateGuess.looksLikeCopyDate(saved, item.name) -> own() ?: DateGuess.fromName(item.name)
                else -> null
            }
            if (date != null && date > 0 && date != saved) {
                entry.put("date", date)
                changed++
            }
            if (entry.optLong("date") > 0) {
                entry.put("dateChecked", true)
                marked = true
            }
        }
        if (marked) writeIndex(index)
        return changed
    }

    private fun dateFromContent(item: Item): Long? {
        if (!SecureMediaFormat.isCurrentFormat(item.file)) return null
        if (item.isVideo) {
            val retriever = android.media.MediaMetadataRetriever()
            return try {
                retriever.setDataSource(openVideo(item))
                DateGuess.fromVideo(retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DATE))
            } finally {
                runCatching { retriever.release() }
            }
        }
        SecureMediaFormat.Reader(item.file, wrapper).use { reader ->
            val stream = object : java.io.InputStream() {
                var position = 0L
                override fun read(): Int {
                    val one = ByteArray(1)
                    return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xff
                }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (len == 0) return 0
                    val n = reader.readAt(position, b, off, len)
                    if (n > 0) position += n
                    return n
                }
            }
            val exif = androidx.exifinterface.media.ExifInterface(stream)
            return DateGuess.fromExif(exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME_ORIGINAL))
                ?: DateGuess.fromExif(exif.getAttribute(androidx.exifinterface.media.ExifInterface.TAG_DATETIME))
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
        items(albumId).forEach { thumbnails.remove(it.id) }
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
                    .put("sha256", written.sha256)
                    .put("date", entry.photo.dateSeconds))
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
            HiddenTiles.wipe(context)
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
                    .put("sha256", result.sha256)
                    .put("date", photo.dateSeconds))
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
            HiddenTiles.wipe(context)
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
        ids.forEach(thumbnails::remove)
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
        val keptNames = mutableListOf<String>()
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
                encryptedMatches && sourceHash == source.sha256 && deleteSource(source.uri)
            } catch (_: Exception) {
                false
            }
            if (removed) deleted++ else { kept++; keptNames += source.name }
        }
        HiddenTiles.wipe(context)
        return DeleteResult(deleted, kept, false, keptNames)
    }

    /**
     * Removes one verified original, whatever kind it is: a media library item, a file in a
     * hidden album (needs All files access) or a document in a folder the owner granted.
     * Hidden albums' files are never in the media library, so a plain media delete used to
     * fail for every one of them and leave the whole album behind.
     */
    private fun deleteSource(uri: Uri): Boolean {
        return when {
            uri.scheme == "file" -> {
                val file = File(uri.path ?: return false)
                file.isFile && file.delete()
            }
            uri.scheme == "content" && uri.authority == MediaStore.AUTHORITY ->
                context.contentResolver.delete(uri, null, null) > 0
            uri.scheme == "content" && DocumentsContract.isDocumentUri(context, uri) ->
                DocumentsContract.deleteDocument(context.contentResolver, uri)
            else -> false
        }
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
                    .put("sha256", written.sha256)
                    .put("date", modifiedBefore / 1000))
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
            HiddenTiles.wipe(context)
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
        HiddenTiles.wipe(context)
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

    /**
     * Moves items back out of Private Space; keeps the encrypted copies unless every file verifies.
     * Each item goes back to the folder it came from when that folder still exists (a hidden
     * folder is written to directly, so it stays hidden), otherwise into one flat
     * Pictures/Lumora/<album> folder. A file that is already there with the same name, size and
     * bytes isn't copied a second time.
     */
    fun restoreAlbumToMediaStore(albumId: String, itemIds: Set<String>? = null, onProgress: (Int, Int) -> Unit = { _, _ -> }): RestoreResult {
        val album = albums().firstOrNull { it.id == albumId } ?: error("Encrypted album not found")
        val list = items(albumId).filter { itemIds == null || it.id in itemIds }
        require(list.isNotEmpty()) { "There's nothing here to move out" }
        val flat = Environment.DIRECTORY_PICTURES + "/Lumora/" +
            album.name.replace('/', '_').replace('\\', '_').trim().trimStart('.').ifBlank { "Restored" } + "/"
        val targets = mutableMapOf<Pair<String, Boolean>, RestoreTarget>()
        val written = mutableListOf<Uri>()     // created by this move: removed again if it fails
        val all = mutableListOf<Uri>()         // every item now outside, already-there copies included
        val folders = linkedSetOf<String>()
        var skipped = 0
        try {
            list.forEachIndexed { index, item ->
                onProgress(index, list.size)
                val path = item.originPath.ifBlank { item.relativePath }.trim('/')
                val target = targets.getOrPut(path to item.isVideo) { targetFor(path, item.isVideo, flat) }
                folders += target.label
                val already = existingCopy(item, target)
                if (already != null) {
                    all += already
                    skipped++
                } else {
                    val uri = when (target) {
                        is RestoreTarget.Folder -> writeToFolder(item, target.dir)
                        is RestoreTarget.Media -> writeToMediaStore(item, target.relativePath)
                    }
                    written += uri
                    all += uri
                }
            }
            if (itemIds == null) deleteAlbum(albumId) else removeItemsAndFiles(albumId, list.map { it.id }.toSet())
            return RestoreResult(album, all, skipped, folders.toList())
        } catch (error: Throwable) {
            written.forEach { uri ->
                runCatching { if (uri.scheme == "file") File(uri.path!!).delete() else context.contentResolver.delete(uri, null, null) }
            }
            throw error
        }
    }

    private sealed interface RestoreTarget {
        val label: String
        /** A media library folder such as `DCIM/Camera/`. */
        data class Media(val relativePath: String) : RestoreTarget {
            override val label: String get() = relativePath.trim('/')
        }
        /** A hidden (.nomedia) folder, written with All files access so it stays hidden. */
        data class Folder(val dir: File) : RestoreTarget {
            override val label: String get() =
                dir.absolutePath.removePrefix(Environment.getExternalStorageDirectory().absolutePath).trim('/')
        }
    }

    /** Where an item from [path] goes back to: its own folder if it still exists, else [flat]. */
    private fun targetFor(path: String, isVideo: Boolean, flat: String): RestoreTarget {
        val fallback = RestoreTarget.Media(flat)
        if (path.isEmpty() || path.split('/').any { it.isBlank() || it == "." || it == ".." }) return fallback
        val dir = LumoraOnlyFolders.findFolder(path)
        if (dir != null) {
            if (File(dir, ".nomedia").exists()) {
                // Its hidden album: write there directly so it stays out of other galleries.
                return if (LumoraOnlyFolders.hasAllFilesAccess() && dir.canWrite()) RestoreTarget.Folder(dir) else fallback
            }
            val relative = dir.absolutePath.removePrefix(Environment.getExternalStorageDirectory().absolutePath).trim('/')
            return if (mediaStoreTakes(relative, isVideo)) RestoreTarget.Media("$relative/") else fallback
        }
        // Without All files access the folder may not be visible as a file; the media library
        // still knows it (with its real upper and lower case) while it holds any photo or video.
        val known = mediaStoreFolder(path) ?: return fallback
        return if (mediaStoreTakes(known, isVideo)) RestoreTarget.Media("$known/") else fallback
    }

    private fun mediaStoreTakes(relative: String, isVideo: Boolean): Boolean {
        val top = relative.substringBefore('/')
        val allowed = if (isVideo) listOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_MOVIES, Environment.DIRECTORY_PICTURES)
            else listOf(Environment.DIRECTORY_DCIM, Environment.DIRECTORY_PICTURES)
        return allowed.any { it.equals(top, ignoreCase = true) }
    }

    /** The folder as the media library spells it (e.g. `Pictures/Gallery/owner/HM`), if it lists anything there. */
    private fun mediaStoreFolder(path: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return null
        return runCatching {
            context.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.MediaColumns.RELATIVE_PATH),
                "${MediaStore.MediaColumns.RELATIVE_PATH} = ? COLLATE NOCASE", arrayOf("$path/"), null)?.use { c ->
                if (c.moveToFirst()) c.getString(0)?.trim('/') else null
            }
        }.getOrNull()
    }

    /** The item's plain size and SHA-256, read from the encrypted copy when the index doesn't have them. */
    private fun fingerprint(item: Item): Pair<Long, String> {
        val known = item.sha256
        if (item.size > 0 && known != null) return item.size to known
        if (SecureMediaFormat.isCurrentFormat(item.file)) return SecureMediaFormat.sha256Of(item.file, wrapper)
        val digest = MessageDigest.getInstance("SHA-256")
        var length = 0L
        legacyStream(item.file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n < 0) break
                digest.update(buffer, 0, n); length += n
            }
        }
        return length to digest.digest().toHex()
    }

    private fun hashOf(uri: Uri): Pair<Long, String>? = context.contentResolver.openInputStream(uri)?.use { input ->
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(64 * 1024)
        var length = 0L
        while (true) {
            val n = input.read(buffer)
            if (n < 0) break
            digest.update(buffer, 0, n); length += n
        }
        length to digest.digest().toHex()
    }

    /** A file already in [target] with the item's name, size and bytes, or null. */
    private fun existingCopy(item: Item, target: RestoreTarget): Uri? = runCatching {
        val candidates = mutableListOf<Pair<Uri, Long>>()
        when (target) {
            is RestoreTarget.Folder -> File(target.dir, item.name).takeIf { it.isFile }?.let { candidates += Uri.fromFile(it) to it.length() }
            is RestoreTarget.Media -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val collection = if (item.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
                context.contentResolver.query(collection, arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.SIZE),
                    "${MediaStore.MediaColumns.RELATIVE_PATH} = ? COLLATE NOCASE AND ${MediaStore.MediaColumns.DISPLAY_NAME} = ? COLLATE NOCASE",
                    arrayOf(target.relativePath, item.name), null)?.use { c ->
                    while (c.moveToNext()) candidates += android.content.ContentUris.withAppendedId(collection, c.getLong(0)) to c.getLong(1)
                }
            }
        }
        if (candidates.isEmpty()) return@runCatching null
        val print = fingerprint(item)
        candidates.firstOrNull { (uri, size) -> size == print.first && hashOf(uri) == print }?.first
    }.getOrNull()

    /** Streams the item's plain bytes into [out]; returns length and SHA-256 of what was written. */
    private fun writePlain(item: Item, out: java.io.OutputStream): Pair<Long, String> {
        val digest = MessageDigest.getInstance("SHA-256")
        var length = 0L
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
        return length to digest.digest().toHex()
    }

    private fun writeToMediaStore(item: Item, relativePath: String): Uri {
        val extension = item.name.substringAfterLast('.', "").lowercase()
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(extension)
            ?: if (item.isVideo) "video/*" else "image/*"
        val collection = if (item.isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val values = android.content.ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, item.name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
        }
        val uri = context.contentResolver.insert(collection, values) ?: error("Couldn't create " + item.name + " in the media library")
        try {
            val (length, hash) = context.contentResolver.openOutputStream(uri, "w")?.use { writePlain(item, it) }
                ?: error("Couldn't write " + item.name)
            val expected = item.sha256 ?: hash
            check(hashOf(uri) == (length to expected)) { item.name + " failed restore verification" }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                context.contentResolver.update(uri, android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }, null, null)
            }
            return uri
        } catch (error: Throwable) {
            runCatching { context.contentResolver.delete(uri, null, null) }
            throw error
        }
    }

    private fun writeToFolder(item: Item, dir: File): Uri {
        val safeName = item.name.substringAfterLast('/').substringAfterLast('\\').trimStart('.').ifBlank { "media" }
        val name = BinRules.freeName(safeName) { File(dir, it).exists() }
        val file = File(dir, name)
        try {
            val (length, hash) = FileOutputStream(file).use { out -> writePlain(item, out).also { out.fd.sync() } }
            val expected = item.sha256 ?: hash
            check(hashOf(Uri.fromFile(file)) == (length to expected)) { item.name + " failed restore verification" }
            return Uri.fromFile(file)
        } catch (error: Throwable) {
            file.delete()
            throw error
        }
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
