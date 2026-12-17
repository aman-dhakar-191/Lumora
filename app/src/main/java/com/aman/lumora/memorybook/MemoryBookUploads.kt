package com.aman.lumora.memorybook

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.app.NotificationCompat
import com.aman.lumora.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Runs MemoryBook uploads after the screen or the agent call that started them has gone, with a notification. */
object MemoryBookUploads {
    private const val CHANNEL = "memorybook"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun start(context: Context, album: MemoryBook.Album, items: List<MemoryBook.Prepared>) {
        val app = context.applicationContext
        val manager = app.getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26 && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(NotificationChannel(CHANNEL, "MemoryBook", NotificationManager.IMPORTANCE_LOW))
        }
        val id = (System.currentTimeMillis() % 100_000).toInt() + 20_000
        fun show(builder: NotificationCompat.Builder) = runCatching { manager.notify(id, builder.build()) }
        fun base() = NotificationCompat.Builder(app, CHANNEL).setSmallIcon(R.drawable.ic_lumora_monochrome)
        scope.launch {
            try {
                val result = MemoryBook.upload(app, album, items) { done, total ->
                    show(base().setContentTitle("Adding to ${album.title}").setContentText("$done of $total photos")
                        .setOngoing(true).setOnlyAlertOnce(true).setProgress(total, done, false))
                }
                val open = PendingIntent.getActivity(app, id, Intent(Intent.ACTION_VIEW, Uri.parse(result.link)),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val word = if (result.photos == 1) "photo" else "photos"
                val missed = if (result.failed.isEmpty()) "" else " ${result.failed.size} couldn't be added: ${result.failed.first()}"
                show(base().setContentTitle("Added ${result.photos} $word to ${result.title}")
                    .setContentText("Tap to open the new pages in MemoryBook.$missed")
                    .setStyle(NotificationCompat.BigTextStyle().bigText("Tap to open the new pages in MemoryBook.$missed"))
                    .setContentIntent(open).setAutoCancel(true))
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                show(base().setContentTitle("Couldn't add photos to ${album.title}").setContentText(msg)
                    .setStyle(NotificationCompat.BigTextStyle().bigText(msg)).setAutoCancel(true))
                items.forEach { it.file.delete() }
            }
        }
    }
}
