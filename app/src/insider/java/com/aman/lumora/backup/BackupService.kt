// Keeps a backup or restore started by a button going after the screen is left, with a notification.
package com.aman.lumora.backup

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.aman.lumora.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class BackupService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var work: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        val notification = notification("Starting", 0, 0, ongoing = true)
        if (Build.VERSION.SDK_INT >= 29) startForeground(ONGOING, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(ONGOING, notification)

        val action = intent?.action
        if (action == CANCEL) {
            work?.cancel()
            if (work?.isActive != true) stopSelf()
            return START_NOT_STICKY
        }
        if (work?.isActive == true) return START_NOT_STICKY // one at a time
        BackupReminder.cancel(this)
        work = scope.launch {
            val manager = getSystemService(NotificationManager::class.java)
            val watch = launch {
                while (true) {
                    delay(1_000)
                    val s = BackupRunner.status.value
                    if (s.running) manager.notify(ONGOING, notification(s.title, s.done, s.total, ongoing = true))
                }
            }
            try {
                val result = when (action) {
                    RESTORE -> BackupRunner.restore(applicationContext, intent.getBooleanExtra(INCLUDE_DELETED, false))
                    else -> BackupRunner.backUp(applicationContext, intent?.getStringExtra(LOCATION)?.let { setOf(it) })
                }
                if (result.isNotBlank()) {
                    manager.notify(FINISHED, notification(if (action == RESTORE) result else "Backup finished: $result", 0, 0, ongoing = false))
                }
                BackupReminder.check(applicationContext)
            } finally {
                watch.cancel()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 limits how long this kind of service may run; what's left goes next time. */
    override fun onTimeout(startId: Int, fgsType: Int) {
        work?.cancel()
        stopSelf()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun createChannel() {
        val manager = getSystemService(NotificationManager::class.java)
        // Making it again only renames it; the owner's choices for it stay.
        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "Backup", NotificationManager.IMPORTANCE_LOW))
        }
    }

    private fun notification(text: String, done: Int, total: Int, ongoing: Boolean): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, BackupActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_lumora_monochrome)
            .setContentTitle(text)
            .setContentText(if (total > 0) "$done of $total" else null)
            .setStyle(if (ongoing) null else NotificationCompat.BigTextStyle().bigText(text))
            .setProgress(total, done, ongoing && total == 0)
            .setOngoing(ongoing)
            .setAutoCancel(!ongoing)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .apply {
                if (ongoing) addAction(0, "Stop", PendingIntent.getService(this@BackupService, 1,
                    Intent(this@BackupService, BackupService::class.java).setAction(CANCEL), PendingIntent.FLAG_IMMUTABLE))
            }
            .build()
    }

    companion object {
        private const val CHANNEL = "pc-backup"
        private const val ONGOING = 4_701
        private const val FINISHED = 4_702
        private const val BACK_UP = "com.aman.lumora.backup.BACK_UP"
        private const val RESTORE = "com.aman.lumora.backup.RESTORE"
        private const val CANCEL = "com.aman.lumora.backup.CANCEL"
        private const val LOCATION = "location"
        private const val INCLUDE_DELETED = "includeDeleted"

        fun backUp(context: Context, location: String? = null) = start(context, Intent(context, BackupService::class.java)
            .setAction(BACK_UP).putExtra(LOCATION, location))

        fun backUpFromNotification(context: Context): PendingIntent = PendingIntent.getForegroundService(context, 2,
            Intent(context, BackupService::class.java).setAction(BACK_UP), PendingIntent.FLAG_IMMUTABLE)

        fun restore(context: Context, includeDeleted: Boolean) = start(context, Intent(context, BackupService::class.java)
            .setAction(RESTORE).putExtra(INCLUDE_DELETED, includeDeleted))

        fun stop(context: Context) = start(context, Intent(context, BackupService::class.java).setAction(CANCEL))

        private fun start(context: Context, intent: Intent) {
            context.startForegroundService(intent)
        }
    }
}
