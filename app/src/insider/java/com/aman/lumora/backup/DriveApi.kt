// The few Google Drive calls the backup needs. Pure JVM (the transport is replaced in tests).
package com.aman.lumora.backup

import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

class HttpReply(val code: Int, private val headers: Map<String, String>, val body: ByteArray) {
    fun header(name: String): String? = headers.entries.firstOrNull { it.key.equals(name, ignoreCase = true) }?.value
    fun text() = String(body, Charsets.UTF_8)
}

fun interface DriveHttp {
    /** Sends the first [length] bytes of [body]. Throws IOException when there is no answer. */
    fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, length: Int): HttpReply
}

object UrlHttp : DriveHttp {
    override fun send(method: String, url: String, headers: Map<String, String>, body: ByteArray?, length: Int): HttpReply {
        val connection = URL(url).openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 20_000
            connection.readTimeout = 120_000
            // "308 Resume Incomplete" is an answer here, not somewhere else to go.
            connection.instanceFollowRedirects = false
            connection.requestMethod = method
            headers.forEach { (name, value) -> connection.setRequestProperty(name, value) }
            if (body != null) {
                connection.doOutput = true
                connection.setFixedLengthStreamingMode(length)
                connection.outputStream.use { it.write(body, 0, length) }
            }
            val code = connection.responseCode
            val stream = if (code >= 400) connection.errorStream else connection.inputStream
            val out = ByteArrayOutputStream()
            stream?.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    out.write(buffer, 0, count)
                    if (out.size() > 32 * 1024 * 1024) throw IOException("Answer too large")
                }
            }
            val replyHeaders = connection.headerFields.entries.filter { it.key != null }
                .associate { it.key to it.value.first() }
            return HttpReply(code, replyHeaders, out.toByteArray())
        } finally {
            connection.disconnect()
        }
    }
}

/** Gets Google's short-lived access tokens. */
interface DriveTokens {
    fun token(): String

    /** [token] was refused: don't hand it out again. */
    fun refused(token: String)
}

/** Google said no. [reason] is its short word for why. */
class DriveError(val code: Int, val reason: String, message: String) : IOException(message)

/** The owner has to allow Drive again, which only the screen can ask. */
class DriveSignInNeeded(message: String = "Open Lumora's backup screen and connect Google Drive again.") : LocationDown(message)

class DriveQuota(val email: String, /** Null when the account has no limit. */ val limit: Long?, val used: Long) {
    val free: Long? get() = limit?.let { (it - used).coerceAtLeast(0) }
}

/** Where an upload stands. */
sealed class Upload {
    class Done(val file: JSONObject) : Upload()
    /** Drive has this many bytes. */
    class At(val offset: Long) : Upload()
    /** The session is gone: start again. */
    object Expired : Upload()
}

class DriveApi(
    private val tokens: DriveTokens,
    private val http: DriveHttp = UrlHttp,
    private val pause: (Long) -> Unit = { Thread.sleep(it) }
) {
    private fun encode(text: String) = URLEncoder.encode(text, "UTF-8")

    /** One call, with a token. Busy answers are tried again; anything else is the caller's to read. */
    private fun raw(method: String, url: String, headers: Map<String, String> = emptyMap(), body: ByteArray? = null,
                    length: Int = body?.size ?: 0): HttpReply {
        // The token only ever goes to Google.
        if (!url.startsWith("$HOST/")) throw IOException("Refusing to send to $url")
        var renewed = false
        var attempt = 0
        while (true) {
            val token = tokens.token()
            val reply = http.send(method, url, headers + ("Authorization" to "Bearer $token"), body, length)
            if (reply.code == 401 && !renewed) {
                tokens.refused(token)
                renewed = true
                continue
            }
            if (reply.code == 401) throw DriveSignInNeeded()
            val busy = reply.code == 429 || reply.code >= 500 ||
                (reply.code == 403 && reason(reply).let { it == "rateLimitExceeded" || it == "userRateLimitExceeded" })
            if (busy && attempt < 4) {
                pause(1_000L shl attempt++)
                continue
            }
            return reply
        }
    }

    private fun reason(reply: HttpReply): String = runCatching {
        val error = JSONObject(reply.text()).getJSONObject("error")
        error.optJSONArray("errors")?.optJSONObject(0)?.optString("reason")?.takeIf { it.isNotEmpty() }
            ?: error.optString("status")
    }.getOrDefault("")

    private fun problem(reply: HttpReply): IOException {
        val reason = reason(reply)
        val said = runCatching { JSONObject(reply.text()).getJSONObject("error").optString("message") }.getOrDefault("")
        return when {
            reason == "storageQuotaExceeded" -> DriveError(reply.code, reason, "Google Drive is full")
            reason == "accessNotConfigured" || reply.text().contains("SERVICE_DISABLED") -> LocationDown(
                "Turn on the Google Drive API in Google Cloud project mynote-d76ff, then try again in a few minutes.")
            reason == "insufficientPermissions" || reason == "insufficientFilePermissions" -> DriveSignInNeeded()
            else -> DriveError(reply.code, reason, "Google Drive answered ${reply.code}" + if (said.isBlank()) "" else ": $said")
        }
    }

    private fun json(reply: HttpReply): JSONObject {
        if (reply.code !in 200..299) throw problem(reply)
        return runCatching { JSONObject(reply.text()) }.getOrElse { throw IOException("Google Drive's answer couldn't be read") }
    }

    private fun jsonBody(method: String, url: String, body: JSONObject): HttpReply =
        raw(method, url, mapOf("Content-Type" to "application/json; charset=UTF-8"), body.toString().toByteArray())

    fun quota(): DriveQuota {
        val json = json(raw("GET", "$HOST/drive/v3/about?fields=user(emailAddress),storageQuota(limit,usage)"))
        val quota = json.getJSONObject("storageQuota")
        return DriveQuota(json.getJSONObject("user").optString("emailAddress"),
            if (quota.has("limit")) quota.getString("limit").toLong() else null,
            quota.optString("usage", "0").toLong())
    }

    /** Every file matching [query] that this app may see, newest first. */
    fun list(query: String, fields: String, keepGoing: () -> Unit = {}): List<JSONObject> {
        val out = mutableListOf<JSONObject>()
        var page = ""
        do {
            keepGoing()
            val json = json(raw("GET", "$HOST/drive/v3/files?pageSize=1000&spaces=drive&q=${encode(query)}" +
                "&fields=${encode("nextPageToken,incompleteSearch,files($fields)")}" +
                if (page.isEmpty()) "" else "&pageToken=${encode(page)}"))
            if (json.optBoolean("incompleteSearch")) throw IOException("Google Drive didn't list everything. Try again.")
            val files = json.optJSONArray("files") ?: JSONArray()
            for (i in 0 until files.length()) out += files.getJSONObject(i)
            page = json.optString("nextPageToken")
        } while (page.isNotEmpty())
        return out
    }

    /** The file's details, or null when it isn't there any more. */
    fun get(id: String, fields: String): JSONObject? {
        val reply = raw("GET", "$HOST/drive/v3/files/${encode(id)}?fields=${encode(fields)}")
        return if (reply.code == 404) null else json(reply)
    }

    fun createFolder(metadata: JSONObject): String =
        json(jsonBody("POST", "$HOST/drive/v3/files?fields=id", metadata)).getString("id")

    /** A small file, sent in one go with its details. */
    fun createSmall(metadata: JSONObject, content: ByteArray): String {
        val boundary = "lumora" + Wire.hex(DriveCrypto.randomBytes(12))
        val body = ByteArrayOutputStream().apply {
            write(("--$boundary\r\nContent-Type: application/json; charset=UTF-8\r\n\r\n$metadata\r\n" +
                "--$boundary\r\nContent-Type: application/octet-stream\r\n\r\n").toByteArray())
            write(content)
            write("\r\n--$boundary--".toByteArray())
        }.toByteArray()
        return json(raw("POST", "$HOST/upload/drive/v3/files?uploadType=multipart&fields=id",
            mapOf("Content-Type" to "multipart/related; boundary=$boundary"), body)).getString("id")
    }

    /** Replaces the content of a small file, in one go. */
    fun replaceSmall(id: String, content: ByteArray) {
        json(raw("PATCH", "$HOST/upload/drive/v3/files/${encode(id)}?uploadType=media&fields=id",
            mapOf("Content-Type" to "application/octet-stream"), content))
    }

    /** The file's bytes, all of them or from..to inclusive. */
    fun read(id: String, from: Long? = null, to: Long? = null): ByteArray {
        val range = if (from != null) mapOf("Range" to "bytes=$from-$to") else emptyMap()
        var failure: IOException? = null
        repeat(3) { attempt ->
            try {
                val reply = raw("GET", "$HOST/drive/v3/files/${encode(id)}?alt=media", range)
                if (reply.code !in 200..299) throw problem(reply)
                // A server that ignored the range would send the whole file.
                if (from != null && reply.code != 206 && reply.body.size.toLong() != to!! - from + 1) {
                    return reply.body.copyOfRange(from.toInt(), to.toInt() + 1)
                }
                return reply.body
            } catch (e: LocationDown) {
                throw e
            } catch (e: DriveError) {
                throw e
            } catch (e: IOException) {
                failure = e
                pause(2_000L * (attempt + 1))
            }
        }
        throw LocationDown(failure?.message ?: "Google Drive didn't answer")
    }

    /** Changes the file's details, such as its description or whether it is in Drive's bin. */
    fun update(id: String, changes: JSONObject) {
        json(jsonBody("PATCH", "$HOST/drive/v3/files/${encode(id)}?fields=id", changes))
    }

    /** Only used for a copy Lumora itself has just uploaded and found damaged. */
    fun delete(id: String) {
        val reply = raw("DELETE", "$HOST/drive/v3/files/${encode(id)}")
        if (reply.code !in 200..299 && reply.code != 404) throw problem(reply)
    }

    /** Opens a resumable upload of [length] bytes and returns its address. */
    fun startUpload(metadata: JSONObject, length: Long): String {
        val reply = raw("POST", "$HOST/upload/drive/v3/files?uploadType=resumable&fields=id,size,sha256Checksum",
            mapOf("Content-Type" to "application/json; charset=UTF-8", "X-Upload-Content-Type" to "application/octet-stream",
                "X-Upload-Content-Length" to length.toString()), metadata.toString().toByteArray())
        if (reply.code !in 200..299) throw problem(reply)
        return reply.header("Location") ?: throw IOException("Google Drive gave no upload address")
    }

    private fun state(reply: HttpReply): Upload = when (reply.code) {
        200, 201 -> Upload.Done(json(reply))
        308 -> Upload.At(reply.header("Range")?.substringAfterLast('-')?.toLongOrNull()?.plus(1) ?: 0L)
        404, 410 -> Upload.Expired
        else -> throw problem(reply)
    }

    /** Sends [count] bytes of [chunk] as the part of the file that starts at [from]. */
    fun putChunk(session: String, chunk: ByteArray, count: Int, from: Long, total: Long): Upload =
        state(raw("PUT", session, mapOf("Content-Range" to "bytes $from-${from + count - 1}/$total"), chunk, count))

    /** How much of an upload Drive has. */
    fun queryUpload(session: String, total: Long): Upload =
        state(raw("PUT", session, mapOf("Content-Range" to "bytes */$total"), ByteArray(0)))

    companion object {
        const val HOST = "https://www.googleapis.com"
    }
}
