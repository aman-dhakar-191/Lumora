package com.aman.lumora.backup

import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.Random

class DriveTest {
    private val drive = PretendDrive()
    private val api = DriveApi(pretendTokens, drive) { }
    private val sessions = MemorySessions()
    private val key = ByteArray(32) { (it * 5).toByte() }
    private val folder = DriveVault.create(api, JSONObject().put("v", 1))

    private fun target() = DriveTarget(api, folder, key, "owner@example.com", sessions).also { it.connect() }

    private fun bytes(size: Int, seed: Long = 1) = ByteArray(size).also { Random(seed).nextBytes(it) }
    private fun sha(data: ByteArray) = Wire.hex(MessageDigest.getInstance("SHA-256").digest(data))
    private fun meta(name: String) = JSONObject().put("name", name).put("path", "DCIM/Camera")

    private fun send(target: BackupTarget, data: ByteArray, name: String = "a.jpg") =
        target.send(sha(data), data.size.toLong(), meta(name), { data.inputStream().apply { skip(it) } }, { })

    private fun fetch(target: BackupTarget, data: ByteArray): ByteArray {
        val file = target.list { }.single { it.sha == sha(data) }
        return ByteArrayOutputStream().also { target.download(file, it) { } }.toByteArray()
    }

    private fun stored() = drive.files.values.filter { it.name.endsWith(".lmr") }

    @Test
    fun theRightPassphraseOpensTheBackupAndAWrongOneDoesnt() {
        val (header, made) = DriveCrypto.createVault("correct horse".toCharArray(), 2_000)
        assertArrayEquals(made, DriveCrypto.openVault(header, "correct horse".toCharArray()))
        assertNull(DriveCrypto.openVault(header, "correct horsf".toCharArray()))
    }

    @Test
    fun aBackupMadeOnOnePhoneIsFoundByAnother() {
        val (header, made) = DriveCrypto.createVault("correct horse".toCharArray(), 2_000)
        val fresh = PretendDrive()
        val other = DriveApi(pretendTokens, fresh) { }
        val id = DriveVault.create(other, header)
        val found = DriveVault.find(other).single()
        assertEquals(id, found.id)
        assertArrayEquals(made, DriveCrypto.openVault(found.header, "correct horse".toCharArray()))
    }

    @Test
    fun filesOfEverySizeComeBackAsTheyWere() {
        val part = DriveCrypto.PART
        for (size in listOf(0, 1, part - 1, part, part + 1, 5 * part + 7, 9 * part)) {
            val data = bytes(size, size.toLong())
            send(target(), data, "$size.jpg")
            assertArrayEquals("size $size", data, fetch(target(), data))
            val kept = stored().last().content
            assertEquals(DriveCrypto.sealedLength(size.toLong()), kept.size.toLong())
        }
    }

    @Test
    fun driveSeesNeitherNamesNorBytes() {
        val data = "a secret picture".toByteArray()
        send(target(), data, "Goa.jpg")
        val file = stored().single()
        assertTrue("Goa" !in file.name && sha(data) !in file.name)
        assertTrue("Goa" !in file.description)
        assertTrue(!String(file.content, Charsets.ISO_8859_1).contains("secret picture"))
    }

    @Test
    fun theSameFileIsKeptOnce() {
        val data = bytes(1000)
        send(target(), data)
        assertEquals(setOf(sha(data)), target().have(listOf(sha(data), sha(bytes(1000, 2)))))
        assertEquals(1, stored().size)
    }

    @Test
    fun aDamagedFileIsNoticed() {
        val data = bytes(100_000)
        send(target(), data)
        stored().single().content[5_000] = (stored().single().content[5_000] + 1).toByte()
        assertTrue(runCatching { fetch(target(), data) }.exceptionOrNull() is IOException)
        // Cut short, too.
        stored().single().content = stored().single().content.copyOf(50_000)
        assertTrue(runCatching { fetch(target(), data) }.exceptionOrNull() is IOException)
    }

    @Test
    fun aDroppedConnectionCarriesOn() {
        val data = bytes(9 * 1024 * 1024 + 3)
        var puts = 0
        drive.before = { method, url -> if (method == "PUT" && "upload_id" in url && ++puts == 2) throw IOException("gone") }
        send(target(), data)
        assertArrayEquals(data, fetch(target(), data))
        assertEquals(1, stored().size)
    }

    @Test
    fun anUploadStoppedHalfWayCarriesOnNextTime() {
        val data = bytes(9 * 1024 * 1024 + 3)
        var puts = 0
        drive.before = { method, url -> if (method == "PUT" && "upload_id" in url && ++puts > 1) throw LocationDown("unplugged") }
        assertTrue(runCatching { send(target(), data) }.exceptionOrNull() is LocationDown)
        assertNotNull(sessions.get(sha(data)))
        drive.before = { _, _ -> }
        drive.calls.clear()
        send(target(), data)
        // No second session was opened.
        assertEquals(0, drive.calls.count { it == "POST /upload/drive/v3/files" })
        assertNull(sessions.get(sha(data)))
        assertArrayEquals(data, fetch(target(), data))
    }

    @Test
    fun aFileThatChangedWhileBeingSentNeverArrives() {
        val data = bytes(6 * 1024 * 1024)
        val other = bytes(6 * 1024 * 1024, 2)
        val target = target()
        assertTrue(runCatching {
            target.send(sha(data), data.size.toLong(), meta("a.jpg"), { other.inputStream() }, { })
        }.exceptionOrNull() is DamagedUpload)
        assertEquals(0, stored().size)
        assertNull(sessions.get(sha(data)))
    }

    @Test
    fun aNearlyFullDriveIsLeftWithRoomForMail() {
        drive.limit = DriveTarget.KEEP_FREE + 10_000
        assertTrue(runCatching { send(target(), bytes(20_000)) }.exceptionOrNull() is NoRoom)
        send(target(), bytes(2_000))
        assertEquals(1, stored().size)
    }

    @Test
    fun anotherGoogleAccountIsNotUsed() {
        drive.email = "someone@example.com"
        assertTrue(runCatching { target() }.exceptionOrNull() is DriveSignInNeeded)
    }

    @Test
    fun whatIsRemovedWaitsInTheBinAndCanComeBack() {
        val keep = bytes(100)
        val drop = bytes(200)
        send(target(), keep, "keep.jpg")
        send(target(), drop, "drop.jpg")
        target().remove(listOf(sha(drop)))
        var list = target().list { }
        assertTrue(list.single { it.sha == sha(drop) }.binned)
        assertTrue(!list.single { it.sha == sha(keep) }.binned)
        assertTrue(stored().count { it.trashed } == 1)
        target().bringBack(listOf(sha(drop)))
        assertTrue(target().list { }.none { it.binned })
        assertTrue(stored().none { it.trashed })

        // The phone having it again takes it out too, without sending it again.
        target().remove(listOf(sha(drop)))
        assertEquals(setOf(sha(drop)), target().have(listOf(sha(drop))))
        assertTrue(stored().none { it.trashed })
        assertEquals(2, stored().size)
    }

    @Test
    fun deletingOnThePhoneOnlyMarksIt() {
        val data = bytes(100)
        send(target(), data)
        target().markGone(listOf(sha(data)))
        val file = target().list { }.single()
        assertTrue(file.gone && !file.binned)
        assertTrue(stored().none { it.trashed })
        target().have(listOf(sha(data)))
        assertTrue(!target().list { }.single().gone)
    }

    @Test
    fun changedAlbumsAreWrittenBesideTheFile() {
        val data = bytes(100)
        send(target(), data)
        val before = stored().single().description
        target().updateMeta(mapOf(sha(data) to meta("renamed.jpg")))
        assertNotEquals(before, stored().single().description)
        assertEquals("renamed.jpg", target().list { }.single().meta.getString("name"))
    }

    @Test
    fun aRemovedFolderStopsTheBackup() {
        val target = DriveTarget(api, folder, key, "owner@example.com", sessions)
        drive.files.getValue(folder).trashed = true
        val can = target.connect()
        assertNotNull(can.noBackup)
        assertNotNull(can.noRestore)
    }
}
