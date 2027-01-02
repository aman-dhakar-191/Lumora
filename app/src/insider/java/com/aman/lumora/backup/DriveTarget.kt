// A location that is a "Lumora Backup" folder in the owner's Google Drive. One sealed file per photo or video, named
// after a keyed hash of its bytes, so the same file is never kept twice. Its details travel in the file's Drive
// description, sealed too. The bin is Drive's own: a removed file is moved there and Google deletes it after 30 days.
// Pure JVM, so it is unit tested against a pretend Drive.
package com.aman.lumora.backup

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest

/** An upload that can be carried on later: Drive keeps its address for a week. */
class UploadSession(val address: String, val salt: ByteArray, val started: Long, val length: Long)

interface UploadSessions {
    fun get(sha: String): UploadSession?
    fun put(sha: String, session: UploadSession)
    fun remove(sha: String)
}

class DriveFolder(val id: String, val headerId: String, val header: JSONObject)

/** Finding and making the backup folder. */
object DriveVault {
    const val FOLDER_NAME = "Lumora Backup"
    private const val HEADER_NAME = "lumora-backup.json"
    private const val FOLDER_TYPE = "application/vnd.google-apps.folder"

    /** The backups this Google account already has, newest first. */
    fun find(api: DriveApi): List<DriveFolder> {
        val folders = api.list("mimeType = '$FOLDER_TYPE' and appProperties has { key='lumora' and value='backup' } and trashed = false",
            "id,createdTime").sortedByDescending { it.optString("createdTime") }
        return folders.mapNotNull { folder ->
            val id = folder.getString("id")
            // A folder without its header is a set-up that never finished.
            val header = api.list("'$id' in parents and name = '$HEADER_NAME' and trashed = false", "id").firstOrNull()
                ?: return@mapNotNull null
            val json = runCatching { JSONObject(String(api.read(header.getString("id")), Charsets.UTF_8)) }
            val value = json.getOrElse { if (it is LocationDown) throw it else return@mapNotNull null }
            DriveFolder(id, header.getString("id"), value)
        }
    }

    /** The folder's header as it is now, or null when it has none. */
    fun read(api: DriveApi, folder: String): DriveFolder? {
        val header = api.list("'$folder' in parents and name = '$HEADER_NAME' and trashed = false", "id").firstOrNull()
            ?: return null
        val id = header.getString("id")
        return DriveFolder(folder, id, JSONObject(String(api.read(id), Charsets.UTF_8)))
    }

    /** Rewrites the header, which holds the ways into the backup. The files stay as they are. */
    fun save(api: DriveApi, folder: DriveFolder, header: JSONObject) =
        api.replaceSmall(folder.headerId, header.toString().toByteArray())

    fun create(api: DriveApi, header: JSONObject): String {
        val folder = api.createFolder(JSONObject().put("name", FOLDER_NAME).put("mimeType", FOLDER_TYPE)
            .put("appProperties", JSONObject().put("lumora", "backup")))
        api.createSmall(JSONObject().put("name", HEADER_NAME).put("parents", org.json.JSONArray().put(folder)),
            header.toString().toByteArray())
        return folder
    }
}

class DriveTarget(
    private val api: DriveApi,
    private val folderId: String,
    private val key: ByteArray,
    /** The account the location was set up with. */
    private val account: String,
    private val sessions: UploadSessions,
    private val now: () -> Long = System::currentTimeMillis
) : BackupTarget {
    private class Entry(val id: String, val name: String, val sha: String, val size: Long, var gone: Boolean, var meta: JSONObject,
                        /** When it went to the bin; 0 when it isn't there. */
                        var removed: Long = 0L)

    private var index: MutableMap<String, Entry>? = null

    /** Room left in the account, or null when it has no limit. */
    private var free: Long? = null

    override fun connect(): Abilities {
        val quota = api.quota()
        if (account.isNotBlank() && !quota.email.equals(account, ignoreCase = true)) {
            throw DriveSignInNeeded("Google Drive is connected to another account. This backup is in $account.")
        }
        free = quota.free
        val folder = api.get(folderId, "id,trashed")
        if (folder == null || folder.optBoolean("trashed")) {
            val gone = "The ${DriveVault.FOLDER_NAME} folder isn't in Drive any more. Remove this location and add it again."
            return Abilities(noBackup = gone, noRestore = gone, takesChanges = false)
        }
        return Abilities(binDays = BIN_DAYS)
    }

    private fun index(keepGoing: () -> Unit = {}): MutableMap<String, Entry> = index ?: run {
        val out = mutableMapOf<String, Entry>()
        api.list("'$folderId' in parents", "id,name,description,trashed", keepGoing).forEach { file ->
            val name = file.optString("name")
            val text = file.optString("description")
            if (!name.endsWith(".lmr") || text.isEmpty()) return@forEach
            // A file this key can't open isn't part of this backup.
            val sealed = runCatching { DriveCrypto.openMeta(key, name, text) }.getOrNull() ?: return@forEach
            val sha = sealed.optString("sha")
            if (DriveCrypto.objectName(key, sha) != name) return@forEach
            val trashed = file.optBoolean("trashed")
            // A copy outside the bin counts over one inside it.
            if (trashed && out[sha]?.removed == 0L) return@forEach
            out[sha] = Entry(file.getString("id"), name, sha, sealed.optLong("size"), sealed.optBoolean("gone"),
                sealed.optJSONObject("meta") ?: JSONObject(),
                if (!trashed) 0L else sealed.optLong("removed").takeIf { it > 0 } ?: now())
        }
        index = out
        out
    }

    private fun describe(sha: String, name: String, size: Long, gone: Boolean, meta: JSONObject, removed: Long = 0L) =
        DriveCrypto.sealMeta(key, name, JSONObject().put("sha", sha).put("size", size).put("gone", gone)
            .put("removed", removed).put("meta", meta))

    private fun rewrite(entry: Entry, gone: Boolean = entry.gone, meta: JSONObject = entry.meta, removed: Long = entry.removed) {
        val changes = JSONObject().put("description", describe(entry.sha, entry.name, entry.size, gone, meta, removed))
        if ((removed > 0) != (entry.removed > 0)) changes.put("trashed", removed > 0)
        api.update(entry.id, changes)
        entry.gone = gone
        entry.meta = meta
        entry.removed = removed
    }

    override fun remove(shas: List<String>) {
        shas.forEach { sha -> index()[sha]?.takeIf { it.removed == 0L }?.let { rewrite(it, removed = now()) } }
    }

    override fun bringBack(shas: List<String>) {
        shas.forEach { sha -> index()[sha]?.takeIf { it.removed > 0 }?.let { rewrite(it, removed = 0L) } }
    }

    override fun have(shas: List<String>): Set<String> {
        val index = index()
        return shas.filterTo(HashSet()) { sha ->
            val entry = index[sha] ?: return@filterTo false
            if (entry.gone || entry.removed > 0) rewrite(entry, gone = false, removed = 0L) // it is on the phone after all
            true
        }
    }

    override fun updateMeta(metas: Map<String, JSONObject>) {
        metas.forEach { (sha, meta) -> index()[sha]?.let { rewrite(it, meta = meta) } }
    }

    override fun markGone(shas: List<String>) {
        shas.forEach { sha -> index()[sha]?.takeIf { !it.gone }?.let { rewrite(it, gone = true) } }
    }

    override fun send(sha: String, length: Long, meta: JSONObject, open: (Long) -> InputStream, keepGoing: () -> Unit) {
        val total = DriveCrypto.sealedLength(length)
        free?.let { if (it - total < KEEP_FREE) throw NoRoom() }
        val name = DriveCrypto.objectName(key, sha)
        var failures = 0
        var restarts = 0
        while (true) {
            var session = sessions.get(sha)?.takeIf { it.length == length && now() - it.started < SESSION_LIFE }
            val resumed = session != null
            var offset = 0L
            var done: JSONObject? = null
            try {
                if (session != null) {
                    when (val state = api.queryUpload(session.address, total)) {
                        is Upload.Done -> done = state.file
                        is Upload.At -> offset = state.offset
                        Upload.Expired -> {
                            sessions.remove(sha)
                            continue
                        }
                    }
                }
                if (session == null) {
                    val salt = DriveCrypto.randomBytes(DriveCrypto.SALT)
                    val details = JSONObject().put("name", name).put("parents", org.json.JSONArray().put(folderId))
                        .put("description", describe(sha, name, length, false, meta))
                    session = UploadSession(api.startUpload(details, total), salt, now(), length)
                    sessions.put(sha, session)
                }
                var sealedSha: String? = null
                if (done == null) {
                    val result = upload(sha, session, offset, total, open, keepGoing)
                    if (result == null) {
                        // The session vanished under us.
                        sessions.remove(sha)
                        if (++restarts > 1) throw DamagedUpload()
                        continue
                    }
                    done = result.first
                    sealedSha = result.second
                }
                finish(sha, name, length, meta, done!!, total, sealedSha, resumed)
                free = free?.minus(total)
                return
            } catch (e: DriveError) {
                sessions.remove(sha)
                if (e.reason == "storageQuotaExceeded") {
                    free = 0
                    throw NoRoom()
                }
                // Anything Drive refuses about one file leaves the rest to be tried.
                if (e.code in 400..499) throw DamagedUpload()
                throw LocationDown(e.message.orEmpty())
            } catch (e: LocationDown) {
                throw e
            } catch (e: DamagedUpload) {
                sessions.remove(sha)
                throw e
            } catch (e: UnreadableFile) {
                throw e
            } catch (e: IOException) {
                // The network dropped: ask Drive how far it got and carry on.
                keepGoing()
                if (++failures > 4) throw LocationDown("Google Drive didn't answer. It carries on next time.")
                Thread.sleep(minOf(failures * 2_000L, 8_000L))
            }
        }
    }

    /**
     * Sends the sealed file from [from] on. Returns Drive's answer and the SHA-256 of the sealed bytes, or null when
     * the session is gone.
     */
    private fun upload(sha: String, session: UploadSession, from: Long, total: Long, open: (Long) -> InputStream,
                       keepGoing: () -> Unit): Pair<JSONObject, String>? {
        val digest = MessageDigest.getInstance("SHA-256")
        DriveCrypto.Sealing(key, session.salt, session.length, open(0)).use { sealing ->
            val buffer = ByteArray(minOf(total, CHUNK.toLong()).toInt())
            var position = 0L
            var wanted = from
            while (position < total) {
                keepGoing()
                val count = sealing.readUpTo(buffer, minOf(total - position, buffer.size.toLong()).toInt())
                if (count == 0) throw DamagedUpload()
                digest.update(buffer, 0, count)
                val end = position + count
                // The last piece is held back unless what was read is still the file that was asked for.
                if (end == total && sealing.plainSha() != sha) throw DamagedUpload()
                while (wanted < end) {
                    if (wanted < position) throw IOException("Google Drive lost part of the upload")
                    val skip = (wanted - position).toInt()
                    val piece = if (skip == 0) buffer else buffer.copyOfRange(skip, count)
                    when (val state = api.putChunk(session.address, piece, count - skip, wanted, total)) {
                        is Upload.Done -> {
                            // Read the rest so the checksum covers the whole file.
                            if (end != total) throw DamagedUpload()
                            return state.file to Wire.hex(digest.digest())
                        }
                        is Upload.At -> {
                            if (state.offset <= wanted) throw IOException("Google Drive didn't take the piece")
                            wanted = state.offset
                        }
                        Upload.Expired -> return null
                    }
                }
                position = end
            }
        }
        // Everything was sent but Drive never said it was done.
        throw IOException("Google Drive didn't finish the upload")
    }

    private fun finish(sha: String, name: String, length: Long, meta: JSONObject, file: JSONObject, total: Long,
                       sealedSha: String?, resumed: Boolean) {
        val id = file.getString("id")
        val size = file.optString("size").toLongOrNull()
        val checksum = file.optString("sha256Checksum")
        if ((size != null && size != total) || (sealedSha != null && checksum.isNotEmpty() && !checksum.equals(sealedSha, ignoreCase = true))) {
            api.delete(id)
            throw DamagedUpload()
        }
        val entry = Entry(id, name, sha, length, false, meta)
        // A carried-on upload was labelled when it began: label it again with what is true now.
        if (resumed) rewrite(entry)
        index?.put(sha, entry)
        sessions.remove(sha)
    }

    override fun list(keepGoing: () -> Unit): List<RemoteFile> =
        index(keepGoing).values.map { RemoteFile(it.sha, it.size, it.gone, it.meta, it.removed) }

    override fun download(file: RemoteFile, out: OutputStream, keepGoing: () -> Unit) {
        val entry = index(keepGoing)[file.sha] ?: throw IOException("The file isn't in Drive any more")
        DriveCrypto.open(key, entry.size, { from, to -> api.read(entry.id, from, to) }, { out.write(it) }, keepGoing)
    }

    companion object {
        /** Google deletes what is in Drive's bin after this long. */
        const val BIN_DAYS = 30

        /** Drive's room is shared with Gmail, which stops receiving when it is full. */
        const val KEEP_FREE = 500L * 1024 * 1024
        private const val CHUNK = 4 * 1024 * 1024 // Drive wants multiples of 256 KB
        private const val SESSION_LIFE = 6L * 24 * 60 * 60 * 1000
    }
}
