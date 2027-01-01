// One quiet notification while there is something to back up. It only counts: nothing is uploaded, and no
// album or file is named.
package com.aman.lumora.backup

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.app.NotificationCompat
import com.aman.lumora.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/** Looks every few hours; unlike [BackupJob] it needs neither a charger nor Wi-Fi. */
class BackupReminderJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            try {
                BackupReminder.check(applicationContext)
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return false
    }
}

object BackupReminder {
    private const val PREFS = "lumora_backup"
    private const val ON = "remind"
    private const val SEEN = "reminded"
    private const val CHANNEL = "backup-reminder"
    private const val NOTIFICATION = 4_703
    private const val JOB = 4_712
    private const val EVERY = 3 * 60 * 60 * 1000L

    private fun prefs(context: Context) = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun isOn(context: Context) = prefs(context).getBoolean(ON, true)

    fun set(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(ON, on).remove(SEEN).apply()
        sync(context)
    }

    fun allowed(context: Context): Boolean = Build.VERSION.SDK_INT < 33 ||
        context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    fun cancel(context: Context) = context.getSystemService(NotificationManager::class.java).cancel(NOTIFICATION)

    /** Schedules the look while it is on and there is a location, and cancels it otherwise. */
    fun sync(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        if (!isOn(context) || BackupStore.locations(context).isEmpty()) {
            scheduler.cancel(JOB)
            cancel(context)
            return
        }
        // Scheduling again would restart the wait, so only when it isn't there.
        if (scheduler.getPendingJob(JOB) != null) return
        scheduler.schedule(JobInfo.Builder(JOB, ComponentName(context, BackupReminderJob::class.java))
            .setPersisted(true)
            .setPeriodic(EVERY)
            .build())
    }

    /** A notification swiped away stays away until something else is waiting. */
    internal fun worthShowing(waiting: Set<String>, seen: Set<String>, showing: Boolean): Boolean =
        waiting.isNotEmpty() && (showing || !seen.containsAll(waiting))

    internal fun title(count: Int) = if (count == 1) "1 photo or video to back up" else "$count photos and videos to back up"

    /**
     * Counts what the locations don't have, and shows, updates or removes the notification. With [onlyUpdate]
     * a notification that isn't showing stays that way.
     */
    fun check(context: Context, onlyUpdate: Boolean = false) {
        if (!isOn(context) || BackupRunner.status.value.running) return
        val manager = context.getSystemService(NotificationManager::class.java)
        val showing = manager.activeNotifications.any { it.id == NOTIFICATION }
        if (onlyUpdate && !showing) return
        val locations = BackupStore.locations(context)
        if (locations.isEmpty()) return cancel(context)
        if (!PhoneLibrary.hasFullAccess(context) || !PhoneLibrary.hasLocationAccess(context)) return

        val phone = PhoneLibrary.load(context)
        val hashes = BackupStore.hashes(context)
        val waiting = locations.flatMapTo(HashSet()) { location ->
            val record = BackupStore.record(context, location.id)
            phone.selected(location).filterNot { phone.cached(it, hashes)?.sha in record.keys }.map { it.key }
        }
        if (waiting.isEmpty()) return cancel(context)
        val seen = prefs(context).getStringSet(SEEN, emptySet()).orEmpty()
        if (!worthShowing(waiting, seen, showing) || !allowed(context)) return

        if (Build.VERSION.SDK_INT >= 26) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "Things to back up", NotificationManager.IMPORTANCE_LOW))
        }
        val open = PendingIntent.getActivity(context, 0, Intent(context, BackupActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        manager.notify(NOTIFICATION, NotificationCompat.Builder(context, CHANNEL)
            .setSmallIcon(R.drawable.ic_lumora_monochrome)
            .setContentTitle(title(waiting.size))
            .setContentIntent(open)
            .addAction(0, "Back up now", BackupService.backUpFromNotification(context))
            .setOnlyAlertOnce(true)
            .setAutoCancel(true)
            .build())
        prefs(context).edit().putStringSet(SEEN, waiting).apply()
    }
}
