package com.aman.lumora

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.DocumentsContract
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/** A photo Lumora can show. [key] is stable across launches and is what albums store. */
data class GalleryPhoto(
    val key: String,
    val uri: Uri,
    val name: String,
    val dateSeconds: Long,
    val albumKey: String,
    val albumName: String,
    val folderPath: String,
    val isVideo: Boolean = false,
    val mimeType: String = "image/*",
    /** Video length in milliseconds, when the media library knows it; 0 when unknown. */
    val durationMs: Long = 0L,
    /** The folder as Android names it, case kept, e.g. `DCIM/Camera`; empty when unknown. */
    val relativePath: String = "",
    /** MediaStore volume, e.g. `external_primary` or an SD card's id; empty when unknown. */
    val volume: String = "",
    /** When it arrived on the phone, in seconds; 0 when unknown (then [dateSeconds] stands in). */
    val addedSeconds: Long = 0L,
    /** When it was taken, in seconds; 0 when unknown (then [dateSeconds] stands in). */
    val takenSeconds: Long = 0L,
    /** File size in bytes; 0 when unknown. */
    val sizeBytes: Long = 0L,
    /** Only the day is known (read from a name such as WhatsApp's), so no time is shown. */
    val dayOnly: Boolean = false
)

/**
 * How every album card counts what it holds, e.g. "750 photos · 126 videos", so the same album
 * reads the same wherever it shows (pinned, on this device, Private Space).
 */
fun mediaCountText(photos: Int, videos: Int): String {
    fun photoText(n: Int) = if (n == 1) "1 photo" else "$n photos"
    fun videoText(n: Int) = if (n == 1) "1 video" else "$n videos"
    return when {
        videos == 0 -> photoText(photos)
        photos == 0 -> videoText(videos)
        else -> "${photoText(photos)} · ${videoText(videos)}"
    }
}

fun mediaCountText(items: List<GalleryPhoto>): String {
    val videos = items.count { it.isVideo }
    return mediaCountText(items.size - videos, videos)
}

/** An album as the Albums tab shows it: a device folder, a Lumora-only folder or a Lumora album. */
data class AlbumSummary(
    val key: String,
    val name: String,
    val photos: List<GalleryPhoto>,
    val kind: Kind,
    val folderPath: String = "",
    /** For a phone album: its folder with the case kept, e.g. `DCIM/Camera`. */
    val relativePath: String = "",
    val volume: String = "",
    /** The item the owner chose as cover; null, or no longer in the album, means the usual cover. */
    val coverKey: String? = null
) {
    enum class Kind { Device, LumoraOnly, Lumora }
    val lastUpdated: Long get() = photos.maxOfOrNull { it.dateSeconds } ?: 0L
    /** The chosen cover while it is still in the album, otherwise the first item. */
    val cover: GalleryPhoto? get() = coverKey?.let { key -> photos.firstOrNull { it.key == key } } ?: photos.firstOrNull()
    /** Whether a chosen cover is in use, so the picker can offer going back to the usual one. */
    val hasChosenCover: Boolean get() = coverKey != null && photos.any { it.key == coverKey }
}

/** Lumora's own albums and hidden (Lumora-only) folders, saved encrypted on the device. */
data class Library(
    val albums: List<LumoraAlbum> = emptyList(),
    val lumoraOnly: List<LumoraOnlyFolder> = emptyList(),
    val pickedMedia: List<PickedMedia> = emptyList()
) {
    data class PickedMedia(val uri: String, val name: String, val mimeType: String, val dateSeconds: Long) {
        val key get() = "picked:$uri"
    }
    data class LumoraAlbum(
        val id: String,
        val name: String,
        val createdAt: Long,
        val items: List<String>,
        /**
         * The album's own folder, e.g. `Pictures/Lumora/Trips`, given the first time photos are
         * copied or moved into it. It keeps its name when the album is renamed. Null for albums
         * that only ever held photos where they already were.
         */
        val folder: String? = null
    ) {
        val key get() = "lumora:$id"
    }
    data class LumoraOnlyFolder(val treeUri: String, val name: String, val folderPath: String) {
        val key get() = "folder:$treeUri"
    }

    fun createAlbum(name: String, items: List<String> = emptyList()): Pair<Library, LumoraAlbum> {
        val album = LumoraAlbum(UUID.randomUUID().toString(), name.trim().take(80), System.currentTimeMillis(), items.distinct())
        return copy(albums = albums + album) to album
    }
    fun renameAlbum(id: String, name: String) = copy(albums = albums.map { if (it.id == id) it.copy(name = name.trim().take(80)) else it })
    fun deleteAlbum(id: String) = copy(albums = albums.filterNot { it.id == id })
    /** A moved item leaves every Lumora album that listed it, except the one it moved into. */
    fun removeEverywhere(keys: Collection<String>, exceptId: String? = null): Library {
        val gone = keys.toSet()
        if (gone.isEmpty()) return this
        return copy(albums = albums.map { if (it.id == exceptId) it else it.copy(items = it.items - gone) })
    }
    fun withFolder(id: String, folder: String) = copy(albums = albums.map { if (it.id == id) it.copy(folder = folder) else it })
    fun addTo(id: String, keys: Collection<String>) =
        copy(albums = albums.map { if (it.id == id) it.copy(items = (it.items + keys).distinct()) else it })
    fun removeFrom(id: String, keys: Collection<String>) =
        copy(albums = albums.map { if (it.id == id) it.copy(items = it.items - keys.toSet()) else it })
}

/**
 * Persists [Library] in Lumora's encrypted format, so the list of hidden albums and
 * Lumora-only folders isn't readable from app storage.
 */
class LibraryStore(context: Context, private val wrapper: KeyWrapper = KeystoreKeyWrapper.shared) {
    private val file = File(context.filesDir, "library.lmr")

    @Synchronized
    fun load(): Library {
        if (!file.isFile) return Library()
        return try {
            val json = JSONObject(String(SecureMediaFormat.decryptBytes(file, wrapper), Charsets.UTF_8))
            Library(
                albums = json.optJSONArray("albums").objects().map { a ->
                    Library.LumoraAlbum(a.getString("id"), a.getString("name"), a.optLong("createdAt"),
                        a.optJSONArray("items").strings(), a.optString("folder").ifBlank { null })
                },
                // The old "hide in Lumora only" list is retired: those albums show in Lumora again.
                lumoraOnly = json.optJSONArray("lumoraOnly").objects().map { f ->
                    Library.LumoraOnlyFolder(f.getString("treeUri"), f.getString("name"), f.optString("folderPath"))
                },
                pickedMedia = json.optJSONArray("pickedMedia").objects().map { p ->
                    Library.PickedMedia(p.getString("uri"), p.getString("name"), p.getString("mimeType"), p.optLong("dateSeconds"))
                }
            )
        } catch (_: Exception) {
            // Keep the unreadable file aside rather than overwrite it with an empty library.
            file.renameTo(File(file.parentFile, "library.lmr.unreadable-${System.currentTimeMillis()}"))
            Library()
        }
    }

    @Synchronized
    fun save(library: Library) {
        val json = JSONObject()
            .put("albums", JSONArray().apply {
                library.albums.forEach { a ->
                    put(JSONObject().put("id", a.id).put("name", a.name).put("createdAt", a.createdAt)
                        .put("items", JSONArray(a.items)).apply { a.folder?.let { put("folder", it) } })
                }
            })
            .put("lumoraOnly", JSONArray().apply {
                library.lumoraOnly.forEach { put(JSONObject().put("treeUri", it.treeUri).put("name", it.name).put("folderPath", it.folderPath)) }
            })
            .put("pickedMedia", JSONArray().apply {
                library.pickedMedia.forEach { p ->
                    put(JSONObject().put("uri", p.uri).put("name", p.name).put("mimeType", p.mimeType).put("dateSeconds", p.dateSeconds))
                }
            })
        val temp = File(file.parentFile, "library.lmr.tmp")
        temp.writeBytes(SecureMediaFormat.encryptBytes(json.toString().toByteArray(Charsets.UTF_8), wrapper))
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "Couldn't save your albums" }
        }
    }
}

/** Reads images and videos from MediaStore plus Lumora-only and Photo Picker media. */
fun loadPhotos(
    context: Context,
    lumoraOnly: List<Library.LumoraOnlyFolder>,
    pickedMedia: List<Library.PickedMedia> = emptyList()
): List<GalleryPhoto> {
    val collection = MediaStore.Files.getContentUri("external")
    val usePath = Build.VERSION.SDK_INT >= 29
    @Suppress("DEPRECATION")
    val pathColumn = if (usePath) MediaStore.MediaColumns.RELATIVE_PATH else MediaStore.MediaColumns.DATA
    val projection = arrayOf(
        MediaStore.Files.FileColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME,
        MediaStore.MediaColumns.DATE_ADDED,
        MediaStore.Images.ImageColumns.DATE_TAKEN,
        MediaStore.Images.ImageColumns.BUCKET_ID,
        MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME,
        MediaStore.Files.FileColumns.MEDIA_TYPE,
        MediaStore.MediaColumns.MIME_TYPE,
        MediaStore.MediaColumns.SIZE,
        pathColumn
    ) + volumeColumn() + dataColumn(usePath)
    val selection = "${MediaStore.Files.FileColumns.MEDIA_TYPE}=?"
    val selectionArgs = arrayOf(MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE.toString())
    val hiddenPaths = lumoraOnly.map { normalizeFolder(it.folderPath) }.toSet()
    val result = mutableListOf<GalleryPhoto>()
    context.contentResolver.query(collection, projection, selection, selectionArgs,
        "${MediaStore.MediaColumns.DATE_ADDED} DESC")?.use { cursor ->
        val id = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns._ID)
        val name = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
        val added = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_ADDED)
        val taken = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.DATE_TAKEN)
        val bucketId = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_ID)
        val bucketName = cursor.getColumnIndexOrThrow(MediaStore.Images.ImageColumns.BUCKET_DISPLAY_NAME)
        val mediaType = cursor.getColumnIndexOrThrow(MediaStore.Files.FileColumns.MEDIA_TYPE)
        val mime = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.MIME_TYPE)
        val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
        val path = cursor.getColumnIndexOrThrow(pathColumn)
        val volume = volumeIndex(cursor)
        val data = dataIndex(cursor)
        while (cursor.moveToNext()) {
            val rawPath = cursor.getString(path).orEmpty()
            val relative = (if (usePath) rawPath else relativeFromAbsolute(File(rawPath).parent.orEmpty())).trim('/')
            val folder = normalizeFolder(relative)
            if (folder in hiddenPaths) continue
            val mediaId = cursor.getLong(id)
            val takenMs = cursor.getLong(taken)
            val addedSeconds = cursor.getLong(added)
            val fileName = cursor.getString(name) ?: "Photo"
            val dated = DateGuess.resolve(takenMs / 1000, fileName, addedSeconds)
            result += GalleryPhoto(
                key = "ms:$mediaId",
                uri = ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, mediaId),
                name = fileName,
                dateSeconds = dated.seconds,
                albumKey = "device:" + (cursor.getString(bucketId) ?: "unknown"),
                albumName = withStorageLabel(cursor.getString(bucketName)?.ifBlank { null } ?: "Other",
                    if (data >= 0) cursor.getString(data) else rawPath),
                folderPath = folder,
                isVideo = false,
                mimeType = cursor.getString(mime) ?: "image/*",
                relativePath = relative,
                volume = if (volume >= 0) cursor.getString(volume).orEmpty() else "",
                addedSeconds = addedSeconds,
                takenSeconds = dated.seconds,
                sizeBytes = cursor.getLong(size),
                dayOnly = dated.dayOnly
            )
        }
    }

    // Read videos from the dedicated collection so READ_MEDIA_VIDEO is honored independently.
    val videoProjection = arrayOf(
        MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED,
        MediaStore.Video.Media.BUCKET_ID, MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.MIME_TYPE, pathColumn, MediaStore.Video.VideoColumns.DURATION,
        MediaStore.Video.VideoColumns.DATE_TAKEN, MediaStore.MediaColumns.SIZE
    ) + volumeColumn() + dataColumn(usePath)
    try {
        context.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, videoProjection, null, null,
            "${MediaStore.Video.Media.DATE_ADDED} DESC")?.use { cursor ->
            val id = cursor.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val name = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val added = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            val bucketId = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID)
            val bucketName = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val mime = cursor.getColumnIndexOrThrow(MediaStore.Video.Media.MIME_TYPE)
            val length = cursor.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DURATION)
            val taken = cursor.getColumnIndexOrThrow(MediaStore.Video.VideoColumns.DATE_TAKEN)
            val size = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val path = cursor.getColumnIndexOrThrow(pathColumn)
            val volume = volumeIndex(cursor)
            val data = dataIndex(cursor)
            while (cursor.moveToNext()) {
                val rawPath = cursor.getString(path).orEmpty()
                val relative = (if (usePath) rawPath else relativeFromAbsolute(File(rawPath).parent.orEmpty())).trim('/')
                val folder = normalizeFolder(relative)
                if (folder in hiddenPaths) continue
                val mediaId = cursor.getLong(id)
                val fileName = cursor.getString(name) ?: "Video"
                val dated = DateGuess.resolve(cursor.getLong(taken) / 1000, fileName, cursor.getLong(added))
                result += GalleryPhoto(
                    key = "ms:video:$mediaId",
                    uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, mediaId),
                    name = fileName,
                    dateSeconds = dated.seconds,
                    albumKey = "device:" + (cursor.getString(bucketId) ?: "unknown"),
                    albumName = withStorageLabel(cursor.getString(bucketName)?.ifBlank { null } ?: "Other",
                        if (data >= 0) cursor.getString(data) else rawPath),
                    folderPath = folder,
                    isVideo = true,
                    mimeType = cursor.getString(mime) ?: "video/*",
                    durationMs = cursor.getLong(length),
                    relativePath = relative,
                    volume = if (volume >= 0) cursor.getString(volume).orEmpty() else "",
                    addedSeconds = cursor.getLong(added),
                    takenSeconds = dated.seconds,
                    sizeBytes = cursor.getLong(size),
                    dayOnly = dated.dayOnly
                )
            }
        }
    } catch (_: SecurityException) {
        // Keep image browsing available when Android has not granted video access.
    }
    lumoraOnly.forEach { folder -> result += LumoraOnlyFolders.list(context, folder) }
    pickedMedia.forEach { picked ->
        val uri = Uri.parse(picked.uri)
        // A photo picked in an older version can stop opening (Android ends the access, or the
        // original is gone). Listing it would only leave a blank album, so it is left out. The
        // entry is kept, so it comes back if the file can be opened again.
        if (result.none { it.uri == uri } && canRead(context, uri)) {
            result += GalleryPhoto(picked.key, uri, picked.name, picked.dateSeconds,
                "picked", "Picked", "Picked", picked.mimeType.startsWith("video/"), picked.mimeType)
        }
    }
    return result.distinctBy { it.key }.sortedByDescending { it.dateSeconds }
}

private fun canRead(context: Context, uri: Uri): Boolean =
    runCatching { context.contentResolver.openInputStream(uri)?.use { it.read() >= 0 } == true }.getOrDefault(false)

private fun normalizeFolder(path: String) = path.trim('/').lowercase()

/** The full file path, read alongside RELATIVE_PATH so two folders with the same path on different storage can be told apart. */
@Suppress("DEPRECATION")
private fun dataColumn(usePath: Boolean): Array<String> = if (usePath) arrayOf(MediaStore.MediaColumns.DATA) else emptyArray()

@Suppress("DEPRECATION")
private fun dataIndex(cursor: android.database.Cursor): Int = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)

/**
 * Names an album the way the phone stores it. A folder kept for a second copy of an app (MIUI's
 * Dual apps, Samsung's Dual Messenger: another user space such as /storage/emulated/999) or on
 * an SD card has the same folder path as the main one, so without a label two "WhatsApp Images"
 * albums look the same.
 */
fun withStorageLabel(name: String, absolutePath: String?): String = when (storageLabel(absolutePath)) {
    null -> name
    else -> "$name (${storageLabel(absolutePath)})"
}

internal fun storageLabel(absolutePath: String?): String? {
    val path = absolutePath ?: return null
    if (!path.startsWith("/storage/")) return null
    val user = Regex("^/storage/emulated/(\\d+)/").find(path)?.groupValues?.get(1)
    return when {
        user != null -> if (user == "0") null else "Dual apps"
        path.startsWith("/storage/self/") -> null
        else -> "SD card"
    }
}

/** The volume column exists from Android 10; older phones have one shared volume. */
private fun volumeColumn(): Array<String> =
    if (Build.VERSION.SDK_INT >= 29) arrayOf(MediaStore.MediaColumns.VOLUME_NAME) else emptyArray()

private fun volumeIndex(cursor: android.database.Cursor): Int =
    if (Build.VERSION.SDK_INT >= 29) cursor.getColumnIndex(MediaStore.MediaColumns.VOLUME_NAME) else -1

private fun relativeFromAbsolute(absolute: String): String {
    val root = Environment.getExternalStorageDirectory().absolutePath
    return if (absolute.startsWith(root)) absolute.removePrefix(root).trim('/') else absolute.trim('/')
}

/**
 * Lumora-only folders: a `.nomedia` file tells other gallery apps to skip the folder, while
 * Lumora keeps reading it through the folder access the owner granted. Nothing is moved.
 */
object LumoraOnlyFolders {
    private const val EXTERNAL_STORAGE_AUTHORITY = "com.android.externalstorage.documents"

    /** Points the system folder picker at the album's folder. */
    fun initialUri(folderPath: String): Uri =
        DocumentsContract.buildDocumentUri(EXTERNAL_STORAGE_AUTHORITY, "primary:" + folderPath.trim('/'))

    /** The folder path inside its storage volume, e.g. `Pictures/Trips`, or null for an unknown provider. */
    fun folderPathOf(treeUri: Uri): String? {
        if (treeUri.authority != EXTERNAL_STORAGE_AUTHORITY) return null
        return DocumentsContract.getTreeDocumentId(treeUri).substringAfter(':', "").trim('/')
    }

    /** True when Lumora has All files access, so it can hide a folder without the folder picker. */
    fun hasAllFilesAccess(): Boolean = Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    /** Hides the album's folder directly, using All files access. */
    fun enableDirect(context: Context, album: AlbumSummary): Outcome {
        val directory = resolveFolder(album.folderPath)
            ?: return Outcome.Failed("Lumora couldn't find the \"${album.folderPath.trim('/')}\" folder.")
        val marker = File(directory, ".nomedia")
        if (!marker.exists() && !runCatching { marker.createNewFile() }.getOrDefault(false)) {
            return Outcome.Failed("Android didn't let Lumora mark that folder.")
        }
        val stillListed = delistFolder(context, directory)
        val relative = directory.absolutePath.removePrefix(Environment.getExternalStorageDirectory().absolutePath).trim('/')
        return Outcome.Done(Library.LumoraOnlyFolder(Uri.fromFile(directory).toString(), album.name, relative), stillListed)
    }

    /** The folder on disk for a path like `pictures/gallery/owner/hm`, with its real case, or null. */
    fun findFolder(folderPath: String): File? = runCatching { resolveFolder(folderPath) }.getOrNull()

    /**
     * After every photo and video of a hidden album moved into Private Space, the folder is
     * no longer an album: drop its `.nomedia` marker and remove the folder when nothing else is
     * in it. Returns true when the folder has no photos or videos left, so Lumora stops
     * listing it. A folder that still holds media is left exactly as it was.
     */
    fun retireIfEmpty(context: Context, folder: Library.LumoraOnlyFolder): Boolean {
        if (list(context, folder).isNotEmpty()) return false
        val treeUri = Uri.parse(folder.treeUri)
        if (treeUri.scheme == "file") {
            val directory = File(treeUri.path ?: return true)
            val rest = directory.listFiles().orEmpty().filterNot { it.name == ".nomedia" }
            // Recently deleted keeps a hidden album's deleted files here as dot files: keep the folder then.
            if (rest.isEmpty()) { File(directory, ".nomedia").delete(); directory.delete() }
            return true
        }
        runCatching {
            val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return true
            val rest = tree.listFiles().filterNot { it.name == ".nomedia" }
            if (rest.isEmpty()) { tree.findFile(".nomedia")?.delete(); tree.delete() }
            context.contentResolver.releasePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        }
        return true
    }

    /** Finds the folder on disk; album paths are stored lower-case, so match each part case-insensitively. */
    private fun resolveFolder(folderPath: String): File? {
        val parts = folderPath.trim('/').split('/').filter { it.isNotBlank() }
        if (parts.isEmpty()) return null
        var current = Environment.getExternalStorageDirectory()
        for (part in parts) {
            current = current.listFiles()?.firstOrNull { it.isDirectory && it.name.equals(part, ignoreCase = true) } ?: return null
        }
        return current
    }

    sealed interface Outcome {
        data class Done(val folder: Library.LumoraOnlyFolder, val stillListed: Int = 0) : Outcome
        data class Failed(val message: String) : Outcome
    }

    fun enable(context: Context, treeUri: Uri, album: AlbumSummary): Outcome {
        val picked = folderPathOf(treeUri) ?: return Outcome.Failed("Pick the album's folder on this phone's storage.")
        if (!picked.equals(album.folderPath.trim('/'), ignoreCase = true)) {
            return Outcome.Failed("That's a different folder. Pick \"${album.folderPath.trim('/')}\".")
        }
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return Outcome.Failed("That folder isn't available.")
        val flags = Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
        try {
            context.contentResolver.takePersistableUriPermission(treeUri, flags)
        } catch (_: SecurityException) {
            return Outcome.Failed("Lumora needs permission to that folder to keep showing it.")
        }
        if (tree.findFile(".nomedia") == null) {
            val marker = tree.createFile("application/octet-stream", ".nomedia")
            if (marker == null || marker.name != ".nomedia") {
                marker?.delete()
                context.contentResolver.releasePersistableUriPermission(treeUri, flags)
                return Outcome.Failed("Android didn't let Lumora mark that folder.")
            }
        }
        rescan(context, treeUri)
        return Outcome.Done(Library.LumoraOnlyFolder(treeUri.toString(), album.name, picked))
    }

    /** Removes the `.nomedia` marker so every gallery shows the folder again. */
    fun disable(context: Context, folder: Library.LumoraOnlyFolder): Boolean {
        val treeUri = Uri.parse(folder.treeUri)
        if (treeUri.scheme == "file") {
            val directory = File(treeUri.path ?: return false)
            val marker = File(directory, ".nomedia")
            if (marker.exists() && !marker.delete()) return false
            relistFolder(context, directory)
            return true
        }
        val tree = DocumentFile.fromTreeUri(context, treeUri) ?: return false
        val marker = tree.findFile(".nomedia")
        if (marker != null && !marker.delete()) return false
        rescan(context, treeUri)
        if (hasAllFilesAccess()) resolveFolder(folder.folderPath)?.let { relistFolder(context, it) }
        try {
            context.contentResolver.releasePersistableUriPermission(treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
        } catch (_: SecurityException) {
        }
        return true
    }

    fun list(context: Context, folder: Library.LumoraOnlyFolder): List<GalleryPhoto> {
        val treeUri = Uri.parse(folder.treeUri)
        if (treeUri.scheme == "file") {
            val files = File(treeUri.path ?: return emptyList()).listFiles() ?: return emptyList()
            // Dot files are skipped: that is where Recently deleted keeps a hidden album's deleted files.
            return files.filter { it.isFile && !it.name.startsWith(".") }.mapNotNull { file ->
                val ext = file.extension.lowercase()
                val mime = android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: return@mapNotNull null
                if (!mime.startsWith("image/") && !mime.startsWith("video/")) return@mapNotNull null
                val modified = file.lastModified() / 1000
                val dated = DateGuess.resolve(0L, file.name, modified)
                GalleryPhoto("file:${file.absolutePath}", Uri.fromFile(file), file.name, dated.seconds,
                    folder.key, folder.name, normalizeFolder(folder.folderPath), mime.startsWith("video/"), mime,
                    relativePath = folder.folderPath.trim('/'),
                    addedSeconds = modified, takenSeconds = dated.seconds, sizeBytes = file.length(), dayOnly = dated.dayOnly)
            }
        }
        val children = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))
        val projection = arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE, DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_SIZE)
        val result = mutableListOf<GalleryPhoto>()
        try {
            context.contentResolver.query(children, projection, null, null, null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    val mime = cursor.getString(2).orEmpty()
                    if (!mime.startsWith("image/") && !mime.startsWith("video/")) continue
                    if (cursor.getString(1)?.startsWith(".") == true) continue
                    val documentId = cursor.getString(0)
                    val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId)
                    val docName = cursor.getString(1) ?: "Photo"
                    val modified = cursor.getLong(3) / 1000
                    val dated = DateGuess.resolve(0L, docName, modified)
                    result += GalleryPhoto("doc:$uri", uri, docName, dated.seconds,
                        folder.key, folder.name, normalizeFolder(folder.folderPath), mime.startsWith("video/"), mime,
                        relativePath = folder.folderPath.trim('/'),
                        addedSeconds = modified, takenSeconds = dated.seconds, sizeBytes = cursor.getLong(4), dayOnly = dated.dayOnly)
                }
            }
        } catch (_: Exception) {
            // Access was revoked or the folder was removed; the folder shows as empty until fixed in Settings.
        }
        return result
    }

    private fun rescan(context: Context, treeUri: Uri) {
        val documentId = DocumentsContract.getTreeDocumentId(treeUri)
        val volume = documentId.substringBefore(':')
        val relative = documentId.substringAfter(':', "")
        val base = if (volume == "primary") Environment.getExternalStorageDirectory().absolutePath else "/storage/$volume"
        val directory = File(base, relative)
        if (hasAllFilesAccess()) delistFolder(context, directory) else scanDirectory(context, directory)
    }

    private val mediaExtensions = setOf("jpg", "jpeg", "png", "webp", "gif", "heic", "heif", "bmp", "dng",
        "mp4", "mkv", "webm", "3gp", "mov", "avi", "m4v")

    /**
     * After a `.nomedia` marker is removed, Android's scanner skips files whose size and date didn't
     * change, so they stay unlisted and galleries show the album as empty. Lumora scans the folder,
     * then gives each still-unlisted file a quick rename and rename back, which makes Android list it
     * again. File contents and dates are never touched.
     */
    fun relistFolder(context: Context, directory: File): Int = reindex(context, directory, hidden = false)

    /**
     * After `.nomedia` is added, Android's scanner skips files it already knows (same size and
     * date), so they stay listed and other galleries keep showing them. Renaming each one and back
     * makes Android re-read it as hidden. Returns how many are still listed afterwards.
     */
    fun delistFolder(context: Context, directory: File): Int {
        reindex(context, directory, hidden = true)
        return listedMedia(context, directory).size
    }

    /** Re-hides every hidden folder Lumora knows whose photos Android still lists. */
    fun repairHidden(context: Context, folders: List<Library.LumoraOnlyFolder>): Int {
        if (!hasAllFilesAccess()) return 0
        return folders.sumOf { folder ->
            val directory = resolveFolder(folder.folderPath) ?: return@sumOf 0
            if (File(directory, ".nomedia").exists()) reindex(context, directory, hidden = true) else 0
        }
    }

    private fun reindex(context: Context, directory: File, hidden: Boolean): Int {
        scanAndWait(context, listOf(directory.absolutePath) + (directory.listFiles()?.map { it.absolutePath } ?: emptyList()))
        val stuck = if (hidden) listedMedia(context, directory) else unlistedMedia(context, directory)
        if (stuck.isEmpty()) return 0
        val paths = stuck.map { file ->
            val temp = File(file.parentFile, "${file.nameWithoutExtension}.lumora-relist.${file.extension}")
            if (!temp.exists() && file.renameTo(temp)) {
                var back = temp.renameTo(file)
                repeat(3) { if (!back) { Thread.sleep(200); back = temp.renameTo(file) } }
                if (back) file.absolutePath else temp.absolutePath
            } else file.absolutePath
        }
        scanAndWait(context, paths)
        return stuck.size
    }

    /**
     * Finds folders whose photos are on the phone but not listed by Android (for example after an
     * earlier unhide) and lists them again. Needs All files access. Hidden folders are left alone.
     */
    fun repairUnlisted(context: Context): Int {
        if (!hasAllFilesAccess()) return 0
        val root = Environment.getExternalStorageDirectory()
        var repaired = 0
        fun visit(directory: File, depth: Int) {
            if (depth > 8 || File(directory, ".nomedia").exists()) return
            val children = directory.listFiles() ?: return
            if (children.any { it.isFile && it.extension.lowercase() in mediaExtensions }) repaired += relistFolder(context, directory)
            children.filter { it.isDirectory && !it.name.startsWith(".") && !(depth == 0 && it.name == "Android") }
                .forEach { visit(it, depth + 1) }
        }
        visit(root, 0)
        return repaired
    }

    private fun unlistedMedia(context: Context, directory: File): List<File> {
        val files = mediaFiles(directory)
        if (files.isEmpty()) return emptyList()
        val listed = listedPaths(context, directory) ?: return emptyList()
        return files.filter { it.absolutePath.lowercase() !in listed }
    }

    private fun listedMedia(context: Context, directory: File): List<File> {
        val files = mediaFiles(directory)
        if (files.isEmpty()) return emptyList()
        val listed = listedPaths(context, directory) ?: return emptyList()
        return files.filter { it.absolutePath.lowercase() in listed }
    }

    private fun mediaFiles(directory: File): List<File> =
        directory.listFiles()?.filter { it.isFile && !it.name.startsWith(".") && it.extension.lowercase() in mediaExtensions } ?: emptyList()

    /** Lower-case paths of photos and videos directly in [directory] that Android lists, or null if the query failed. */
    private fun listedPaths(context: Context, directory: File): Set<String>? {
        val listed = mutableSetOf<String>()
        val selection = "${MediaStore.MediaColumns.DATA} LIKE ? AND ${MediaStore.Files.FileColumns.MEDIA_TYPE} IN (" +
            "${MediaStore.Files.FileColumns.MEDIA_TYPE_IMAGE},${MediaStore.Files.FileColumns.MEDIA_TYPE_VIDEO})"
        runCatching {
            context.contentResolver.query(MediaStore.Files.getContentUri("external"), arrayOf(MediaStore.MediaColumns.DATA),
                selection, arrayOf(directory.absolutePath + "/%"), null)?.use { cursor ->
                while (cursor.moveToNext()) cursor.getString(0)?.let { listed += it.lowercase() }
            }
        }.onFailure { return null }
        val prefix = directory.absolutePath.lowercase() + "/"
        return listed.filter { !it.removePrefix(prefix).contains('/') }.toSet()
    }

    /**
     * Lumora 1.12 and earlier moved albums out of Private Space with photos in Pictures/Lumora/<name>
     * and videos in Movies/Lumora/<name>, so one album showed up twice. This moves those videos next
     * to the photos in Pictures/Lumora/<name>. Nothing is deleted: a file whose name is taken gets a
     * new name, and anything that can't be moved stays where it is. Returns how many were moved.
     */
    fun mergeSplitRestores(context: Context): Int {
        if (Build.VERSION.SDK_INT < 30) return 0
        data class Stray(val id: Long, val relative: String, val name: String)
        val strays = mutableListOf<Stray>()
        runCatching {
            context.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.RELATIVE_PATH, MediaStore.MediaColumns.DISPLAY_NAME),
                "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ?", arrayOf("${Environment.DIRECTORY_MOVIES}/Lumora/%"), null)?.use { c ->
                while (c.moveToNext()) strays += Stray(c.getLong(0), c.getString(1).orEmpty(), c.getString(2).orEmpty())
            }
        }
        val root = Environment.getExternalStorageDirectory()
        var moved = 0
        for (stray in strays) {
            val rest = stray.relative.removePrefix("${Environment.DIRECTORY_MOVIES}/Lumora/").trim('/')
            if (rest.isEmpty() || stray.name.isBlank()) continue
            val targetRelative = "${Environment.DIRECTORY_PICTURES}/Lumora/$rest/"
            val targetDir = File(root, targetRelative)
            var targetName = stray.name
            var n = 2
            while (File(targetDir, targetName).exists()) {
                targetName = "${stray.name.substringBeforeLast('.')} ($n).${stray.name.substringAfterLast('.', "mp4")}"
                n++
            }
            val uri = ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, stray.id)
            // Moving through the media library keeps the same item, so Lumora albums keep it too.
            val viaMediaStore = runCatching {
                context.contentResolver.update(uri, android.content.ContentValues().apply {
                    put(MediaStore.MediaColumns.RELATIVE_PATH, targetRelative)
                    put(MediaStore.MediaColumns.DISPLAY_NAME, targetName)
                }, null, null) > 0
            }.getOrDefault(false)
            if (viaMediaStore) { moved++; continue }
            if (!hasAllFilesAccess()) continue
            val source = File(File(root, stray.relative), stray.name)
            val target = File(targetDir, targetName)
            if (source.isFile && (targetDir.isDirectory || targetDir.mkdirs()) && !target.exists() && source.renameTo(target)) {
                scanAndWait(context, listOf(source.absolutePath, target.absolutePath))
                moved++
            }
        }
        return moved
    }

    internal fun scanAndWait(context: Context, paths: List<String>) {
        if (paths.isEmpty()) return
        val latch = java.util.concurrent.CountDownLatch(paths.size)
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null) { _, _ -> latch.countDown() }
        latch.await(30, java.util.concurrent.TimeUnit.SECONDS)
    }

    private fun scanDirectory(context: Context, directory: File) {
        val paths = listOf(directory.absolutePath) + (directory.listFiles()?.map { it.absolutePath } ?: emptyList())
        MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
    }
}

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }
private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
