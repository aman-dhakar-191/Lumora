package com.aman.lumora.backup

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.ui.Modifier
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
import org.junit.Before
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aman.lumora.Library
import com.aman.lumora.LibraryStore
import com.aman.lumora.loadPhotos
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Random

@RunWith(AndroidJUnit4::class)
class BackupE2ETest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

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

    private fun insert(folder: String, name: String, mime: String, bytes: ByteArray): Uri {
        val collection = if (mime.startsWith("video/")) MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        else MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = context.contentResolver.insert(collection, ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
        })!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        return uri
    }

    private fun items() = loadPhotos(context, LibraryStore(context).load().lumoraOnly, emptyList())
    private fun shaOf(name: String) = items().single { it.name == name }.let { PhoneLibrary.hash(context, it).first }

    /** A new phone: nothing in the gallery, no albums, no memory of what was backed up. */
    private fun wipePhone(location: String) {
        items().forEach { p ->
            if (p.uri.scheme == "file") File(p.uri.path!!).delete() else context.contentResolver.delete(p.uri, null, null)
        }
        File(context.filesDir, "backup/record-$location.lmr").delete()
        File(context.filesDir, "backup/hashes.lmr").delete()
        LibraryStore(context).save(Library())
        assertEquals(0, items().size)
    }

    private fun screenshot(name: String) {
        Thread.sleep(2_500)
        val shot = instrumentation.uiAutomation.takeScreenshot()
        File(context.getExternalFilesDir(null), "$name.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 90, it) }
    }

    private fun delete(name: String) {
        val photo = items().single { it.name == name }
        if (photo.uri.scheme == "file") File(photo.uri.path!!).delete() else context.contentResolver.delete(photo.uri, null, null)
    }

    private fun showCleanup(name: String, location: BackupLocation) {
        ActivityScenario.launch(BackupActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                activity.setContent {
                    LumoraTheme {
                        Box(Modifier.fillMaxSize().background(LumoraColors.Background).safeDrawingPadding()) {
                            CleanupScreen(location) { }
                        }
                    }
                }
            }
            Thread.sleep(6_000)
            screenshot(name)
        }
    }

    @Before
    fun clean() {
        File(context.filesDir, "backup").deleteRecursively()
        File(context.filesDir, "private_space").deleteRecursively()
        shell("rm -rf /sdcard/DCIM/Camera /sdcard/Pictures /sdcard/DCIM/Trips")
        items().forEach { p -> if (p.uri.scheme != "file") context.contentResolver.delete(p.uri, null, null) }
        LibraryStore(context).save(Library())
    }

    @Test
    fun backUpAndRestore() = runBlocking {
        val text = InstrumentationRegistry.getArguments().getString("code")!!
        val scanned = PairingCode.parse(text)!!
        val pkg = context.packageName
        listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "ACCESS_MEDIA_LOCATION", "POST_NOTIFICATIONS").forEach {
            instrumentation.uiAutomation.grantRuntimePermission(pkg, "android.permission.$it")
        }
        context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE).edit().putBoolean("secure_screenshots", false).commit()

        // Pair, as the screen does.
        val endpoint = scanned.endpoint.copy(urls = listOf("http://10.0.2.2:8765"))
        val who = "pair-" + Wire.hex(Wire.sha256(scanned.secret).copyOf(8))
        val reply = BackupClient(who, scanned.secret, endpoint).pair("Emulator")
        val id = reply.getString("location")
        BackupStore.put(context, BackupLocation(id, reply.getString("name"), reply.getString("device"),
            Wire.fromBase64(reply.getString("key")), endpoint.urls))
        log("paired with ${reply.getString("name")}")

        val red = jpeg(Color.RED)
        val big = ByteArray(9 * 1024 * 1024 + 7).also { Random(1).nextBytes(it) }
        insert("Pictures/Trips", "b.jpg", "image/jpeg", jpeg(Color.BLUE))
        insert("Pictures/Copy", "a-copy.jpg", "image/jpeg", red)
        Thread.sleep(2_000)
        insert("DCIM/Camera", "a.jpg", "image/jpeg", red)
        insert("DCIM/Camera", "v.mp4", "video/mp4", big)
        Thread.sleep(3_000)
        val library = LibraryStore(context)
        val (withAlbum, album) = library.load().createAlbum("Favs")
        library.save(withAlbum.addTo(album.id, listOf(items().single { it.name == "a.jpg" }.key)))
        val shas = listOf("a.jpg", "b.jpg", "v.mp4").associateWith(::shaOf)

        screenshot("1-before")
        var result = BackupRunner.backUp(context)
        log("first: $result")
        assertTrue(result, result.startsWith("Backed up 3 new, 0 already there"))
        result = BackupRunner.backUp(context)
        log("second: $result")
        assertTrue(result, result.startsWith("Everything is backed up (3)"))

        // Deleted on the phone: flagged on the PC.
        context.contentResolver.delete(items().single { it.name == "b.jpg" }.uri, null, null)
        context.contentResolver.delete(items().single { it.name == "v.mp4" }.uri, null, null)
        result = BackupRunner.backUp(context)
        log("after deleting: $result")

        wipePhone(id)
        result = BackupRunner.restore(context, includeDeleted = false)
        log("restore: $result")
        assertEquals("Restored 1", result)
        assertEquals(listOf("a.jpg"), items().map { it.name })
        result = BackupRunner.restore(context, includeDeleted = true)
        log("restore with deleted: $result")
        assertEquals("Restored 2", result)
        assertEquals(listOf("a.jpg", "b.jpg", "v.mp4"), items().map { it.name }.sorted())
        shas.forEach { (name, sha) -> assertEquals(name, sha, shaOf(name)) }
        assertEquals("DCIM/Camera", items().single { it.name == "v.mp4" }.relativePath)
        assertEquals("Pictures/Trips", items().single { it.name == "b.jpg" }.relativePath)
        val favs = LibraryStore(context).load().albums.single { it.name == "Favs" }
        assertEquals(listOf(items().single { it.name == "a.jpg" }.key), favs.items)
        result = BackupRunner.restore(context, includeDeleted = true)
        assertEquals("Nothing is missing", result)

        // With All files access: a hidden album, backed up only once ticked, restored hidden.
        shell("appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
        val secret = File(Environment.getExternalStorageDirectory(), "Pictures/Secret").apply { mkdirs() }
        File(secret, ".nomedia").createNewFile()
        File(secret, "s.jpg").writeBytes(jpeg(Color.GREEN))
        val store = LibraryStore(context)
        store.save(store.load().copy(lumoraOnly = listOf(
            Library.LumoraOnlyFolder(Uri.fromFile(secret).toString(), "Secret", "Pictures/Secret"))))
        result = BackupRunner.backUp(context)
        log("hidden not ticked: $result")
        assertTrue(result, result.startsWith("Everything is backed up"))
        BackupStore.update(context, id) { it.copy(everything = false, chosen = setOf("path:pictures/secret")) }
        result = BackupRunner.backUp(context)
        log("hidden ticked: $result")
        assertTrue(result, result.startsWith("Backed up 1 new"))
        BackupStore.update(context, id) { it.copy(everything = true) }

        wipePhone(id)
        secret.deleteRecursively()
        result = BackupRunner.restore(context, includeDeleted = true)
        log("restore all with All files access: $result")
        assertEquals("Restored 4", result)
        assertTrue(File(secret, "s.jpg").isFile)
        assertTrue(File(secret, ".nomedia").isFile)
        assertEquals("Pictures/Secret", LibraryStore(context).load().lumoraOnly.single().folderPath)
        shas.forEach { (name, sha) -> assertEquals(name, sha, shaOf(name)) }

        // The screens, the button's service and the automatic job.
        ActivityScenario.launch(BackupActivity::class.java).use {
            screenshot("2-backup-screen")
            insert("DCIM/Camera", "c.jpg", "image/jpeg", jpeg(Color.YELLOW))
            it.onActivity { activity -> BackupService.backUp(activity) }
            screenshot("3-after-service")
        }
        val last = BackupStore.locations(context).single().lastMessage
        log("service: $last")
        assertTrue(last, last.startsWith("Backed up 1 new"))
        BackupJob.sync(context)
        insert("DCIM/Camera", "d.jpg", "image/jpeg", jpeg(Color.CYAN))
        shell("cmd jobscheduler run -f $pkg 4711")
        Thread.sleep(8_000)
        val jobbed = BackupStore.locations(context).single().lastMessage
        log("job: $jobbed")
        assertTrue(jobbed, jobbed.startsWith("Backed up 1 new"))

        // Clean up: what is no longer on the phone, removed to the bin on the PC and brought back.
        listOf("b.jpg", "c.jpg").forEach { name -> delete(name) }
        BackupRunner.backUp(context)
        val location = BackupStore.locations(context).single()
        val target = BackupTargets.open(context, location)
        var clean = CleanupEngine.load(context, location, target, { }) { _, _, _ -> }
        assertEquals(listOf("b.jpg", "c.jpg"), clean.items.map(CleanupEngine::name).sorted())
        assertEquals(0, clean.bin.size)
        CleanupEngine.remove(context, location, target, clean.items.filter { CleanupEngine.name(it) == "b.jpg" }.map { it.sha })
        clean = CleanupEngine.load(context, location, target, { }) { _, _, _ -> }
        assertEquals(listOf("c.jpg"), clean.items.map(CleanupEngine::name))
        assertEquals(listOf("b.jpg"), clean.bin.map(CleanupEngine::name))
        result = BackupRunner.restore(context, includeDeleted = true)
        log("restore after removing: $result")
        assertEquals("Restored 1", result) // c, never the removed b
        delete("c.jpg")
        showCleanup("4-cleanup-pc", location)
        CleanupEngine.bringBack(target, clean.bin.map { it.sha })
        result = BackupRunner.restore(context, includeDeleted = true)
        log("restore after bringing back: $result")
        assertEquals("Restored 2", result)
    }
}
