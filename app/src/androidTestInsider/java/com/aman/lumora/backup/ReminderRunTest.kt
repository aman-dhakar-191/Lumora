package com.aman.lumora.backup

import android.app.NotificationManager
import android.app.job.JobScheduler
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.provider.MediaStore
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class ReminderRunTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val jobs = context.getSystemService(JobScheduler::class.java)

    private fun insert(name: String, color: Int) {
        val bitmap = Bitmap.createBitmap(640, 480, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }
        val bytes = ByteArrayOutputStream().also { bitmap.compress(Bitmap.CompressFormat.JPEG, 90, it) }.toByteArray()
        val uri = context.contentResolver.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY),
            ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, "image/jpeg")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Pictures/Trips/")
            })!!
        context.contentResolver.openOutputStream(uri)!!.use { it.write(bytes) }
        Thread.sleep(2_000)
    }

    private fun title(): String? {
        Thread.sleep(1_500)
        val title = manager.activeNotifications.firstOrNull { it.id == 4_703 }?.notification?.extras?.getString("android.title")
        Log.i("E2E", "notification: $title")
        return title
    }

    @Test
    fun remindsOnceAndAgainOnlyForSomethingNew() {
        listOf("READ_MEDIA_IMAGES", "READ_MEDIA_VIDEO", "ACCESS_MEDIA_LOCATION", "POST_NOTIFICATIONS").forEach {
            instrumentation.uiAutomation.grantRuntimePermission(context.packageName, "android.permission.$it")
        }
        insert("a.jpg", Color.RED)
        insert("b.jpg", Color.BLUE)
        BackupStore.put(context, BackupLocation("drive-test", "Google Drive", "", ByteArray(32), emptyList(), auto = false,
            kind = BackupLocation.DRIVE, account = "test@example.com", folderId = "none"))

        BackupReminder.sync(context)
        assertNotNull(jobs.getPendingJob(4_712))
        BackupReminder.check(context)
        assertEquals("2 photos and videos to back up", title())
        manager.cancel(4_703)
        assertNull(title()) // Android removes it a moment after being asked
        BackupReminder.check(context)
        assertNull(title())
        insert("c.jpg", Color.GREEN)
        BackupReminder.check(context)
        assertEquals("3 photos and videos to back up", title())

        // The scheduled job does the same on its own.
        manager.cancel(4_703)
        assertNull(title()) // Android removes it a moment after being asked
        insert("d.jpg", Color.YELLOW)
        instrumentation.uiAutomation.executeShellCommand("cmd jobscheduler run -f ${context.packageName} 4712").close()
        Thread.sleep(8_000)
        assertEquals("4 photos and videos to back up", title())

        BackupReminder.set(context, false)
        assertNull(jobs.getPendingJob(4_712))
        assertNull(title())
        BackupReminder.set(context, true)
        BackupStore.remove(context, "drive-test")
        BackupReminder.sync(context)
        assertNull(jobs.getPendingJob(4_712))
    }
}
