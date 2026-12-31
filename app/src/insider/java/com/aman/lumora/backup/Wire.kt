// The wire format shared with server/wire.go; see there. Pure JVM, so it is unit tested.
package com.aman.lumora.backup

import java.nio.ByteBuffer
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

object Wire {
    const val HEADER_WHO = "X-Lumora-Device"
    const val HEADER_TIME = "X-Lumora-Time"
    const val HEADER_NONCE = "X-Lumora-Nonce"
    const val NONCE_SIZE = 16
    /** How much of a file goes in one request, far below what a tunnel accepts. */
    const val CHUNK = 4 * 1024 * 1024

    /** HKDF-SHA256 (RFC 5869) for up to 32 bytes. */
    fun hkdf(secret: ByteArray, salt: ByteArray, info: ByteArray, length: Int = 32): ByteArray {
        require(length in 1..32)
        fun hmac(key: ByteArray, vararg parts: ByteArray) = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(key, "HmacSHA256"))
            parts.forEach { update(it) }
            doFinal()
        }
        val prk = hmac(if (salt.isEmpty()) ByteArray(32) else salt, secret)
        return hmac(prk, info, byteArrayOf(1)).copyOf(length)
    }

    private fun cipher(mode: Int, secret: ByteArray, salt: ByteArray, direction: String, who: String, time: String): Cipher {
        val key = hkdf(secret, salt, "lumora1 $direction".toByteArray())
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            // A zero IV is safe here: the salt is random per message, so a key is used once.
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, ByteArray(12)))
            updateAAD("lumora1\n$direction\n$who\n$time\n${base64(salt)}".toByteArray())
        }
    }

    fun seal(secret: ByteArray, salt: ByteArray, direction: String, who: String, time: String,
             header: ByteArray, payload: ByteArray, payloadLength: Int = payload.size): ByteArray {
        val plain = ByteBuffer.allocate(4 + header.size + payloadLength)
        plain.putInt(header.size).put(header).put(payload, 0, payloadLength)
        return cipher(Cipher.ENCRYPT_MODE, secret, salt, direction, who, time).doFinal(plain.array())
    }

    /** Returns the header and the payload. Throws when the body wasn't sealed with this key for this message. */
    fun open(secret: ByteArray, salt: ByteArray, direction: String, who: String, time: String, body: ByteArray): Pair<ByteArray, ByteArray> {
        val plain = cipher(Cipher.DECRYPT_MODE, secret, salt, direction, who, time).doFinal(body)
        require(plain.size >= 4) { "Short message" }
        val length = ByteBuffer.wrap(plain).int
        require(length >= 0 && length <= plain.size - 4) { "Bad header length" }
        return plain.copyOfRange(4, 4 + length) to plain.copyOfRange(4 + length, plain.size)
    }

    fun base64(bytes: ByteArray): String = Base64.getEncoder().encodeToString(bytes)
    fun fromBase64(text: String): ByteArray = Base64.getDecoder().decode(text)
    fun fromBase64Url(text: String): ByteArray = Base64.getUrlDecoder().decode(text)
    fun hex(bytes: ByteArray): String = bytes.joinToString("") { "%02x".format(it) }
    fun sha256(bytes: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(bytes)

    /**
     * Plain http is only for the home network and USB, where the address is a private one typed as
     * numbers. Anything else has to be https.
     */
    fun allowedAddress(url: String): Boolean {
        val uri = runCatching { java.net.URI(url) }.getOrNull() ?: return false
        val host = uri.host ?: return false
        if (uri.userInfo != null) return false
        if (uri.scheme == "https") return true
        if (uri.scheme != "http") return false
        val parts = host.split('.').map { it.toIntOrNull() ?: return false }
        if (parts.size != 4 || parts.any { it !in 0..255 }) return false
        val (a, b) = parts
        return a == 10 || a == 127 || (a == 172 && b in 16..31) || (a == 192 && b == 168) || (a == 169 && b == 254)
    }
}
