package com.aman.lumora

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SealedThumbnailsTest {
    @get:Rule val folder = TemporaryFolder()

    /** Stands in for the Keystore: marks what it wraps so another "device" can't unwrap it. */
    private class Wrapper(private val mark: Byte) : KeyWrapper {
        override fun wrap(plain: ByteArray) = byteArrayOf(mark) + plain.map { (it + 1).toByte() }.toByteArray()
        override fun unwrap(wrapped: ByteArray): ByteArray {
            require(wrapped[0] == mark) { "wrong key" }
            return wrapped.drop(1).map { (it - 1).toByte() }.toByteArray()
        }
    }

    private val picture = "not really a picture, but long enough to look for".toByteArray()

    private fun store(mark: Byte = 1) =
        SealedThumbnails(File(folder.root, "thumbs"), File(folder.root, "thumbs.key"), Wrapper(mark))

    @Test fun savedEncryptedAndReadBack() {
        store().put("a", picture)
        val onDisk = File(folder.root, "thumbs/a").readBytes()
        assertFalse(String(onDisk, Charsets.ISO_8859_1).contains("not really a picture"))
        assertArrayEquals(picture, store().get("a"))
    }

    @Test fun anotherKeyReadsNothing() {
        store(1).put("a", picture)
        assertNull(store(2).get("a"))
    }

    @Test fun removingAndSweeping() {
        val thumbs = store()
        listOf("a", "b", "c").forEach { thumbs.put(it, picture) }
        thumbs.remove("a")
        thumbs.keepOnly(setOf("b"))
        assertFalse(thumbs.has("a"))
        assertTrue(thumbs.has("b"))
        assertFalse(thumbs.has("c"))
        thumbs.wipe()
        assertFalse(thumbs.has("b"))
    }
}
