package com.aman.lumora

import java.io.File
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Small pictures saved encrypted, so a tile can load without reading its whole file again.
 *
 * One random key encrypts them all. It is itself kept wrapped by [wrapper] (the Android Keystore
 * in the app), so it is unwrapped once rather than once per tile, which is what makes this fast.
 * No plain picture is ever written. Losing the key only means the pictures are made again.
 */
class SealedThumbnails(private val dir: File, private val keyFile: File, private val wrapper: KeyWrapper) {
    @Volatile private var session: KeyWrapper? = null

    fun has(name: String) = File(dir, name).isFile

    fun get(name: String): ByteArray? {
        val file = File(dir, name)
        if (!file.isFile) return null
        return runCatching { SecureMediaFormat.decryptBytes(file, session()) }.getOrElse { file.delete(); null }
    }

    fun put(name: String, bytes: ByteArray) {
        runCatching {
            val sealed = SecureMediaFormat.encryptBytes(bytes, session())
            dir.mkdirs()
            val part = File.createTempFile("tile", PART, dir)
            try {
                part.writeBytes(sealed)
                part.renameTo(File(dir, name))
            } finally {
                part.delete()
            }
        }
    }

    fun remove(name: String) { File(dir, name).delete() }

    /** Drops every picture not in [names]. */
    fun keepOnly(names: Set<String>) {
        dir.listFiles()?.filter { it.name !in names && !it.name.endsWith(PART) }?.forEach { it.delete() }
    }

    fun wipe() { dir.deleteRecursively() }

    /** Lets go of the unwrapped key; the next use asks [wrapper] again. */
    fun forgetKey() { session = null }

    private fun session(): KeyWrapper = session ?: synchronized(LOCK) {
        session ?: run {
            val saved = if (keyFile.isFile) runCatching { wrapper.unwrap(keyFile.readBytes()) }.getOrNull() else null
            val key = saved ?: ByteArray(32).also { fresh ->
                SecureRandom().nextBytes(fresh)
                // Pictures made under another key can't be read any more.
                dir.deleteRecursively()
                keyFile.parentFile?.mkdirs()
                keyFile.writeBytes(wrapper.wrap(fresh))
            }
            SoftwareKeyWrapper(key).also { session = it }
        }
    }

    /** AES-256-GCM in memory, under a key that is already unwrapped. */
    private class SoftwareKeyWrapper(key: ByteArray) : KeyWrapper {
        private val spec = SecretKeySpec(key, "AES")

        override fun wrap(plain: ByteArray): ByteArray {
            val iv = ByteArray(12).also { SecureRandom().nextBytes(it) }
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, iv))
            return iv + cipher.doFinal(plain)
        }

        override fun unwrap(wrapped: ByteArray): ByteArray {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, spec, GCMParameterSpec(128, wrapped, 0, 12))
            return cipher.doFinal(wrapped, 12, wrapped.size - 12)
        }
    }

    private companion object {
        const val PART = ".part"
        /** Two screens can hold their own instance over the same files. */
        val LOCK = Any()
    }
}
