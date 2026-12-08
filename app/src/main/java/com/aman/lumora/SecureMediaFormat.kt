package com.aman.lumora

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Wraps and unwraps small secrets such as per-file keys. On Android this is backed by the Keystore. */
interface KeyWrapper {
    fun wrap(plain: ByteArray): ByteArray
    fun unwrap(wrapped: ByteArray): ByteArray
}

/**
 * Lumora's encrypted media format, version 2.
 *
 * Every file gets its own random 256-bit data key, which is wrapped by a [KeyWrapper]
 * (the Android Keystore in the app) and stored in the header. The body is split into
 * 64 KiB segments, each sealed with AES-256-GCM under a nonce made of a random prefix,
 * the segment index and a final-segment flag. The header is bound to every segment as
 * associated data. This gives streaming encryption, random access for video playback,
 * and detection of tampering, reordering and truncation, without ever writing plaintext
 * to disk.
 *
 * Header: magic "LMR2" | version (1) | segment size (4) | nonce prefix (7) | wrapped key length (2) | wrapped key
 */
object SecureMediaFormat {
    private val MAGIC = byteArrayOf('L'.code.toByte(), 'M'.code.toByte(), 'R'.code.toByte(), '2'.code.toByte())
    private const val VERSION: Byte = 2
    const val SEGMENT_SIZE = 64 * 1024
    const val TAG_BYTES = 16
    private const val NONCE_PREFIX_BYTES = 7
    private const val KEY_BYTES = 32
    private val random = SecureRandom()

    data class EncryptResult(val plainLength: Long, val sha256: String)

    /** True when [file] starts with the version 2 header. Older Lumora files return false. */
    fun isCurrentFormat(file: File): Boolean = file.isFile && file.length() >= 4 && file.inputStream().use { input ->
        val head = ByteArray(4)
        input.read(head) == 4 && head.contentEquals(MAGIC)
    }

    /** Encrypts [input] into [output], returning the plaintext length and SHA-256 for later verification. */
    fun encrypt(input: InputStream, output: OutputStream, wrapper: KeyWrapper): EncryptResult {
        val dataKey = ByteArray(KEY_BYTES).also(random::nextBytes)
        try {
            val noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also(random::nextBytes)
            val wrapped = wrapper.wrap(dataKey)
            require(wrapped.size <= 0xFFFF) { "Wrapped key is too large" }
            val header = ByteBuffer.allocate(4 + 1 + 4 + NONCE_PREFIX_BYTES + 2 + wrapped.size)
                .put(MAGIC).put(VERSION).putInt(SEGMENT_SIZE).put(noncePrefix)
                .putShort(wrapped.size.toShort()).put(wrapped).array()
            output.write(header)

            val keySpec = SecretKeySpec(dataKey, "AES")
            val digest = MessageDigest.getInstance("SHA-256")
            var total = 0L
            var index = 0
            var current = readChunk(input)
            while (true) {
                val next = if (current.size < SEGMENT_SIZE) ByteArray(0) else readChunk(input)
                val isFinal = next.isEmpty()
                digest.update(current)
                total += current.size
                output.write(seal(keySpec, noncePrefix, index, isFinal, header, current))
                if (isFinal) break
                current = next
                index++
                check(index >= 0) { "File is too large" }
            }
            output.flush()
            return EncryptResult(total, digest.digest().toHex())
        } finally {
            dataKey.fill(0)
        }
    }

    fun encryptBytes(plain: ByteArray, wrapper: KeyWrapper): ByteArray =
        ByteArrayOutputStream().also { encrypt(plain.inputStream(), it, wrapper) }.toByteArray()

    fun decryptBytes(file: File, wrapper: KeyWrapper, maxBytes: Long = 256L * 1024 * 1024): ByteArray =
        Reader(file, wrapper).use { reader ->
            require(reader.plainLength <= maxBytes) { "Item is too large to open in memory" }
            val out = ByteArrayOutputStream(reader.plainLength.toInt())
            for (i in 0 until reader.segmentCount) out.write(reader.segment(i))
            out.toByteArray()
        }

    /** Decrypts the whole file and returns its SHA-256. Throws if any segment fails authentication. */
    fun sha256Of(file: File, wrapper: KeyWrapper): Pair<Long, String> = Reader(file, wrapper).use { reader ->
        val digest = MessageDigest.getInstance("SHA-256")
        for (i in 0 until reader.segmentCount) digest.update(reader.segment(i))
        reader.plainLength to digest.digest().toHex()
    }

    /** Random-access reader over one encrypted file. Holds the unwrapped key only until [close]. */
    class Reader(file: File, wrapper: KeyWrapper) : Closeable {
        private val raf = RandomAccessFile(file, "r")
        private val header: ByteArray
        private val noncePrefix: ByteArray
        private val keyBytes: ByteArray
        private val keySpec: SecretKeySpec
        private val headerLength: Int
        private val segmentSize: Int
        val segmentCount: Int
        val plainLength: Long
        private var cachedIndex = -1
        private var cachedSegment = ByteArray(0)

        init {
            try {
                val fixed = ByteArray(4 + 1 + 4 + NONCE_PREFIX_BYTES + 2)
                raf.readFully(fixed)
                val buffer = ByteBuffer.wrap(fixed)
                val magic = ByteArray(4).also { buffer.get(it) }
                require(magic.contentEquals(MAGIC)) { "Not a Lumora v2 file" }
                require(buffer.get() == VERSION) { "Unsupported Lumora file version" }
                segmentSize = buffer.int
                require(segmentSize in 1024..(16 * 1024 * 1024)) { "Invalid segment size" }
                noncePrefix = ByteArray(NONCE_PREFIX_BYTES).also { buffer.get(it) }
                val wrappedLength = buffer.short.toInt() and 0xFFFF
                val wrapped = ByteArray(wrappedLength).also { raf.readFully(it) }
                header = fixed + wrapped
                headerLength = header.size
                keyBytes = wrapper.unwrap(wrapped)
                keySpec = SecretKeySpec(keyBytes, "AES")
                val body = raf.length() - headerLength
                require(body >= TAG_BYTES) { "Encrypted file is truncated" }
                val sealedSegment = segmentSize.toLong() + TAG_BYTES
                val count = (body + sealedSegment - 1) / sealedSegment
                require(count <= Int.MAX_VALUE) { "File is too large" }
                val lastSealed = body - (count - 1) * sealedSegment
                require(lastSealed >= TAG_BYTES) { "Encrypted file is truncated" }
                segmentCount = count.toInt()
                plainLength = body - count * TAG_BYTES
            } catch (error: Throwable) {
                raf.close()
                throw error
            }
        }

        /** Decrypts segment [index]. Throws javax.crypto.AEADBadTagException if it was altered. */
        @Synchronized
        fun segment(index: Int): ByteArray {
            require(index in 0 until segmentCount) { "Segment out of range" }
            if (index == cachedIndex) return cachedSegment
            val sealedSegment = segmentSize.toLong() + TAG_BYTES
            val offset = headerLength + index * sealedSegment
            val length = minOf(sealedSegment, raf.length() - offset).toInt()
            val sealed = ByteArray(length)
            raf.seek(offset)
            raf.readFully(sealed)
            val plain = open(keySpec, noncePrefix, index, index == segmentCount - 1, header, sealed)
            cachedIndex = index
            cachedSegment = plain
            return plain
        }

        /** Reads up to [size] plaintext bytes at [position]; returns -1 at end of file. */
        @Synchronized
        fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= plainLength) return -1
            if (size <= 0) return 0
            var copied = 0
            var cursor = position
            while (copied < size && cursor < plainLength) {
                val index = (cursor / segmentSize).toInt()
                val within = (cursor % segmentSize).toInt()
                val plain = segment(index)
                val count = minOf(size - copied, plain.size - within)
                if (count <= 0) break
                System.arraycopy(plain, within, buffer, offset + copied, count)
                copied += count
                cursor += count
            }
            return copied
        }

        @Synchronized
        override fun close() {
            keyBytes.fill(0)
            cachedSegment.fill(0)
            cachedIndex = -1
            raf.close()
        }
    }

    private fun readChunk(input: InputStream): ByteArray {
        val buffer = ByteArray(SEGMENT_SIZE)
        var filled = 0
        while (filled < SEGMENT_SIZE) {
            val read = input.read(buffer, filled, SEGMENT_SIZE - filled)
            if (read < 0) break
            filled += read
        }
        return if (filled == SEGMENT_SIZE) buffer else buffer.copyOf(filled)
    }

    private fun nonce(prefix: ByteArray, index: Int, isFinal: Boolean): ByteArray =
        ByteBuffer.allocate(12).put(prefix).putInt(index).put(if (isFinal) 1 else 0).array()

    private fun seal(key: SecretKeySpec, prefix: ByteArray, index: Int, isFinal: Boolean, aad: ByteArray, plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, index, isFinal)))
        cipher.updateAAD(aad)
        return cipher.doFinal(plain)
    }

    private fun open(key: SecretKeySpec, prefix: ByteArray, index: Int, isFinal: Boolean, aad: ByteArray, sealed: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, nonce(prefix, index, isFinal)))
        cipher.updateAAD(aad)
        return cipher.doFinal(sealed)
    }
}

internal fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
