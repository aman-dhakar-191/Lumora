package com.aman.lumora.backup

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aman.lumora.Library
import com.aman.lumora.LibraryStore
import com.aman.lumora.loadPhotos
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class AlbumCardsTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    private fun insert(folder: String, name: String, color: Int) {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val uri = context.contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "$folder/")
            })!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
    }

    // Compose does not answer findAccessibilityNodeInfosByText, so the tree is walked by hand.
    private fun walk(node: AccessibilityNodeInfo?, text: String): AccessibilityNodeInfo? {
        if (node == null) return null
        if (node.text?.toString() == text) return node
        for (i in 0 until node.childCount) walk(node.getChild(i), text)?.let { return it }
        return null
    }

    private fun dump(node: AccessibilityNodeInfo?, depth: Int = 0) {
        if (node == null) return
        Log.i("E2E", " ".repeat(depth) + "${node.className} text=${node.text} clickable=${node.isClickable}")
        for (i in 0 until node.childCount) dump(node.getChild(i), depth + 1)
    }

    private fun find(text: String): AccessibilityNodeInfo? {
        repeat(30) {
            walk(instrumentation.uiAutomation.rootInActiveWindow, text)?.let { return it }
            Thread.sleep(500)
        }
        dump(instrumentation.uiAutomation.rootInActiveWindow)
        return null
    }

    private fun click(text: String) {
        var node = find(text)
        while (node != null && !node.isClickable) node = node.parent
        assertTrue("can't tap $text", node?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true)
        Thread.sleep(1_500)
    }

    @Test
    fun albumsAreChosenFromCards() {
        listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "ACCESS_MEDIA_LOCATION", "POST_NOTIFICATIONS").forEach {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.$it")
        }
        context.getSharedPreferences("lumora_settings", Context.MODE_PRIVATE).edit().putBoolean("secure_screenshots", false).commit()
        insert("Pictures/Trips", "a.jpg", Color.RED)
        insert("Pictures/Instagram", "b.jpg", Color.BLUE)
        insert("DCIM/Instagram", "c.jpg", Color.GREEN)
        Thread.sleep(3_000)
        val store = LibraryStore(context)
        val (made, album) = store.load().createAlbum("Favs")
        val a = loadPhotos(context, emptyList(), emptyList()).single { it.name == "a.jpg" }
        store.save(made.addTo(album.id, listOf(a.key)))

        val drive = PretendDrive()
        BackupTargets.drive = { _, _ -> DriveApi(pretendTokens, drive) }
        BackupStore.put(context, BackupLocation("drive-test", "Google Drive", "", ByteArray(32), emptyList(), auto = false,
            kind = BackupLocation.DRIVE, account = drive.email, folderId = "none"))

        ActivityScenario.launch(BackupActivity::class.java).use {
            click("Google Drive")
            click("What to back up")
            click("Chosen albums")
            for (text in listOf("Lumora albums", "Favs", "Phone albums", "Trips", "1 item · DCIM", "1 item · Pictures")) {
                assertTrue("missing $text", find(text) != null)
            }
            click("Trips")
            click("Favs")
            val chosen = BackupStore.locations(context).single().chosen
            Log.i("E2E", "chosen: $chosen")
            assertEquals(setOf("path:pictures/trips", "lumora:${album.id}"), chosen)
            val shot = instrumentation.uiAutomation.takeScreenshot()
            java.io.File(context.getExternalFilesDir(null), "cards.png").outputStream().use { shot.compress(Bitmap.CompressFormat.PNG, 90, it) }
        }
    }
}
