// What the phone remembers about its backups, kept in Lumora's encrypted format.
package com.aman.lumora.backup

import android.content.Context
import com.aman.lumora.KeystoreKeyWrapper
import com.aman.lumora.SecureMediaFormat
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * A location and the owner's rules for it: a paired PC, or a folder in Google Drive. For Drive, [key] is the
 * backup's own key (opened once with the passphrase) and [deviceId] and [urls] are empty.
 */
data class BackupLocation(
    val id: String,
    val name: String,
    val deviceId: String,
    val key: ByteArray,
    val urls: List<String>,
    val accessId: String = "",
    val accessSecret: String = "",
    /** Back up by itself on Wi-Fi while charging. */
    val auto: Boolean = true,
    /** Everything the gallery shows (hidden albums not included), or only [chosen]. */
    val everything: Boolean = true,
    /** `path:<folder>` for phone folders (hidden albums too), `lumora:<id>` for Lumora albums. */
    val chosen: Set<String> = emptySet(),
    val lastRun: Long = 0L,
    val lastMessage: String = "",
    val kind: String = PC,
    /** Drive only: the Google account and the folder. */
    val account: String = "",
    val folderId: String = "",
    /** Drive only: a passkey opens the backup. */
    val passkey: Boolean = false
) {
    val isDrive: Boolean get() = kind == DRIVE
    fun client() = BackupClient(deviceId, key, Endpoint(id, urls, accessId, accessSecret))

    companion object {
        const val PC = "pc"
        const val DRIVE = "drive"
    }
}

/** What is known to be on a location, per file hash. */
data class Stored(val itemKey: String, val name: String, val size: Long, val metaHash: String, val gone: Boolean = false)

/** [size] and [modified] are what Android listed when it was read; [length] is how many bytes were read. */
class CachedHash(val size: Long, val modified: Long, val sha: String, val length: Long)

object BackupStore {
    private val lock = Any()
    private fun dir(context: Context) = File(context.filesDir, "backup").apply { mkdirs() }

    private fun read(context: Context, name: String): JSONObject? {
        val file = File(dir(context), name)
        if (!file.isFile) return null
        return runCatching {
            JSONObject(String(SecureMediaFormat.decryptBytes(file, KeystoreKeyWrapper.shared), Charsets.UTF_8))
        }.getOrNull()
    }

    private fun write(context: Context, name: String, json: JSONObject) {
        val file = File(dir(context), name)
        val temp = File(dir(context), "$name.tmp")
        temp.writeBytes(SecureMediaFormat.encryptBytes(json.toString().toByteArray(Charsets.UTF_8), KeystoreKeyWrapper.shared))
        if (!temp.renameTo(file)) {
            file.delete()
            check(temp.renameTo(file)) { "Couldn't save the backup state" }
        }
    }

    fun locations(context: Context): List<BackupLocation> = synchronized(lock) {
        val list = read(context, "locations.lmr")?.optJSONArray("locations") ?: return@synchronized emptyList()
        (0 until list.length()).map { i ->
            val o = list.getJSONObject(i)
            BackupLocation(o.getString("id"), o.getString("name"), o.getString("device"), Wire.fromBase64(o.getString("key")),
                o.getJSONArray("urls").strings(), o.optString("accessId"), o.optString("accessSecret"),
                o.optBoolean("auto", true), o.optBoolean("everything", true), o.optJSONArray("chosen").strings().toSet(),
                o.optLong("lastRun"), o.optString("lastMessage"), o.optString("kind", BackupLocation.PC),
                o.optString("account"), o.optString("folder"), o.optBoolean("passkey"))
        }
    }

    private fun save(context: Context, locations: List<BackupLocation>) {
        write(context, "locations.lmr", JSONObject().put("locations", JSONArray().apply {
            locations.forEach { l ->
                put(JSONObject().put("id", l.id).put("name", l.name).put("device", l.deviceId).put("key", Wire.base64(l.key))
                    .put("urls", JSONArray(l.urls)).put("accessId", l.accessId).put("accessSecret", l.accessSecret)
                    .put("auto", l.auto).put("everything", l.everything).put("chosen", JSONArray(l.chosen.toList()))
                    .put("lastRun", l.lastRun).put("lastMessage", l.lastMessage).put("kind", l.kind)
                    .put("account", l.account).put("folder", l.folderId).put("passkey", l.passkey))
            }
        }))
    }

    /** Adds a location, or replaces the pairing of one paired before, keeping the owner's rules. */
    fun put(context: Context, location: BackupLocation) = synchronized(lock) {
        val all = locations(context)
        val old = all.firstOrNull { it.id == location.id }
        val merged = if (old == null) location else location.copy(auto = old.auto, everything = old.everything, chosen = old.chosen)
        save(context, all.filterNot { it.id == location.id } + merged)
    }

    fun update(context: Context, id: String, change: (BackupLocation) -> BackupLocation) = synchronized(lock) {
        save(context, locations(context).map { if (it.id == id) change(it) else it })
    }

    /** Forgets a location on this phone. Nothing in the backup changes. */
    fun remove(context: Context, id: String) = synchronized(lock) {
        save(context, locations(context).filterNot { it.id == id })
        File(dir(context), "record-$id.lmr").delete()
        File(dir(context), "uploads-$id.lmr").delete()
        Unit
    }

    fun record(context: Context, location: String): MutableMap<String, Stored> = synchronized(lock) {
        val out = mutableMapOf<String, Stored>()
        val json = read(context, "record-$location.lmr") ?: return@synchronized out
        json.keys().forEach { sha ->
            val a = json.getJSONArray(sha)
            out[sha] = Stored(a.getString(0), a.getString(1), a.getLong(2), a.getString(3), a.optBoolean(4))
        }
        out
    }

    fun saveRecord(context: Context, location: String, record: Map<String, Stored>) = synchronized(lock) {
        // Skipped when the location was removed while a run was still going.
        if (locations(context).any { it.id == location }) {
            write(context, "record-$location.lmr", JSONObject().apply {
                record.forEach { (sha, s) ->
                    put(sha, JSONArray().put(s.itemKey).put(s.name).put(s.size).put(s.metaHash).put(s.gone))
                }
            })
        }
    }

    /** Half-finished Drive uploads, so a long video carries on where it stopped. */
    fun uploadSessions(context: Context, location: String): UploadSessions = object : UploadSessions {
        private val name = "uploads-$location.lmr"
        private fun all() = read(context, name) ?: JSONObject()

        override fun get(sha: String): UploadSession? = synchronized(lock) {
            all().optJSONObject(sha)?.let {
                UploadSession(it.getString("address"), Wire.fromBase64(it.getString("salt")), it.getLong("started"), it.getLong("length"))
            }
        }

        override fun put(sha: String, session: UploadSession) = synchronized(lock) {
            write(context, name, all().put(sha, JSONObject().put("address", session.address).put("salt", Wire.base64(session.salt))
                .put("started", session.started).put("length", session.length)))
        }

        override fun remove(sha: String) = synchronized(lock) {
            val json = all()
            if (json.remove(sha) != null) write(context, name, json)
        }
    }

    /** Hashes already worked out, so a file is read once and again only when it changes. */
    fun hashes(context: Context): MutableMap<String, CachedHash> = synchronized(lock) {
        val out = mutableMapOf<String, CachedHash>()
        val json = read(context, "hashes.lmr") ?: return@synchronized out
        json.keys().forEach { key ->
            val a = json.getJSONArray(key)
            out[key] = CachedHash(a.getLong(0), a.getLong(1), a.getString(2), a.getLong(3))
        }
        out
    }

    fun saveHashes(context: Context, hashes: Map<String, CachedHash>) = synchronized(lock) {
        write(context, "hashes.lmr", JSONObject().apply {
            hashes.forEach { (key, h) -> put(key, JSONArray().put(h.size).put(h.modified).put(h.sha).put(h.length)) }
        })
    }

    private fun JSONArray?.strings(): List<String> = if (this == null) emptyList() else (0 until length()).map { getString(it) }
}
