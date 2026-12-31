package com.aman.lumora.backup

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WireTest {
    private val secret = ByteArray(32) { it.toByte() }
    private val salt = ByteArray(16) { (it * 3).toByte() }

    /** RFC 5869, test case 1 (first 32 bytes). */
    @Test
    fun hkdfMatchesTheStandard() {
        val out = Wire.hkdf(ByteArray(22) { 0x0b }, ByteArray(13) { it.toByte() }, ByteArray(10) { (0xf0 + it).toByte() })
        assertEquals("3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf", Wire.hex(out))
    }

    @Test
    fun aSealedMessageOpensOnlyAsItWasSent() {
        val body = Wire.seal(secret, salt, "req", "phone", "1", "head".toByteArray(), "payload".toByteArray())
        val (head, payload) = Wire.open(secret, salt, "req", "phone", "1", body)
        assertEquals("head", String(head))
        assertArrayEquals("payload".toByteArray(), payload)
        fun refused(open: () -> Unit) = assertTrue(runCatching(open).isFailure)
        refused { Wire.open(secret, salt, "res", "phone", "1", body) }
        refused { Wire.open(secret, salt, "req", "other", "1", body) }
        refused { Wire.open(secret, salt, "req", "phone", "2", body) }
        refused { Wire.open(ByteArray(32), salt, "req", "phone", "1", body) }
        refused { Wire.open(secret, salt, "req", "phone", "1", body.copyOf().also { it[0] = (it[0] + 1).toByte() }) }
    }

    @Test
    fun plainHttpOnlyAtHome() {
        listOf("http://192.168.1.5:8765", "http://10.0.0.2:8765", "http://172.20.1.1:8765", "https://backup.example.com")
            .forEach { assertTrue(it, Wire.allowedAddress(it)) }
        listOf("http://backup.example.com", "http://8.8.8.8", "http://172.32.0.1", "ftp://192.168.1.5", "http://192.168.1.5.evil.com",
            "http://user@192.168.1.5", "nonsense").forEach { assertFalse(it, Wire.allowedAddress(it)) }
    }

    @Test
    fun onlyPhotosAndVideosAreRestored() {
        val mimeOf = mapOf("jpg" to "image/jpeg", "mp4" to "video/mp4", "apk" to "application/vnd.android.package-archive")
        fun name(n: String, mime: String) = RestoreEngine.safeName(n, mime, mimeOf::get) { if (it == "video/mp4") "mp4" else "jpg" }.first
        assertEquals("a.jpg", name("a.jpg", "image/jpeg"))
        assertEquals("x.apk.jpg", name("x.apk", "application/vnd.android.package-archive"))
        assertEquals("b.jpg", name("../../b.jpg", "image/jpeg"))
        assertEquals("nomedia.jpg", name(".nomedia", "image/jpeg"))
        assertEquals("DCIM/Camera", RestoreEngine.safeFolder("../DCIM/./Camera/.."))
    }

    @Test
    fun aPairingCodeIsReadOrRefused() {
        val json = """{"l":"loc","n":"PC","c":"${java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(secret)}",""" +
            """"u":["http://192.168.1.5:8765","http://example.com"]}"""
        val code = PairingCode.parse("lumorabackup1:" + java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(json.toByteArray()))!!
        assertArrayEquals(secret, code.secret)
        assertEquals(listOf("http://192.168.1.5:8765"), code.endpoint.urls)
        assertNull(PairingCode.parse("https://example.com"))
    }
}
