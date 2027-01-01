package com.aman.lumora.backup

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aman.lumora.Library
import com.aman.lumora.LibraryStore
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
import com.aman.lumora.PrivateSpaceStore
import com.aman.lumora.loadPhotos
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random

/** Google Drive, pretended: no Google account on an emulator. */
@RunWith(AndroidJUnit4::class)
class DriveE2ETest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val drive = PretendDrive()
    private val real = BackupTargets.drive

    private fun shell(command: String) {
        instrumentation.uiAutomation.executeShellCommand(command).use { fd ->
            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).readBytes()
        }
    }

    private fun log(text: String) = Log.i("E2E", text)

    private fun jpeg(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        return ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
    }

    private fun insert(folder: String, name: String, mime: String, bytes: ByteArray) {
        val collection = if (mime.startsWith("video/")) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
        })!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    }

    private fun items() = loadPhotos(context, LibraryStore(context).load().lumoraOnly, emptyList())
    private fun shaOf(name: String) = items().single { it.name == name }.let { PhoneLibrary.hash(context, it).first }

    private fun delete(name: String) {
        val photo = items().single { it.name == name }
        if (photo.uri.scheme == "file") File(photo.uri.path!!).delete() else context.contentResolver.delete(photo.uri, null, null)
    }

    private fun screenshot(name: String) {
        Thread.sleep(2_500)
        val shot = instrumentation.uiAutomation.takeScreenshot()
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    @Before
    fun start() {
        val pkg = context.packageName
        listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "ACCESS_MEDIA_LOCATION", "POST_NOTIFICATIONS").forEach {
            instrumentation.uiAutomation.grantRuntimePermission(pkg, "android.permission.$it")
        }
        context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE).edit().putBoolean("secure_screenshots", false).commit()
        File(context.filesDir, "backup").deleteRecursively()
        File(context.filesDir, "private_space").deleteRecursively()
        shell("rm -rf /sdcard/DCIM/Camera /sdcard/Pictures")
        items().forEach { p -> if (p.uri.scheme != "file") context.contentResolver.delete(p.uri, null, null) }
        LibraryStore(context).save(Library())
        BackupTargets.drive = { _, _ -> DriveApi(pretendTokens, drive) }
    }

    @After
    fun stop() {
        BackupTargets.drive = real
    }

    private fun show(name: String, wait: Long = 5_000, content: @androidx.compose.runtime.Composable () -> Unit) {
        ActivityScenario.launch(BackupActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    LumoraTheme {
                        Box(Modifier.fillMaxSize().background(LumoraColors.Background).safeDrawingPadding()) { content() }
                    }
                }
            }
            Thread.sleep(wait)
            screenshot(name)
        }
    }

    @Test
    fun driveBackUpRestoreAndCleanUp() = runBlocking {
        val api = DriveApi(pretendTokens, drive)
        // The real key derivation, on Android.
        val (header, key) = DriveCrypto.createVault("correct horse".toCharArray())
        val folder = DriveVault.create(api, header)
        assertTrue(DriveCrypto.openVault(DriveVault.find(api).single().header, "correct horse".toCharArray())!!.contentEquals(key))
        val location = BackupLocation("drive-test", "Google Drive", "", key, emptyList(), auto = false,
            kind = BackupLocation.DRIVE, account = drive.email, folderId = folder)
        BackupStore.put(context, location)
        assertTrue(BackupStore.locations(context).single().isDrive)

        val big = ByteArray(9 * 1024 * 1024 + 7).also { Random(1).nextBytes(it) }
        insert("DCIM/Camera", "a.jpg", "image/jpeg", jpeg(Color.RED))
        insert("Pictures/Trips", "b.jpg", "image/jpeg", jpeg(Color.BLUE))
        insert("DCIM/Camera", "c.jpg", "image/jpeg", jpeg(Color.YELLOW))
        insert("DCIM/Camera", "v.mp4", "video/mp4", big)
        Thread.sleep(3_000)
        val shas = listOf("a.jpg", "b.jpg", "v.mp4").associateWith(::shaOf)

        var result = BackupRunner.backUp(context)
        log("drive first: $result")
        assertTrue(result, result.startsWith("Backed up 4 new"))
        result = BackupRunner.backUp(context)
        assertTrue(result, result.startsWith("Everything is backed up (4)"))

        listOf("b.jpg", "c.jpg", "v.mp4").forEach(::delete)
        result = BackupRunner.backUp(context)
        log("drive after deleting: $result")

        val target = BackupTargets.open(context, location)
        var clean = CleanupEngine.load(context, location, target, { }) { _, _, _ -> }
        assertEquals(listOf("b.jpg", "c.jpg", "v.mp4"), clean.items.map(CleanupEngine::name).sorted())
        CleanupEngine.remove(context, location, target, clean.items.filter { CleanupEngine.name(it) == "c.jpg" }.map { it.sha })
        clean = CleanupEngine.load(context, location, BackupTargets.open(context, location), { }) { _, _, _ -> }
        assertEquals(listOf("c.jpg"), clean.bin.map(CleanupEngine::name))

        show("5-cleanup-drive", 8_000) { CleanupScreen(location) { } }

        result = BackupRunner.restore(context, includeDeleted = true)
        log("drive restore: $result")
        assertEquals("Restored 2", result)
        shas.forEach { (name, sha) -> assertEquals(name, sha, shaOf(name)) }
        assertEquals("Pictures/Trips", items().single { it.name == "b.jpg" }.relativePath)
        assertTrue(items().none { it.name == "c.jpg" })

        ActivityScenario.launch(BackupActivity::class.java).use { screenshot("6-backup-screen-drive") }
        show("7-passphrase-new") { DrivePassphraseDialog(DriveSetup(api, drive.email, emptyList()), { }, { }) }
        show("8-passphrase-existing") { DrivePassphraseDialog(DriveSetup(api, drive.email, DriveVault.find(api)), { }, { }) }

        // A photo moved into Private Space is never listed, and so never shown, in the clean-up.
        PrivateSpaceStore(context).importGalleryAlbum("Secret", listOf(items().single { it.name == "a.jpg" }))
        delete("a.jpg")
        clean = CleanupEngine.load(context, location, BackupTargets.open(context, location), { }) { _, _, _ -> }
        log("after private: ${clean.items.map(CleanupEngine::name)}")
        assertTrue(clean.items.none { CleanupEngine.name(it) == "a.jpg" })
    }
}
