// Talks to the Lumora Backup program on a PC (server/ in this repository).
package com.aman.lumora.backup

import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import java.security.SecureRandom

/** The PC answered and said no. [code] is the server's short reason, e.g. "approval" or "offline". */
class BackupRefused(val code: String, message: String) : IOException(message)

/** No address of this location answered. */
class BackupUnreachable(message: String) : IOException(message)

/** The PC no longer knows this phone: it was removed there, or the pairing code is used up. */
class BackupNotPaired : IOException("This PC doesn't know this phone any more. Pair it again.")

/** What a phone needs to reach one location. */
data class Endpoint(
    val location: String,
    val urls: List<String>,
    val accessId: String = "",
    val accessSecret: String = ""
)

/** The QR code on the PC's screen. */
data class PairingCode(val name: String, val secret: ByteArray, val endpoint: Endpoint) {
    companion object {
        private const val PREFIX = "lumorabackup1:"

        fun parse(text: String): PairingCode? = runCatching {
            val trimmed = text.trim()
            require(trimmed.startsWith(PREFIX))
            val json = JSONObject(String(Wire.fromBase64Url(trimmed.removePrefix(PREFIX)), Charsets.UTF_8))
            val urls = json.getJSONArray("u").let { a -> (0 until a.length()).map { a.getString(it) } }
                .filter(Wire::allowedAddress)
            val secret = Wire.fromBase64Url(json.getString("c"))
            require(secret.size == 32 && urls.isNotEmpty())
            PairingCode(json.getString("n"), secret, Endpoint(json.getString("l"), urls, json.optString("ai"), json.optString("as")))
        }.getOrNull()
    }
}

class Reply(val json: JSONObject, val payload: ByteArray)

class BackupClient(
    private val who: String,
    private val secret: ByteArray,
    private var endpoint: Endpoint,
    /** Looks for the PC on the networks the phone is on; replaced in tests. */
    private val discover: (String) -> List<String> = ::discoverOnNetworks
) {
    private val random = SecureRandom()
    /** The address that answered last, tried first. */
    var address: String? = null
        private set
    private var clockOffset = 0L

    /** Addresses the PC last reported for itself, to save for next time. */
    var knownUrls: List<String> = endpoint.urls
        private set

    /**
     * Finds an address that answers and returns the PC's description of the location. Home network
     * and USB addresses are tried before the public one, so a photo goes the short way when it can.
     */
    fun connect(): JSONObject {
        var failure: IOException? = null
        fun attempt(url: String): JSONObject? = try {
            val reply = send(url, "hello", JSONObject(), null, 0, connectTimeout = if (url.startsWith("https")) 10_000 else 2_000)
            address = url
            reply.json
        } catch (e: BackupNotPaired) {
            // A stranger on this address (or another PC) doesn't have our key: keep looking.
            failure = e
            null
        } catch (e: IOException) {
            if (failure !is BackupNotPaired) failure = e
            null
        }

        val (local, public) = (listOfNotNull(address) + endpoint.urls).distinct().partition { it.startsWith("http://") }
        val answer = local.firstNotNullOfOrNull(::attempt)
            ?: discover(endpoint.location).filter(Wire::allowedAddress).filterNot { it in local }.firstNotNullOfOrNull(::attempt)
            ?: public.firstNotNullOfOrNull(::attempt)
        if (answer == null) {
            (failure as? BackupNotPaired)?.let { throw it }
            throw BackupUnreachable("The PC didn't answer. Check that it is on, awake and on the same network" +
                if (public.isEmpty()) "." else ", or that your tunnel is running.")
        }
        check(answer.optString("location") == endpoint.location) { "That is a different location" }
        val urls = answer.optJSONArray("urls")?.let { a -> (0 until a.length()).map { a.getString(it) } }.orEmpty()
            .filter(Wire::allowedAddress)
        if (urls.isNotEmpty()) {
            // The one that just worked stays first, even if the PC doesn't know itself by it.
            knownUrls = (listOfNotNull(address?.takeIf { it.startsWith("http://") }) + urls).distinct()
            endpoint = endpoint.copy(urls = knownUrls)
        }
        return answer
    }

    fun call(op: String, args: JSONObject = JSONObject(), payload: ByteArray? = null, length: Int = payload?.size ?: 0): Reply {
        if (address == null) connect()
        return try {
            send(address!!, op, args, payload, length)
        } catch (e: BackupRefused) {
            throw e
        } catch (e: BackupNotPaired) {
            throw e
        } catch (e: IOException) {
            // The network changed under us (Wi-Fi to mobile, cable out): find the PC again, once.
            address = null
            connect()
            send(address!!, op, args, payload, length)
        }
    }

    /** The one-time pairing request, sealed with the secret from the QR code. */
    fun pair(phoneName: String): JSONObject {
        var failure: IOException = BackupUnreachable("The PC didn't answer. Join the same Wi-Fi as the PC and try again.")
        val tried = endpoint.urls + discover(endpoint.location).filter(Wire::allowedAddress)
        for (url in tried.distinct()) {
            try {
                return send(url, "pair", JSONObject().put("name", phoneName), null, 0, connectTimeout = 3_000).json
            } catch (e: BackupRefused) {
                throw e
            } catch (e: BackupNotPaired) {
                throw BackupRefused("used", "That code has expired or was already used. Make a new one on the PC.")
            } catch (e: IOException) {
                failure = BackupUnreachable("The PC didn't answer. Join the same Wi-Fi as the PC and try again.")
            }
        }
        throw failure
    }

    private fun send(url: String, op: String, args: JSONObject, payload: ByteArray?, length: Int,
                     connectTimeout: Int = 10_000, retryClock: Boolean = true): Reply {
        if (!Wire.allowedAddress(url)) throw IOException("Refusing to send to $url")
        val nonce = ByteArray(Wire.NONCE_SIZE).also(random::nextBytes)
        val time = (System.currentTimeMillis() + clockOffset).toString()
        val header = JSONObject(args.toString()).put("op", op).toString().toByteArray()
        val body = Wire.seal(secret, nonce, "req", who, time, header, payload ?: ByteArray(0), if (payload == null) 0 else length)

        val connection = URL(url.trimEnd('/') + "/v1/call").openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = connectTimeout
            // A commit re-reads the whole file on the PC, which takes a while for a long video.
            connection.readTimeout = if (op == "commit") 240_000 else 60_000
            connection.instanceFollowRedirects = false
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.setFixedLengthStreamingMode(body.size)
            connection.setRequestProperty("Content-Type", "application/octet-stream")
            connection.setRequestProperty(Wire.HEADER_WHO, who)
            connection.setRequestProperty(Wire.HEADER_TIME, time)
            connection.setRequestProperty(Wire.HEADER_NONCE, Wire.base64(nonce))
            if (url.startsWith("https") && endpoint.accessId.isNotBlank()) {
                connection.setRequestProperty("CF-Access-Client-Id", endpoint.accessId)
                connection.setRequestProperty("CF-Access-Client-Secret", endpoint.accessSecret)
            }
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status == 401) throw BackupNotPaired()
            if (status != 200) throw IOException("The PC answered with error $status")
            val serverNonce = connection.getHeaderField(Wire.HEADER_NONCE) ?: throw IOException("Not a Lumora Backup answer")
            val sealed = connection.inputStream.use { readAtMost(it, Wire.CHUNK + (2 shl 20)) }
            val (head, data) = try {
                Wire.open(secret, nonce + Wire.fromBase64(serverNonce), "res", who, time, sealed)
            } catch (e: Exception) {
                throw IOException("The answer didn't come from your PC")
            }
            val json = JSONObject(String(head, Charsets.UTF_8))
            val error = json.optString("error")
            if (error == "clock" && retryClock) {
                clockOffset = json.getLong("serverTime") - System.currentTimeMillis()
                return send(url, op, args, payload, length, connectTimeout, retryClock = false)
            }
            if (error.isNotEmpty()) throw BackupRefused(error, json.optString("message", error).replaceFirstChar { it.uppercase() })
            return Reply(json, data)
        } finally {
            connection.disconnect()
        }
    }

    private fun readAtMost(input: InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buffer = ByteArray(64 * 1024)
        while (true) {
            val count = input.read(buffer)
            if (count < 0) return out.toByteArray()
            out.write(buffer, 0, count)
            if (out.size() > limit) throw IOException("Answer too large")
        }
    }
}

private const val DISCOVER_PORT = 8765

/**
 * Asks on every network the phone is on, including a USB cable to the PC, where the location is.
 * The answer is only a hint: a sealed request still has to succeed there.
 */
fun discoverOnNetworks(location: String): List<String> = runCatching {
    DatagramSocket().use { socket ->
        socket.broadcast = true
        val ask = "LUMORA1?$location".toByteArray()
        val targets = NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback }
            .flatMap { it.interfaceAddresses }
            .mapNotNull { it.broadcast }
            .plus(InetAddress.getByName("255.255.255.255"))
            .distinct()
        targets.forEach { runCatching { socket.send(DatagramPacket(ask, ask.size, it, DISCOVER_PORT)) } }
        val found = mutableListOf<String>()
        val until = System.currentTimeMillis() + 900
        val buffer = ByteArray(256)
        while (true) {
            val left = (until - System.currentTimeMillis()).toInt()
            if (left <= 0) break
            socket.soTimeout = left
            val packet = DatagramPacket(buffer, buffer.size)
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                break
            }
            val text = String(packet.data, 0, packet.length)
            val port = text.removePrefix("LUMORA1!$location ").toIntOrNull() ?: continue
            val host = (packet.address as? Inet4Address)?.hostAddress ?: continue
            found += "http://$host:$port"
        }
        found.distinct()
    }
}.getOrDefault(emptyList())
