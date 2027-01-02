// How a Google Drive backup is sealed. Everything is encrypted on the phone: Google gets no photo, name, date or
// place, only how many files there are and how big. Pure JVM, so it is unit tested.
//
// A random 256-bit key seals the backup. It is kept in Drive wrapped: by the owner's passkey (see BackupPasskeys)
// and a recovery code, and in older backups by a passphrase (PBKDF2-SHA256). Any one of them opens it on a new
// phone. Each file has its own key (from a random salt) and is
// sealed in 1 MiB parts with AES-256-GCM; a part is bound to its position and to the file's length.
package com.aman.lumora.backup

import org.json.JSONObject
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

object DriveCrypto {
    const val ITERATIONS = 600_000
    const val PART = 1024 * 1024
    const val TAG = 16
    const val SALT = 16
    /** "LMD1" and the file's salt. */
    const val HEADER = 4 + SALT
    const val MIN_PASSPHRASE = 8
    private val MAGIC = "LMD1".toByteArray()
    private val random = SecureRandom()

    fun randomBytes(count: Int) = ByteArray(count).also(random::nextBytes)

    private fun aes(mode: Int, key: ByteArray, nonce: ByteArray, aad: String) =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(8 * TAG, nonce))
            updateAAD(aad.toByteArray())
        }

    /** nonce | sealed bytes, with a random nonce. */
    private fun sealSmall(key: ByteArray, plain: ByteArray, aad: String): ByteArray {
        val nonce = randomBytes(12)
        return nonce + aes(Cipher.ENCRYPT_MODE, key, nonce, aad).doFinal(plain)
    }

    private fun openSmall(key: ByteArray, sealed: ByteArray, aad: String): ByteArray =
        aes(Cipher.DECRYPT_MODE, key, sealed.copyOf(12), aad).doFinal(sealed.copyOfRange(12, sealed.size))

    private fun passphraseKey(passphrase: CharArray, salt: ByteArray, iterations: Int): ByteArray {
        val spec = PBEKeySpec(passphrase, salt, iterations, 256)
        try {
            return SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        } finally {
            spec.clearPassword()
        }
    }

    /** A new backup: what to keep in Drive, and the key it protects. */
    fun createVault(passphrase: CharArray, iterations: Int = ITERATIONS): Pair<JSONObject, ByteArray> {
        val id = Wire.hex(randomBytes(12))
        val salt = randomBytes(SALT)
        val key = randomBytes(32)
        val wrapped = sealSmall(passphraseKey(passphrase, salt, iterations), key, "lumora drive key 1|$id")
        val header = JSONObject().put("v", 1).put("id", id).put("kdf", "pbkdf2-sha256").put("iterations", iterations)
            .put("salt", Wire.base64(salt)).put("key", Wire.base64(wrapped))
        return header to key
    }

    /** A new backup with no way in yet: add a passkey and a recovery code before keeping it in Drive. */
    fun newVault(): Pair<JSONObject, ByteArray> =
        JSONObject().put("v", 2).put("id", Wire.hex(randomBytes(12))) to randomBytes(32)

    fun hasPasskey(header: JSONObject) = header.has("passkey")
    fun hasPassphrase(header: JSONObject) = header.has("kdf")

    private fun slotKey(slot: String, secret: ByteArray, salt: ByteArray) =
        Wire.hkdf(secret, salt, "lumora drive $slot 1".toByteArray())

    /** Another way in: [key] wrapped by [secret], which must be random and long (not something typed from memory). */
    private fun lock(header: JSONObject, slot: String, secret: ByteArray, key: ByteArray): JSONObject {
        val salt = randomBytes(SALT)
        val wrapped = sealSmall(slotKey(slot, secret, salt), key, "lumora drive key $slot|${header.getString("id")}")
        return JSONObject().put("salt", Wire.base64(salt)).put("key", Wire.base64(wrapped)).also { header.put(slot, it) }
    }

    private fun unlock(header: JSONObject, slot: String, secret: ByteArray): ByteArray? {
        val json = header.optJSONObject(slot) ?: return null
        return try {
            openSmall(slotKey(slot, secret, Wire.fromBase64(json.getString("salt"))), Wire.fromBase64(json.getString("key")),
                "lumora drive key $slot|${header.getString("id")}")
        } catch (e: javax.crypto.AEADBadTagException) {
            null
        }
    }

    /** [prfSalt] is what the passkey was asked with, needed to get the same secret again. */
    fun addPasskey(header: JSONObject, key: ByteArray, made: PasskeyMade, prfSalt: ByteArray) {
        lock(header, "passkey", made.secret, key).put("site", PASSKEY_SITE).put("credential", made.credentialId)
            .put("prfSalt", Wire.base64(prfSalt))
    }

    fun openPasskey(header: JSONObject, secret: ByteArray): ByteArray? = unlock(header, "passkey", secret)

    // Crockford's base 32: no I, L, O or U, so a hand-written code can't be misread.
    private const val CODE = "0123456789ABCDEFGHJKMNPQRSTVWXYZ"

    /** 120 random bits as XXXX-XXXX-XXXX-XXXX-XXXX-XXXX. */
    fun recoveryCode(): String = randomBytes(24).map { CODE[it.toInt() and 31] }.joinToString("").chunked(4).joinToString("-")

    fun normalizeCode(typed: String): String = typed.uppercase().replace('O', '0').replace('I', '1').replace('L', '1')
        .filter { it in CODE }

    fun addRecovery(header: JSONObject, key: ByteArray, code: String) {
        lock(header, "recovery", normalizeCode(code).toByteArray(), key)
    }

    fun openRecovery(header: JSONObject, typed: String): ByteArray? = unlock(header, "recovery", normalizeCode(typed).toByteArray())

    /** The backup's key, or null when the passphrase is wrong. */
    fun openVault(header: JSONObject, passphrase: CharArray): ByteArray? {
        if (!hasPassphrase(header) && hasPasskey(header)) return null
        if (header.optInt("v") != 1 || header.optString("kdf") != "pbkdf2-sha256") {
            throw IOException("This backup was made by a newer Lumora")
        }
        val iterations = header.getInt("iterations")
        if (iterations !in 1_000..10_000_000) throw IOException("This backup's settings are damaged")
        val kek = passphraseKey(passphrase, Wire.fromBase64(header.getString("salt")), iterations)
        return try {
            openSmall(kek, Wire.fromBase64(header.getString("key")), "lumora drive key 1|${header.getString("id")}")
        } catch (e: javax.crypto.AEADBadTagException) {
            null
        }
    }

    /** What a file is called in Drive. Keyed, so the name doesn't show whether you have a particular file. */
    fun objectName(key: ByteArray, sha: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(Wire.hkdf(key, ByteArray(0), "lumora drive names".toByteArray()), "HmacSHA256"))
        return Wire.hex(mac.doFinal(sha.toByteArray())) + ".lmr"
    }

    private fun metaKey(key: ByteArray) = Wire.hkdf(key, ByteArray(0), "lumora drive meta".toByteArray())

    /** The details kept beside a file, bound to its name so they can't be moved to another. */
    fun sealMeta(key: ByteArray, name: String, json: JSONObject): String =
        Wire.base64(sealSmall(metaKey(key), json.toString().toByteArray(), "lumora drive meta 1|$name"))

    fun openMeta(key: ByteArray, name: String, text: String): JSONObject =
        JSONObject(String(openSmall(metaKey(key), Wire.fromBase64(text), "lumora drive meta 1|$name"), Charsets.UTF_8))

    private fun parts(length: Long): Long = if (length == 0L) 1 else (length + PART - 1) / PART

    /** How big a file of [length] bytes is in Drive. */
    fun sealedLength(length: Long): Long = HEADER + length + parts(length) * TAG

    private fun fileKey(key: ByteArray, salt: ByteArray) = Wire.hkdf(key, salt, "lumora drive file".toByteArray())

    // A file key is used for one file only, so the part number is a safe nonce.
    private fun part(mode: Int, fileKey: ByteArray, index: Long, length: Long, data: ByteArray, count: Int): ByteArray {
        val nonce = ByteBuffer.allocate(12).putInt(0).putLong(index).array()
        val last = index == parts(length) - 1
        return aes(mode, fileKey, nonce, "lumora drive part 1|$length|$index|$last").doFinal(data, 0, count)
    }

    /**
     * The sealed form of a file, read as it is made. The same [salt] gives the same bytes again, which is what lets a
     * half-finished upload carry on. Also works out the SHA-256 of what it read, see [plainSha].
     */
    class Sealing(key: ByteArray, private val salt: ByteArray, private val length: Long, private val plain: InputStream) : InputStream() {
        private val fileKey = fileKey(key, salt)
        private val digest = MessageDigest.getInstance("SHA-256")
        private val buffer = ByteArray(PART)
        private var ready = MAGIC + salt
        private var at = 0
        private var next = 0L
        private var finished: String? = null

        /** Known once everything has been read. */
        fun plainSha(): String? = finished

        private fun fill(): Boolean {
            if (next >= parts(length)) return false
            val want = minOf(PART.toLong(), length - next * PART).toInt()
            var count = 0
            while (count < want) {
                val read = try {
                    plain.read(buffer, count, want - count)
                } catch (e: IOException) {
                    throw UnreadableFile()
                }
                if (read < 0) throw DamagedUpload() // the file got shorter
                count += read
            }
            digest.update(buffer, 0, count)
            ready = part(Cipher.ENCRYPT_MODE, fileKey, next, length, buffer, count)
            at = 0
            next++
            if (next == parts(length)) finished = Wire.hex(digest.digest())
            return true
        }

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) <= 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (at == ready.size && !fill()) return -1
            val count = minOf(len, ready.size - at)
            System.arraycopy(ready, at, b, off, count)
            at += count
            return count
        }

        override fun close() = plain.close()
    }

    /**
     * Opens a sealed file part by part. [fetch] returns the bytes from..to (inclusive) of the sealed file.
     * [size] is the file's own length, from its sealed details.
     */
    fun open(key: ByteArray, size: Long, fetch: (Long, Long) -> ByteArray, write: (ByteArray) -> Unit, keepGoing: () -> Unit) {
        val header = fetch(0, HEADER - 1L)
        if (header.size != HEADER || !header.copyOf(4).contentEquals(MAGIC)) throw IOException("The file in Drive is damaged")
        val fileKey = fileKey(key, header.copyOfRange(4, HEADER))
        val total = parts(size)
        var index = 0L
        while (index < total) {
            keepGoing()
            val take = minOf(PARTS_PER_REQUEST.toLong(), total - index)
            val from = HEADER + index * (PART + TAG)
            val to = minOf(from + take * (PART + TAG), sealedLength(size)) - 1
            val sealed = fetch(from, to)
            if (sealed.size.toLong() != to - from + 1) throw IOException("The file in Drive is damaged")
            var at = 0
            repeat(take.toInt()) {
                val count = minOf(PART + TAG, sealed.size - at)
                val plain = try {
                    part(Cipher.DECRYPT_MODE, fileKey, index, size, sealed.copyOfRange(at, at + count), count)
                } catch (e: java.security.GeneralSecurityException) {
                    throw IOException("The file in Drive is damaged")
                }
                write(plain)
                at += count
                index++
            }
        }
    }

    private const val PARTS_PER_REQUEST = 4
}
