package com.aman.lumora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

class SecureMediaFormatTest {
    /** Stand-in for the Android Keystore wrapper. */
    private class TestWrapper : KeyWrapper {
        private val key = SecretKeySpec(ByteArray(32).also { SecureRandom().nextBytes(it) }, "AES")
        override fun wrap(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(plain)
        }
        override fun unwrap(wrapped: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, wrapped.copyOfRange(0, 12)))
            return cipher.doFinal(wrapped.copyOfRange(12, wrapped.size))
        }
    }

    private val wrapper = TestWrapper()
    private val seg = SecureMediaFormat.SEGMENT_SIZE

    private fun encryptToFile(plain: ByteArray): Pair<File, SecureMediaFormat.EncryptResult> {
        val file = File.createTempFile("lumora", ".lumora").apply { deleteOnExit() }
        val result = file.outputStream().use { SecureMediaFormat.encrypt(plain.inputStream(), it, wrapper) }
        return file to result
    }

    private fun sha(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes).toHex()

    @Test
    fun roundTripsEverySizeAroundSegmentBoundaries() {
        for (size in listOf(0, 1, seg - 1, seg, seg + 1, 3 * seg, 3 * seg + 5)) {
            val plain = ByteArray(size).also { SecureRandom().nextBytes(it) }
            val (file, result) = encryptToFile(plain)
            assertTrue(SecureMediaFormat.isCurrentFormat(file))
            assertEquals(size.toLong(), result.plainLength)
            assertEquals(sha(plain), result.sha256)
            assertArrayEquals("size $size", plain, SecureMediaFormat.decryptBytes(file, wrapper))
            assertEquals(size.toLong() to sha(plain), SecureMediaFormat.sha256Of(file, wrapper))
        }
    }

    @Test
    fun randomAccessReadsMatchPlaintext() {
        val plain = ByteArray(2 * seg + 777).also { SecureRandom().nextBytes(it) }
        val (file, _) = encryptToFile(plain)
        SecureMediaFormat.Reader(file, wrapper).use { reader ->
            assertEquals(plain.size.toLong(), reader.plainLength)
            for (position in listOf(0L, 5L, seg - 3L, seg.toLong(), 2L * seg + 700)) {
                val buffer = ByteArray(100)
                val read = reader.readAt(position, buffer, 0, buffer.size)
                val expected = minOf(100, plain.size - position.toInt())
                assertEquals(expected, read)
                assertArrayEquals(plain.copyOfRange(position.toInt(), position.toInt() + read), buffer.copyOf(read))
            }
            assertEquals(-1, reader.readAt(plain.size.toLong(), ByteArray(10), 0, 10))
        }
    }

    @Test
    fun detectsTamperedBytes() {
        val (file, _) = encryptToFile(ByteArray(seg + 10) { it.toByte() })
        RandomAccessFile(file, "rw").use { raf ->
            raf.seek(raf.length() - 20)
            val b = raf.read()
            raf.seek(raf.length() - 20)
            raf.write(b xor 0x01)
        }
        try {
            SecureMediaFormat.decryptBytes(file, wrapper)
            fail("Tampered file decrypted")
        } catch (_: Exception) {
        }
    }

    @Test
    fun detectsTruncationAtSegmentBoundary() {
        val (file, _) = encryptToFile(ByteArray(3 * seg) { (it % 251).toByte() })
        RandomAccessFile(file, "rw").use { raf -> raf.setLength(raf.length() - (seg + SecureMediaFormat.TAG_BYTES)) }
        try {
            SecureMediaFormat.decryptBytes(file, wrapper)
            fail("Truncated file decrypted")
        } catch (_: Exception) {
        }
    }

    @Test
    fun legacyFilesAreNotMistakenForCurrentFormat() {
        val file = File.createTempFile("legacy", ".lumora").apply { deleteOnExit(); writeBytes(ByteArray(40) { 7 }) }
        assertFalse(SecureMediaFormat.isCurrentFormat(file))
    }
}
