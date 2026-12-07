package com.aman.lumora

import android.content.Context
import android.net.Uri
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.CipherOutputStream
import javax.crypto.spec.GCMParameterSpec

/**
 * Encrypted, app-private storage for Private Space.
 *
 * Each imported source file is encrypted independently with AES-256-GCM.
 * Album names and relative paths are retained in the private index so folder
 * grouping can be reconstructed without exposing plaintext media in shared storage.
 */
class PrivateSpaceStore(private val context: Context) {
    data class Album(
        val id: String,
        val name: String,
        val photoCount: Int,
        val importedAt: Long
    )

    data class Photo(
        val id: String,
        val albumId: String,
        val name: String,
        val relativePath: String,
        val encryptedFile: File
    )

    private val root = File(context.filesDir, "private_space").apply { mkdirs() }
    private val indexFile = File(root, "index.json")
    private val keyAlias = "com.aman.lumora.private-space.aes"

    fun albums(): List<Album> = readIndex().optJSONArray("albums").asList().map { item ->
        Album(item.getString("id"), item.getString("name"), item.getJSONArray("photos").length(),
            item.optLong("importedAt"))
    }.sortedByDescending { it.importedAt }

    fun photos(albumId: String): List<Photo> {
        val album = readIndex().optJSONArray("albums").asList()
            .firstOrNull { it.optString("id") == albumId } ?: return emptyList()
        return album.getJSONArray("photos").asList().mapNotNull { item ->
            val file = File(root, item.optString("storedName"))
            if (!file.isFile) null else Photo(item.getString("id"), albumId,
                item.getString("name"), item.optString("relativePath"), file)
        }
    }

    /** Imports an entire picked folder, retaining all nested folder paths. */
    @Synchronized
    fun importAlbum(treeUri: Uri, requestedName: String? = null): Album {
        val source = DocumentFile.fromTreeUri(context, treeUri)
            ?: error("The selected folder is no longer available")
        require(source.isDirectory) { "Select a folder to import" }
        val albumId = UUID.randomUUID().toString()
        val albumName = requestedName?.takeIf { it.isNotBlank() } ?: source.name ?: "Imported album"
        val albumDir = File(root, albumId).apply { mkdirs() }
        val entries = JSONArray()
        var count = 0

        fun visit(directory: DocumentFile, relative: String) {
            directory.listFiles().forEach { child ->
                val name = child.name ?: "Untitled"
                if (child.isDirectory) {
                    visit(child, if (relative.isEmpty()) name else "$relative/$name")
                } else if (child.isFile && isSupportedMedia(name)) {
                    val photoId = UUID.randomUUID().toString()
                    val storedName = "$photoId.lumora"
                    val destination = File(albumDir, storedName)
                    context.contentResolver.openInputStream(child.uri)?.use { input ->
                        encryptToFile(input, destination)
                    } ?: error("Unable to read $name")
                    entries.put(JSONObject().apply {
                        put("id", photoId)
                        put("name", name)
                        put("relativePath", relative)
                        put("storedName", "$albumId/$storedName")
                    })
                    count++
                }
            }
        }

        try {
            visit(source, "")
            require(count > 0) { "The selected folder contains no supported photos or videos" }
            val index = readIndex()
            val albumArray = index.optJSONArray("albums") ?: JSONArray()
            albumArray.put(JSONObject().apply {
                put("id", albumId)
                put("name", albumName)
                put("importedAt", System.currentTimeMillis())
                put("photos", entries)
            })
            index.put("albums", albumArray)
            writeIndex(index)
            return Album(albumId, albumName, count, System.currentTimeMillis())
        } catch (error: Throwable) {
            albumDir.deleteRecursively()
            throw error
        }
    }

    /** Decrypts one item to cache for display/share; never writes plaintext to shared storage. */
    fun openForViewing(photo: Photo): File {
        val output = File(context.cacheDir, "private-preview-${photo.id}-${photo.name}")
        decryptToFile(photo.encryptedFile, output)
        return output
    }

    fun clearViewingCache() {
        context.cacheDir.listFiles()?.filter { it.name.startsWith("private-preview-") }?.forEach { it.delete() }
    }

    @Synchronized
    fun deleteAlbum(albumId: String) {
        val index = readIndex()
        val albums = index.optJSONArray("albums") ?: JSONArray()
        val kept = JSONArray()
        for (i in 0 until albums.length()) {
            val item = albums.getJSONObject(i)
            if (item.optString("id") == albumId) File(root, albumId).deleteRecursively()
            else kept.put(item)
        }
        index.put("albums", kept)
        writeIndex(index)
    }

    private fun encryptToFile(input: java.io.InputStream, destination: File) {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, getOrCreateKey())
        FileOutputStream(destination).use { fileOut ->
            fileOut.write(cipher.iv)
            CipherOutputStream(fileOut, cipher).use { cipherOut -> input.copyTo(cipherOut) }
        }
    }

    private fun decryptToFile(source: File, destination: File) {
        source.inputStream().use { input ->
            val iv = ByteArray(12)
            require(input.read(iv) == iv.size) { "Invalid encrypted media file" }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, getOrCreateKey(), GCMParameterSpec(128, iv))
            FileOutputStream(destination).use { output ->
                CipherOutputStream(output, cipher).use { cipherOut -> input.copyTo(cipherOut) }
            }
        }
    }

    private fun getOrCreateKey(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(keyAlias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(keyAlias,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    private fun readIndex(): JSONObject = if (indexFile.isFile) {
        JSONObject(indexFile.readText())
    } else JSONObject().put("albums", JSONArray())

    private fun writeIndex(index: JSONObject) {
        val temp = File(root, "index.tmp")
        temp.writeText(index.toString())
        if (!temp.renameTo(indexFile)) {
            indexFile.writeText(temp.readText())
            temp.delete()
        }
    }

    private fun JSONArray?.asList(): List<JSONObject> {
        if (this == null) return emptyList()
        return (0 until length()).map { getJSONObject(it) }
    }

    private fun isSupportedMedia(name: String): Boolean =
        name.substringAfterLast('.', "").lowercase() in setOf(
            "jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp",
            "mp4", "mkv", "mov", "webm", "3gp"
        )
}
