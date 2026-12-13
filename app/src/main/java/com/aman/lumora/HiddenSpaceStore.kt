package com.aman.lumora

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest
import java.util.UUID

/**
 * Hidden Space stores plaintext media under app-private filesDir. Other apps cannot normally
 * browse this directory, but the bytes are NOT encrypted. Never describe this as encryption.
 */
class HiddenSpaceStore(context: Context) {
    data class Album(val id: String, val name: String, val itemCount: Int, val videoCount: Int)
    private data class Entry(
        val id: String, val name: String, val relativePath: String, val mimeType: String,
        val dateSeconds: Long, val storedPath: String
    )

    private val root = File(context.filesDir, "hidden_space").apply { mkdirs() }
    private val index = File(root, "index.json")
    private val resolver = context.contentResolver

    @Synchronized
    fun albums(): List<Album> = readIndex().optJSONArray("albums").objects().map { a ->
        val entries = a.optJSONArray("items").objects()
        Album(a.getString("id"), a.getString("name"), entries.size,
            entries.count { it.optString("mimeType").startsWith("video/") })
    }.sortedByDescending { it.id }

    @Synchronized
    fun importGalleryAlbum(
        name: String,
        photos: List<GalleryPhoto>,
        onProgress: (Int, Int) -> Unit = { _, _ -> }
    ): Album {
        val source = photos.distinctBy { it.uri.toString() }
        require(source.isNotEmpty()) { "This album has no media to move" }
        val id = UUID.randomUUID().toString()
        val albumDir = File(root, id).apply { check(mkdirs()) }
        val entries = JSONArray()
        try {
            source.forEachIndexed { index, photo ->
                onProgress(index, source.size)
                val relative = photo.folderPath.trim('/').replace('\\', '/')
                    .split('/').filter { it.isNotBlank() && it != "." && it != ".." }
                    .joinToString(File.separator)
                val folder = if (relative.isBlank()) albumDir else File(albumDir, relative)
                check(folder.canonicalPath.startsWith(albumDir.canonicalPath + File.separator) || folder == albumDir)
                check(folder.mkdirs() || folder.isDirectory)
                val safeName = photo.name.substringAfterLast('/').substringAfterLast('\\').ifBlank { "media" }
                var destination = File(folder, safeName)
                var suffix = 1
                while (destination.exists()) {
                    val dot = safeName.lastIndexOf('.')
                    val candidate = if (dot > 0) safeName.substring(0, dot) + " ($suffix)" + safeName.substring(dot)
                        else "$safeName ($suffix)"
                    destination = File(folder, candidate); suffix++
                }
                val temp = File(destination.parentFile, destination.name + ".partial")
                val digest = MessageDigest.getInstance("SHA-256")
                var length = 0L
                resolver.openInputStream(photo.uri)?.use { input ->
                    FileOutputStream(temp).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            val count = input.read(buffer)
                            if (count < 0) break
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                            length += count
                        }
                        output.fd.sync()
                    }
                } ?: error("Couldn't read ${photo.name}")
                val sourceHash = digest.digest().toHex()
                val check = MessageDigest.getInstance("SHA-256")
                var checkLength = 0L
                temp.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        check.update(buffer, 0, count); checkLength += count
                    }
                }
                check(checkLength == length && check.digest().toHex() == sourceHash) {
                    "${photo.name} failed verification. No originals were removed."
                }
                check(temp.renameTo(destination)) { "Couldn't save ${photo.name}" }
                entries.put(JSONObject()
                    .put("id", UUID.randomUUID().toString())
                    .put("name", destination.name)
                    .put("relativePath", relative.replace(File.separatorChar, '/'))
                    .put("mimeType", photo.mimeType)
                    .put("dateSeconds", photo.dateSeconds)
                    .put("sourceUri", photo.uri.toString())
                    .put("storedPath", destination.relativeTo(albumDir).path.replace(File.separatorChar, '/')))
            }
            val data = readIndex()
            val list = data.optJSONArray("albums") ?: JSONArray()
            list.put(JSONObject().put("id", id).put("name", name).put("items", entries))
            data.put("albums", list)
            writeIndex(data)
            val saved = albums().firstOrNull { it.id == id } ?: error("Hidden album index couldn't be verified")
            check(saved.itemCount == source.size) { "Hidden album verification failed" }
            return saved
        } catch (error: Throwable) {
            albumDir.deleteRecursively()
            throw error
        }
    }

    /**
     * Only MediaStore sources whose current bytes still match the verified app-private copy
     * may be offered to Android's delete confirmation. Changed sources are deliberately kept.
     */
    fun verifiedMediaStoreSources(albumId: String): List<Uri> {
        val album = readIndex().optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId }
            ?: return emptyList()
        val dir = File(root, albumId)
        return album.optJSONArray("items").objects().mapNotNull { item ->
            val uri = Uri.parse(item.optString("sourceUri"))
            if (uri.scheme != "content" || uri.authority != "media") return@mapNotNull null
            val file = File(dir, item.optString("storedPath"))
            if (!file.isFile || !file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) return@mapNotNull null
            runCatching {
                val localDigest = MessageDigest.getInstance("SHA-256")
                var localLength = 0L
                file.inputStream().use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        localDigest.update(buffer, 0, count); localLength += count
                    }
                }
                val sourceDigest = MessageDigest.getInstance("SHA-256")
                var sourceLength = 0L
                resolver.openInputStream(uri)?.use { input ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.read(buffer)
                        if (count < 0) break
                        sourceDigest.update(buffer, 0, count); sourceLength += count
                    }
                } ?: return@runCatching false
                localLength == sourceLength && localDigest.digest().toHex() == sourceDigest.digest().toHex()
            }.getOrDefault(false).takeIf { it }?.let { uri }
        }
    }

    fun photos(albumId: String): List<GalleryPhoto> {
        val album = readIndex().optJSONArray("albums").objects().firstOrNull { it.optString("id") == albumId }
            ?: return emptyList()
        val albumName = album.optString("name")
        val dir = File(root, albumId)
        return album.optJSONArray("items").objects().mapNotNull { item ->
            val file = File(dir, item.optString("storedPath"))
            if (!file.isFile || !file.canonicalPath.startsWith(dir.canonicalPath + File.separator)) return@mapNotNull null
            val mime = item.optString("mimeType", "image/*")
            GalleryPhoto(
                key = "hidden:${item.optString("id")}",
                uri = Uri.fromFile(file),
                name = item.optString("name", file.name),
                dateSeconds = item.optLong("dateSeconds"),
                albumKey = "hidden:$albumId",
                albumName = albumName,
                folderPath = item.optString("relativePath"),
                isVideo = mime.startsWith("video/"),
                mimeType = mime
            )
        }
    }

    @Synchronized
    fun deleteAlbum(albumId: String) {
        val data = readIndex()
        val kept = JSONArray()
        data.optJSONArray("albums").objects().forEach { album ->
            if (album.optString("id") == albumId) File(root, albumId).deleteRecursively() else kept.put(album)
        }
        data.put("albums", kept)
        writeIndex(data)
    }

    @Synchronized
    private fun readIndex(): JSONObject = if (index.isFile) JSONObject(index.readText()) else JSONObject().put("albums", JSONArray())

    @Synchronized
    private fun writeIndex(data: JSONObject) {
        val temp = File(root, "index.json.tmp")
        temp.writeText(data.toString())
        if (!temp.renameTo(index)) {
            index.delete()
            check(temp.renameTo(index)) { "Couldn't save Hidden Space index" }
        }
    }

    private fun ByteArray.toHex() = joinToString("") { "%02x".format(it) }
}

private fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
