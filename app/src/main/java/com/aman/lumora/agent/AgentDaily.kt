package com.aman.lumora.agent

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import io.github.amandhakar.agenttools.AgentEvents
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * A once-a-day look at the phone's media for agent events ("on this day", "screenshots piling up").
 * Uses an inexact repeating alarm (no exact-alarm permission). The alarm is lost on reboot, so the app calls
 * [schedule] again on launch while events are on.
 */
object AgentDaily {
    private const val PREFS = "lumora_agent_daily"
    private const val KEY_ON_THIS_DAY = "on_this_day_last"
    private const val KEY_SCREENSHOTS = "screenshots_last_epoch_day"
    private const val SCREENSHOT_THRESHOLD = 30
    private const val MAX_IDS = 20

    fun schedule(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val zone = ZoneId.systemDefault()
        val now = ZonedDateTime.now(zone)
        var next = now.with(LocalTime.of(9, 0))
        if (!next.isAfter(now)) next = next.plusDays(1)
        am.setInexactRepeating(
            AlarmManager.RTC,
            next.toInstant().toEpochMilli(),
            AlarmManager.INTERVAL_DAY,
            pendingIntent(context),
        )
    }

    fun cancel(context: Context) {
        val am = context.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
        val pi = pendingIntent(context)
        am.cancel(pi)
        pi.cancel()
    }

    private fun pendingIntent(context: Context): PendingIntent =
        PendingIntent.getBroadcast(
            context.applicationContext,
            0,
            Intent(context.applicationContext, AgentDailyReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    /**
     * Items taken on today's month and day in earlier years (local time zone), newest first.
     * Screenshots are left out: they are rarely memories.
     */
    @Suppress("UNUSED_PARAMETER")
    fun onThisDay(context: Context, items: List<AgentItem>, today: LocalDate = LocalDate.now()): List<AgentItem> {
        val zone = ZoneId.systemDefault()
        return items.filter { item ->
            if (item.isScreenshot || item.dateSeconds <= 0) return@filter false
            val d = Instant.ofEpochSecond(item.dateSeconds).atZone(zone).toLocalDate()
            d.monthValue == today.monthValue && d.dayOfMonth == today.dayOfMonth && d.year < today.year
        }.sortedByDescending { it.dateSeconds }
    }

    /** Runs the daily checks and records events. Call off the main thread. */
    internal fun run(context: Context) {
        val prefs = AgentPrefs(context)
        if (!prefs.enabled || !prefs.events) return
        val items = try {
            AgentMedia.all(context)
        } catch (_: SecurityException) {
            return
        }
        val store = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val today = LocalDate.now()

        // (a) On this day.
        if (store.getString(KEY_ON_THIS_DAY, null) != today.toString()) {
            val hits = onThisDay(context, items, today)
            if (hits.isNotEmpty()) {
                val zone = ZoneId.systemDefault()
                val years = hits.map { Instant.ofEpochSecond(it.dateSeconds).atZone(zone).year }.distinct().sorted()
                val data = JSONObject()
                    .put("count", hits.size)
                    .put("years", JSONArray(years))
                    .put("ids", JSONArray(hits.take(MAX_IDS).map { it.id }))
                val title = "On this day: ${hits.size} ${kindWord(hits)} from ${yearsPhrase(years)}"
                AgentEvents.record(context, "on_this_day", title, data)
                store.edit().putString(KEY_ON_THIS_DAY, today.toString()).apply()
            }
        }

        // (b) Screenshots piling up.
        val todayDay = today.toEpochDay()
        val last = store.getLong(KEY_SCREENSHOTS, Long.MIN_VALUE)
        if (last == Long.MIN_VALUE || todayDay - last >= 7) {
            val since = System.currentTimeMillis() / 1000 - 7L * 24 * 60 * 60
            val shots = items.filter { it.isScreenshot && !it.isVideo && it.dateSeconds >= since }
            if (shots.size >= SCREENSHOT_THRESHOLD) {
                val data = JSONObject()
                    .put("count", shots.size)
                    .put("ids", JSONArray(shots.take(MAX_IDS).map { it.id }))
                AgentEvents.record(context, "screenshots_piling_up", "${shots.size} new screenshots this week", data)
                store.edit().putLong(KEY_SCREENSHOTS, todayDay).apply()
            }
        }
    }

    private fun kindWord(items: List<AgentItem>): String {
        val videos = items.count { it.isVideo }
        val photos = items.size - videos
        return when {
            videos == 0 -> if (photos == 1) "photo" else "photos"
            photos == 0 -> if (videos == 1) "video" else "videos"
            else -> "photos and videos"
        }
    }

    private fun yearsPhrase(years: List<Int>): String = when (years.size) {
        0 -> "earlier years"
        1 -> years[0].toString()
        else -> years.dropLast(1).joinToString(", ") + " and " + years.last()
    }
}

/** Fired once a day by [AgentDaily.schedule]. Does nothing unless agents and agent events are switched on. */
class AgentDailyReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val prefs = AgentPrefs(context)
        if (!prefs.enabled || !prefs.events) return
        val app = context.applicationContext
        val pending = goAsync()
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            try {
                AgentDaily.run(app)
            } catch (_: Exception) {
                // Try again tomorrow.
            } finally {
                pending.finish()
            }
        }
    }
}
