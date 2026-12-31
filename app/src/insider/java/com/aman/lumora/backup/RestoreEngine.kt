// Brings back what a location has and this phone lacks. Only ever started by the Restore button.
package com.aman.lumora.backup

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.webkit.MimeTypeMap
import com.aman.lumora.Library
import com.aman.lumora.LibraryStore
import com.aman.lumora.LumoraOnlyFolders
import com.aman.lumora.agent.LibraryChanges
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class RemoteFile(val sha: String, val size: Long, val gone: Boolean, val meta: JSONObject)

private class Restored(val key: String, val albums: List<String>, val folder: String)

private class CantHide : IOException()

object RestoreEngine {
    private const val ELSEWHERE = "Pictures/Restored"

    fun run(context: Context, locations: List<BackupLocation>, includeDeleted: Boolean, keepGoing: () -> Unit,
            progress: (String, Int, Int) -> Unit): String {
        if (Build.VERSION.SDK_INT < 29) return "Restoring needs Android 10 or newer."
        var phone = PhoneLibrary.load(context)
        val hashes = BackupStore.hashes(context)
        val restored = mutableListOf<Restored>()
        val handled = HashSet<String>()
        val notes = mutableListOf<String>()
        var relocated = 0
        var failed = 0
        var notHidden = 0
        var reached = 0

        try {
            locations.forEach { location ->
                keepGoing()
                try {
                    progress("Looking for ${location.name}", 0, 0)
                    val client = location.client()
                    val info = client.connect()
                    BackupStore.update(context, location.id) { it.copy(urls = client.knownUrls) }
                    if (!info.optBoolean("online") || !info.optBoolean("restore", true)) {
                        notes += "${location.name} can't restore right now"
                        return@forEach
                    }
                    val record = BackupStore.record(context, location.id)
                    // What was deleted here since the last backup counts as deleted too.
                    if (info.optBoolean("receive", true)) BackupEngine.reportDeleted(context, client, location, phone, record)
                    waitForApproval(client, location, keepGoing, progress)
                    val remote = list(client, keepGoing).filter { (includeDeleted || !it.gone) && it.sha !in handled }
                    reached++

                    // Only files of a size the location has need reading to know whether they're here.
                    val sizes = remote.mapTo(HashSet()) { it.size }
                    val here = HashSet<String>()
                    val candidates = phone.items.filter { it.sizeBytes in sizes }
                    candidates.forEachIndexed { index, photo ->
                        keepGoing()
                        if (phone.cached(photo, hashes) == null) progress("Comparing with this phone", index, candidates.size)
                        runCatching { phone.hashOf(context, photo, hashes, keepGoing) }.getOrNull()?.let { here += it.sha }
                        keepGoing()
                    }
                    val missing = remote.filter { it.sha !in here }
                    handled += here

                    missing.forEachIndexed { index, file ->
                        keepGoing()
                        progress("Restoring from ${location.name}", index, missing.size)
                        try {
                            val result = fetch(context, client, file, keepGoing)
                            if (result.second) relocated++
                            restored += result.first
                            handled += file.sha
                            record[file.sha] = Stored(result.first.key, result.third, file.size, "")
                        } catch (e: CantHide) {
                            notHidden++
                        } catch (e: BackupRefused) {
                            if (e.code == "approval" || e.code == "disabled") throw e
                            failed++
                        } catch (e: BackupUnreachable) {
                            throw e
                        } catch (e: IOException) {
                            failed++
                        } catch (e: SecurityException) {
                            failed++
                        }
                    }
                    BackupStore.saveRecord(context, location.id, record)
                    // The next location compares against what has just arrived too.
                    if (restored.isNotEmpty()) phone = PhoneLibrary.load(context)
                } catch (e: IOException) {
                    notes += "${location.name}: ${e.message}"
                }
            }
        } finally {
            BackupStore.saveHashes(context, hashes)
            addToAlbums(context, restored)
        }

        return buildString {
            append(when {
                reached == 0 -> "Nothing was restored"
                restored.isEmpty() && failed == 0 -> "Nothing is missing"
                else -> "Restored ${restored.size}"
            })
            if (failed > 0) append(", $failed failed")
            if (notHidden > 0) append(", $notHidden hidden-album files left out (allow All files access and try again)")
            if (relocated > 0) append(", $relocated saved under $ELSEWHERE")
            notes.forEach { append(". $it") }
        }
    }

    private fun waitForApproval(client: BackupClient, location: BackupLocation, keepGoing: () -> Unit,
                                progress: (String, Int, Int) -> Unit) {
        val until = System.currentTimeMillis() + 10 * 60_000
        while (client.call("restoreAsk").json.optString("status") != "approved") {
            keepGoing()
            progress("Approve the restore on ${location.name}", 0, 0)
            if (System.currentTimeMillis() > until) throw BackupRefused("approval", "The restore wasn't approved on the PC.")
            Thread.sleep(3_000)
        }
    }

    private fun list(client: BackupClient, keepGoing: () -> Unit): List<RemoteFile> {
        val out = mutableListOf<RemoteFile>()
        var after = 0
        while (after >= 0) {
            keepGoing()
            val json = client.call("list", JSONObject().put("after", after)).json
            val items = json.getJSONArray("items")
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                out += RemoteFile(o.getString("sha"), o.getLong("size"), o.optBoolean("gone"), o.getJSONObject("meta"))
            }
            after = json.getInt("next")
        }
        return out
    }

    /** Downloads into [out] and checks the bytes are the ones that were backed up. */
    private fun download(client: BackupClient, file: RemoteFile, out: OutputStream, keepGoing: () -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        var offset = 0L
        while (offset < file.size) {
            keepGoing()
            val part = client.call("get", JSONObject().put("sha", file.sha).put("offset", offset).put("length", Wire.CHUNK)).payload
            if (part.isEmpty()) break
            digest.update(part)
            out.write(part)
            offset += part.size
        }
        if (offset != file.size || Wire.hex(digest.digest()) != file.sha) throw IOException("The file arrived damaged")
    }

    /**
     * The name and type a restored file gets. Only photos and videos are ever written, whatever
     * the PC says: an extension that isn't one is replaced.
     */
    internal fun safeName(name: String, mime: String, mimeOfExtension: (String) -> String?, extensionOfMime: (String) -> String?): Pair<String, String> {
        val type = mime.takeIf { it.startsWith("image/") || it.startsWith("video/") } ?: "image/jpeg"
        var clean = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_")
            .trimStart('.').takeLast(120).ifBlank { "restored" }
        val real = mimeOfExtension(clean.substringAfterLast('.', "").lowercase())
        if (real == null || real.substringBefore('/') != type.substringBefore('/')) {
            clean += "." + (extensionOfMime(type) ?: if (type.startsWith("video/")) "mp4" else "jpg")
        }
        return clean to type
    }

    internal fun safeFolder(path: String): String = path.split('/', '\\')
        .filter { it.isNotBlank() && it != "." && it != ".." }
        .map { it.replace(Regex("[\\u0000-\\u001f:*?\"<>|]"), "_") }
        .take(8).joinToString("/")

    /** Writes one file back. Returns it, whether it had to go somewhere else, and its name. */
    private fun fetch(context: Context, client: BackupClient, file: RemoteFile, keepGoing: () -> Unit): Triple<Restored, Boolean, String> {
        val types = MimeTypeMap.getSingleton()
        val (name, mime) = safeName(file.meta.optString("name"), file.meta.optString("mime"),
            types::getMimeTypeFromExtension, types::getExtensionFromMimeType)
        val video = mime.startsWith("video/")
        var folder = safeFolder(file.meta.optString("path"))
        val albums = file.meta.optJSONArray("albums").stringList()
        val modified = file.meta.optLong("modified")
        val hidden = file.meta.optBoolean("hidden")
        val direct = LumoraOnlyFolders.hasAllFilesAccess() && !folder.startsWith("Android/", ignoreCase = true) && folder != "Android"
        if (hidden && (!direct || folder.isBlank())) throw CantHide()

        var elsewhere = false
        val allowedTop = if (video) setOf("dcim", "movies", "pictures") else setOf("dcim", "pictures")
        if (folder.isBlank() || (!direct && folder.substringBefore('/').lowercase() !in allowedTop)) {
            folder = if (folder.isBlank()) ELSEWHERE else "$ELSEWHERE/$folder"
            elsewhere = true
        }

        val uri = if (direct) writeFile(context, client, file, folder, name, mime, modified, hidden, keepGoing)
        else insert(context, client, file, folder, name, mime, video, modified, keepGoing)
        val id = runCatching { ContentUris.parseId(uri) }.getOrDefault(-1L)
        // A hidden album's files aren't in the media library; Lumora knows them by their path.
        val key = if (uri.scheme == "file") "file:${uri.path}" else if (video) "ms:video:$id" else "ms:$id"
        return Triple(Restored(key, albums, folder), elsewhere, name)
    }

    /** With All files access: any folder, keeping the file's date. */
    private fun writeFile(context: Context, client: BackupClient, file: RemoteFile, folder: String, name: String, mime: String,
                          modified: Long, hidden: Boolean, keepGoing: () -> Unit): Uri {
        val root = Environment.getExternalStorageDirectory()
        val dir = File(root, folder)
        check(dir.canonicalPath.startsWith(root.canonicalPath + File.separator)) { "Bad folder" }
        if (hidden) {
            val marker = File(dir, ".nomedia")
            // Never turns a folder that shows other photos into a hidden one.
            if (!marker.exists() && dir.listFiles().orEmpty().isNotEmpty()) throw CantHide()
            if (!(dir.isDirectory || dir.mkdirs()) || !(marker.exists() || marker.createNewFile())) throw CantHide()
        }
        if (!dir.isDirectory && !dir.mkdirs()) throw IOException("Couldn't make $folder")
        val temp = File(dir, ".lumora-restore-${file.sha.take(16)}")
        try {
            temp.outputStream().use { download(client, file, it, keepGoing) }
            val dot = name.lastIndexOf('.')
            var target = File(dir, name)
            var n = 1
            while (target.exists()) {
                target = File(dir, if (dot > 0) "${name.substring(0, dot)} ($n)${name.substring(dot)}" else "$name ($n)")
                n++
            }
            if (!temp.renameTo(target)) throw IOException("Couldn't save $name")
            if (modified > 0) target.setLastModified(modified)
            if (hidden) {
                rememberHidden(context, dir, folder)
                return Uri.fromFile(target)
            }
            var scanned: Uri? = null
            val latch = CountDownLatch(1)
            MediaScannerConnection.scanFile(context, arrayOf(target.absolutePath), arrayOf(mime)) { _, uri ->
                scanned = uri
                latch.countDown()
            }
            latch.await(15, TimeUnit.SECONDS)
            return scanned ?: Uri.fromFile(target)
        } finally {
            temp.delete()
        }
    }

    private fun insert(context: Context, client: BackupClient, file: RemoteFile, folder: String, name: String, mime: String,
                       video: Boolean, modified: Long, keepGoing: () -> Unit): Uri {
        val resolver = context.contentResolver
        val collection = if (video) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
            if (modified > 0) put(MediaStore.MediaColumns.DATE_TAKEN, file.meta.optLong("taken", modified))
        }
        val uri = resolver.insert(collection, values) ?: throw IOException("Android didn't let Lumora add $name")
        var finished = false
        try {
            (resolver.openOutputStream(uri) ?: throw IOException("Couldn't write $name")).use { download(client, file, it, keepGoing) }
            resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            finished = true
            return uri
        } finally {
            if (!finished) resolver.delete(uri, null, null)
        }
    }

    private fun rememberHidden(context: Context, dir: File, folder: String) {
        val store = LibraryStore(context)
        synchronized(LibraryChanges) {
            val library = store.load()
            if (library.lumoraOnly.any { it.folderPath.trim('/').equals(folder, ignoreCase = true) }) return
            store.save(library.copy(lumoraOnly = library.lumoraOnly + Library.LumoraOnlyFolder(Uri.fromFile(dir).toString(), dir.name, folder)))
        }
    }

    /** Puts restored files back into Lumora albums of the same name, making the missing ones. */
    private fun addToAlbums(context: Context, restored: List<Restored>) {
        if (restored.isEmpty()) return
        val wanted = restored.flatMap { r -> r.albums.map { it to r } }.groupBy({ it.first }, { it.second })
        synchronized(LibraryChanges) {
            val store = LibraryStore(context)
            var library = store.load()
            wanted.forEach { (name, files) ->
                val keys = files.map { it.key }
                val album = library.albums.firstOrNull { it.name == name }
                    ?: library.createAlbum(name).let { (next, made) -> library = next; made }
                library = library.addTo(album.id, keys)
                val own = files.map { it.folder }.firstOrNull { it.startsWith("Pictures/Lumora/") }
                if (album.folder == null && own != null) library = library.withFolder(album.id, own)
            }
            store.save(library)
        }
        LibraryChanges.changed()
    }
}
