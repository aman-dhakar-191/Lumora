package com.aman.lumora.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLDecoder
import java.security.MessageDigest

/** As much of the Drive API as the backup uses, in memory. */
class PretendDrive : DriveHttp {
    class Stored(val id: String, var name: String, val parent: String?, val folder: Boolean) {
        var content = ByteArray(0)
        var description = ""
        var trashed = false
        var app = ""
    }

    private class Session(val metadata: JSONObject, val total: Long) {
        val data = ByteArrayOutputStream()
        var done: Stored? = null
    }

    val files = LinkedHashMap<String, Stored>()
    private val sessions = LinkedHashMap<String, Session>()
    private var next = 0

    var limit: Long? = 15L shl 30
    var used = 0L
    var email = "owner@example.com"

    /** Called before each call; throw to lose the connection. */
    var before: (method: String, url: String) -> Unit = { _, _ -> }
    val calls = mutableListOf<String>()

    private fun reply(code: Int, json: JSONObject? = null, body: ByteArray = ByteArray(0), headers: Map<String, String> = emptyMap()) =
        HttpReply(code, headers, json?.toString()?.toByteArray() ?: body)

    private fun error(code: Int, reason: String) = reply(code, JSONObject().put("error",
        JSONObject().put("message", reason).put("errors", JSONArray().put(JSONObject().put("reason", reason)))))

    private fun params(url: String) = url.substringAfter('?', "").split('&').filter { it.isNotEmpty() }
        .associate { it.substringBefore('=') to URLDecoder.decode(it.substringAfter('='), "UTF-8") }

    private fun describe(file: Stored) = JSONObject().put("id", file.id).put("name", file.name)
        .put("description", file.description).put("trashed", file.trashed).put("size", file.content.size.toString())
        .put("sha256Checksum", Wire.hex(MessageDigest.getInstance("SHA-256").digest(file.content)))
        .put("createdTime", file.id)

    private fun make(metadata: JSONObject, content: ByteArray): Stored {
        val file = Stored("f%04d".format(++next), metadata.getString("name"), metadata.optJSONArray("parents")?.getString(0),
            metadata.optString("mimeType") == "application/vnd.google-apps.folder")
        file.content = content
        file.description = metadata.optString("description")
        file.app = metadata.optJSONObject("appProperties")?.optString("lumora").orEmpty()
        files[file.id] = file
        used += content.size
        return file
    }

    override fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, length: Int): HttpReply {
        before(method, url)
        calls += "$method ${url.substringAfter("googleapis.com").substringBefore('?')}"
        val bytes = body?.copyOf(length) ?: ByteArray(0)
        val path = url.substringAfter("googleapis.com").substringBefore('?')
        val query = params(url)
        if (headers["Authorization"] != "Bearer token") return error(401, "authError")

        if (path == "/drive/v3/about") {
            val quota = JSONObject().put("usage", used.toString())
            limit?.let { quota.put("limit", it.toString()) }
            return reply(200, JSONObject().put("user", JSONObject().put("emailAddress", email)).put("storageQuota", quota))
        }
        if (path == "/drive/v3/files" && method == "GET") {
            val q = query.getValue("q")
            val parent = Regex("'([^']+)' in parents").find(q)?.groupValues?.get(1)
            val name = Regex("name = '([^']+)'").find(q)?.groupValues?.get(1)
            val found = files.values.filter { file ->
                (parent == null || file.parent == parent) && (name == null || file.name == name) &&
                    ("appProperties has" !in q || file.app == "backup") && ("trashed = false" !in q || !file.trashed)
            }
            return reply(200, JSONObject().put("files", JSONArray(found.map(::describe))))
        }
        if (path == "/drive/v3/files" && method == "POST") {
            return reply(200, describe(make(JSONObject(String(bytes)), ByteArray(0))))
        }
        if (path == "/upload/drive/v3/files" && query["uploadType"] == "multipart") {
            val text = String(bytes, Charsets.ISO_8859_1)
            val parts = text.split("--" + text.substringAfter("--").substringBefore("\r\n"))
            fun content(part: String) = part.substringAfter("\r\n\r\n").removeSuffix("\r\n")
            return reply(200, describe(make(JSONObject(content(parts[1])), content(parts[2]).toByteArray(Charsets.ISO_8859_1))))
        }
        if (path == "/upload/drive/v3/files" && method == "POST") {
            val id = "s${++next}"
            sessions[id] = Session(JSONObject(String(bytes)), headers.getValue("X-Upload-Content-Length").toLong())
            return reply(200, headers = mapOf("Location" to "https://www.googleapis.com/upload/drive/v3/files?upload_id=$id"))
        }
        if (path == "/upload/drive/v3/files" && method == "PUT") {
            val session = sessions[query.getValue("upload_id")] ?: return error(404, "notFound")
            session.done?.let { return reply(200, describe(it)) }
            val range = headers.getValue("Content-Range").removePrefix("bytes ")
            if (!range.startsWith("*")) {
                val from = range.substringBefore('-').toLong()
                if (from != session.data.size().toLong()) return held(session)
                session.data.write(bytes)
            }
            if (session.data.size().toLong() < session.total) return held(session)
            limit?.let { if (used + session.total > it) return error(403, "storageQuotaExceeded") }
            val file = make(session.metadata, session.data.toByteArray())
            session.done = file
            return reply(200, describe(file))
        }
        val id = path.substringAfterLast('/')
        val file = files[id] ?: return error(404, "notFound")
        if (path.startsWith("/upload/") && method == "PATCH" && query["uploadType"] == "media") {
            file.content = bytes
            return reply(200, describe(file))
        }
        return when (method) {
            "GET" -> if (query["alt"] == "media") {
                val range = headers["Range"]?.removePrefix("bytes=")
                if (range == null) reply(200, body = file.content) else {
                    val from = range.substringBefore('-').toInt()
                    val to = minOf(range.substringAfter('-').toInt() + 1, file.content.size)
                    reply(206, body = file.content.copyOfRange(from, to))
                }
            } else reply(200, describe(file))
            "PATCH" -> {
                val changes = JSONObject(String(bytes))
                if (changes.has("description")) file.description = changes.getString("description")
                if (changes.has("trashed")) file.trashed = changes.getBoolean("trashed")
                reply(200, describe(file))
            }
            "DELETE" -> {
                files.remove(id)
                used -= file.content.size
                reply(204)
            }
            else -> throw IOException("Not pretended: $method $path")
        }
    }

    private fun held(session: Session) = reply(308, headers =
        if (session.data.size() == 0) emptyMap() else mapOf("Range" to "bytes=0-${session.data.size() - 1}"))
}

class MemorySessions : UploadSessions {
    val all = mutableMapOf<String, UploadSession>()
    override fun get(sha: String) = all[sha]
    override fun put(sha: String, session: UploadSession) {
        all[sha] = session
    }
    override fun remove(sha: String) {
        all.remove(sha)
    }
}

val pretendTokens = object : DriveTokens {
    override fun token() = "token"
    override fun refused(token: String) = Unit
}
