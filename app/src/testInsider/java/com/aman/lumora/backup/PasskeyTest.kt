package com.aman.lumora.backup

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Base64

class PasskeyTest {
    private val secret = ByteArray(32) { (it * 7).toByte() }
    private val made = PasskeyMade("cred-1", secret)

    @Test
    fun aPasskeyOrTheRecoveryCodeOpensANewBackup() {
        val (header, key) = DriveCrypto.newVault()
        val code = DriveCrypto.recoveryCode()
        DriveCrypto.addPasskey(header, key, made, ByteArray(32))
        DriveCrypto.addRecovery(header, key, code)
        val kept = JSONObject(header.toString())
        assertArrayEquals(key, DriveCrypto.openPasskey(kept, secret))
        assertNull(DriveCrypto.openPasskey(kept, ByteArray(32)))
        assertArrayEquals(key, DriveCrypto.openRecovery(kept, code))
        // As copied from paper: small letters, no dashes, O for 0.
        assertArrayEquals(key, DriveCrypto.openRecovery(kept, code.lowercase().replace("-", " ").replace('0', 'o')))
        assertNull(DriveCrypto.openRecovery(kept, DriveCrypto.recoveryCode()))
        // There is no passphrase to try.
        assertNull(DriveCrypto.openVault(kept, "anything at all".toCharArray()))
        assertFalse(code in header.toString())
    }

    @Test
    fun aRecoveryCodeIs24ClearCharacters() {
        val code = DriveCrypto.recoveryCode()
        assertTrue(code, Regex("([0-9A-HJKMNP-TV-Z]{4}-){5}[0-9A-HJKMNP-TV-Z]{4}").matches(code))
        assertNotEquals(code, DriveCrypto.recoveryCode())
    }

    @Test
    fun aPassphraseBackupTakesAPasskeyWithoutLosingThePassphraseOrItsFiles() {
        val drive = PretendDrive()
        val api = DriveApi(pretendTokens, drive) { }
        val (header, key) = DriveCrypto.createVault("correct horse".toCharArray(), 2_000)
        val id = DriveVault.create(api, header)
        val sessions = MemorySessions()
        val data = "a photo".toByteArray()
        val sha = Wire.hex(java.security.MessageDigest.getInstance("SHA-256").digest(data))
        DriveTarget(api, id, key, "owner@example.com", sessions).also { it.connect() }
            .send(sha, data.size.toLong(), JSONObject().put("name", "a.jpg"), { data.inputStream().apply { skip(it) } }, { })
        val files = drive.files.size

        val folder = DriveVault.read(api, id)!!
        val next = JSONObject(folder.header.toString())
        val code = DriveCrypto.recoveryCode()
        DriveCrypto.addPasskey(next, key, made, ByteArray(32))
        DriveCrypto.addRecovery(next, key, code)
        DriveVault.save(api, folder, next)

        val found = DriveVault.find(api).single().header
        assertArrayEquals(key, DriveCrypto.openPasskey(found, secret))
        assertArrayEquals(key, DriveCrypto.openRecovery(found, code))
        assertArrayEquals(key, DriveCrypto.openVault(found, "correct horse".toCharArray()))
        assertEquals(files, drive.files.size)
    }

    @Test
    fun requestsAskForTheSecretAndAnswersAreRead() {
        val salt = ByteArray(32) { 1 }
        val create = JSONObject(PasskeyJson.create(ByteArray(32), "Lumora backup", salt, ByteArray(32)))
        assertEquals("lumora.noctan.dev", create.getJSONObject("rp").getString("id"))
        val asked = create.getJSONObject("extensions").getJSONObject("prf").getJSONObject("eval").getString("first")
        assertArrayEquals(salt, Base64.getUrlDecoder().decode(asked))
        val use = JSONObject(PasskeyJson.use("cred-1", salt, ByteArray(32)))
        assertEquals("cred-1", use.getJSONArray("allowCredentials").getJSONObject(0).getString("id"))

        val first = Base64.getUrlEncoder().withoutPadding().encodeToString(secret)
        val answer = """{"id":"cred-1","clientExtensionResults":{"prf":{"enabled":true,"results":{"first":"$first"}}}}"""
        assertEquals("cred-1", PasskeyJson.credentialId(answer))
        assertArrayEquals(secret, PasskeyJson.secret(answer))
        assertTrue(PasskeyJson.canGiveSecret(answer))
        for (none in listOf("""{"id":"x"}""", """{"id":"x","clientExtensionResults":{}}""",
            """{"id":"x","clientExtensionResults":{"prf":{"results":{"first":"c2hvcnQ"}}}}""")) {
            assertNull(PasskeyJson.secret(none))
            assertFalse(PasskeyJson.canGiveSecret(none))
        }
    }
}
