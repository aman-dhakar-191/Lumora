// The automatic backup: Android runs it now and then while the phone is charging on Wi-Fi.
package com.aman.lumora.backup

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class BackupJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        work = scope.launch {
            try {
                if (PhoneLibrary.hasLocationAccess(applicationContext)) {
                    BackupRunner.backUp(applicationContext, onlyAutomatic = true)
                    BackupReminder.check(applicationContext)
                }
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    /** Unplugged, off Wi-Fi or out of time: stop here. Half-sent files carry on from where they were. */
    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        return true
    }

    companion object {
        private const val ID = 4_711
        private const val EVERY = 3 * 60 * 60 * 1000L

        /** Schedules the job while any location backs up by itself, and cancels it otherwise. */
        fun sync(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (BackupStore.locations(context).none { it.auto }) {
                scheduler.cancel(ID)
                return
            }
            // Scheduling again would restart the wait, so only when it isn't there.
            if (scheduler.getPendingJob(ID) != null) return
            scheduler.schedule(JobInfo.Builder(ID, ComponentName(context, BackupJob::class.java))
                .setRequiresCharging(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPersisted(true)
                .setPeriodic(EVERY)
                .build())
        }
    }
}
