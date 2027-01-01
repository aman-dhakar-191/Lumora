// A location run by the Lumora Backup program on a PC.
package com.aman.lumora.backup

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

class PcTarget(
    private val location: BackupLocation,
    /** Called with the addresses the PC reports for itself, to save for next time. */
    private val learned: (List<String>) -> Unit
) : BackupTarget {
    private val client = location.client()

    /** How much of a half-sent file the PC already holds, from the last [have]. */
    private var partial = JSONObject()

    override fun connect(): Abilities {
        val info = client.connect()
        learned(client.knownUrls)
        val online = info.optBoolean("online")
        val offline = "Its folder isn't available. Is the drive plugged in?"
        val restore = if (online && info.optBoolean("restore", true)) null else "${location.name} can't restore right now"
        return Abilities(
            noBackup = when {
                !online -> offline
                !info.optBoolean("receive", true) -> "Backups are turned off for it on the PC."
                else -> null
            },
            noRestore = restore,
            takesChanges = info.optBoolean("receive", true),
            binDays = info.optInt("binDays").takeIf { it > 0 }
        )
    }

    override fun have(shas: List<String>): Set<String> {
        val answer = client.call("have", JSONObject().put("shas", jsonArray(shas))).json
        partial = answer.optJSONObject("partial") ?: JSONObject()
        return answer.getJSONArray("have").stringList().toHashSet()
    }

    override fun send(sha: String, length: Long, meta: JSONObject, open: (Long) -> InputStream, keepGoing: () -> Unit) {
        val buffer = ByteArray(minOf(length, Wire.CHUNK.toLong()).toInt())
        var offset = partial.optLong(sha).coerceIn(0, length)
        var moved = 0
        var input = open(offset)
        try {
            while (offset < length) {
                keepGoing()
                val count = try {
                    input.readUpTo(buffer, minOf(length - offset, buffer.size.toLong()).toInt())
                } catch (e: IOException) {
                    throw UnreadableFile()
                }
                if (count == 0) throw DamagedUpload()
                val next = client.call("put", JSONObject().put("sha", sha).put("size", length).put("offset", offset),
                    buffer, count).json.getLong("offset")
                if (next != offset + count) {
                    // The PC has a different amount than we thought: carry on from what it has.
                    if (++moved > 3) throw DamagedUpload()
                    input.close()
                    input = open(next)
                }
                offset = next
            }
        } finally {
            input.close()
        }
        try {
            client.call("commit", JSONObject().put("sha", sha).put("size", length).put("meta", meta))
        } catch (e: BackupRefused) {
            if (e.code == "server") throw DamagedUpload()
            throw e
        }
    }

    override fun updateMeta(metas: Map<String, JSONObject>) {
        val body = JSONObject()
        metas.forEach { (sha, meta) -> body.put(sha, meta) }
        client.call("meta", JSONObject().put("metas", body))
    }

    override fun markGone(shas: List<String>) {
        client.call("gone", JSONObject().put("shas", jsonArray(shas)))
    }

    override fun remove(shas: List<String>) {
        shas.chunked(500).forEach { client.call("remove", JSONObject().put("shas", jsonArray(it))) }
    }

    override fun bringBack(shas: List<String>) {
        shas.chunked(500).forEach { client.call("bringBack", JSONObject().put("shas", jsonArray(it))) }
    }

    override fun prepareRestore(keepGoing: () -> Unit, progress: (String, Int, Int) -> Unit) {
        val until = System.currentTimeMillis() + 10 * 60_000
        while (client.call("restoreAsk").json.optString("status") != "approved") {
            keepGoing()
            progress("Approve it on ${location.name}", 0, 0)
            if (System.currentTimeMillis() > until) throw BackupRefused("approval", "The restore wasn't approved on the PC.")
            Thread.sleep(3_000)
        }
    }

    override fun list(keepGoing: () -> Unit): List<RemoteFile> {
        val out = mutableListOf<RemoteFile>()
        var after = 0
        while (after >= 0) {
            keepGoing()
            val json = client.call("list", JSONObject().put("after", after).put("bin", true)).json
            val items = json.getJSONArray("items")
            for (i in 0 until items.length()) {
                val o = items.getJSONObject(i)
                out += RemoteFile(o.getString("sha"), o.getLong("size"), o.optBoolean("gone"), o.getJSONObject("meta"),
                    o.optLong("removed"))
            }
            after = json.getInt("next")
        }
        return out
    }

    override fun download(file: RemoteFile, out: OutputStream, keepGoing: () -> Unit) {
        var offset = 0L
        try {
            while (offset < file.size) {
                keepGoing()
                val part = client.call("get", JSONObject().put("sha", file.sha).put("offset", offset).put("length", Wire.CHUNK)).payload
                if (part.isEmpty()) break
                out.write(part)
                offset += part.size
            }
        } catch (e: BackupRefused) {
            if (e.code == "approval" || e.code == "disabled") throw LocationDown(e.message.orEmpty())
            throw e
        } catch (e: BackupUnreachable) {
            throw LocationDown(e.message.orEmpty())
        }
    }
}
