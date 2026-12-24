package com.aman.lumora.agent

import android.app.PendingIntent
import android.os.Bundle
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * Requests that need Android's own confirm screen (move to Trash, restore, favourite), waiting for the user
 * to tap Lumora's notification. Kept in memory only: the notification is short-lived, and if Lumora's process
 * is gone by the time it is tapped, the request has simply expired.
 */
object AgentRequests {
    /** How long a request waits for its notification to be tapped. */
    const val TTL_MS: Long = 30 * 60 * 1000L

    /** [afterOk] runs off the main thread once the user confirms, and returns a line to show them. */
    class Entry(val pending: PendingIntent, val createdAt: Long, val afterOk: (() -> String)?)

    private val pendingById = ConcurrentHashMap<String, Entry>()

    /** Stores [pending] and returns the id that the notification carries. */
    fun add(pending: PendingIntent, afterOk: (() -> String)? = null): String {
        prune()
        val id = UUID.randomUUID().toString()
        pendingById[id] = Entry(pending, SystemClock.elapsedRealtime(), afterOk)
        return id
    }

    /** Removes and returns the request with [id], or null when it is unknown or too old. */
    fun take(id: String?): Entry? {
        if (id == null) return null
        val entry = pendingById.remove(id) ?: return null
        return if (SystemClock.elapsedRealtime() - entry.createdAt <= TTL_MS) entry else null
    }

    private fun prune() {
        val now = SystemClock.elapsedRealtime()
        pendingById.entries.removeAll { now - it.value.createdAt > TTL_MS }
    }
}

/**
 * Opened from an agent-action notification. Launches the stored Android request (which shows Android's own
 * confirm dialog), then finishes. Has no UI of its own; use a translucent theme in the manifest.
 */
class AgentRequestActivity : ComponentActivity() {
    companion object {
        const val EXTRA_REQUEST_ID = "com.aman.lumora.agent.REQUEST_ID"
    }

    private var afterOk: (() -> String)? = null

    private val launcher = registerForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        // Android has applied (or not) the change. Some requests (a phone album move) only grant access, and
        // Lumora does the work once the user said yes.
        val work = afterOk
        if (result.resultCode == RESULT_OK && work != null) {
            val app = applicationContext
            Thread {
                val line = try { work() } catch (e: Exception) { "Lumora couldn't finish: ${e.message ?: e.javaClass.simpleName}" }
                android.os.Handler(android.os.Looper.getMainLooper()).post { Toast.makeText(app, line, Toast.LENGTH_LONG).show() }
            }.start()
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Recreated while Android's dialog is up: the result still comes back to the launcher above.
        if (savedInstanceState != null) return
        val entry = AgentRequests.take(intent?.getStringExtra(EXTRA_REQUEST_ID))
        if (entry == null) {
            Toast.makeText(this, "This request has expired", Toast.LENGTH_SHORT).show()
            finish()
            return
        }
        try {
            afterOk = entry.afterOk
            launcher.launch(IntentSenderRequest.Builder(entry.pending.intentSender).build())
        } catch (_: Exception) {
            Toast.makeText(this, "Android couldn't open this request", Toast.LENGTH_SHORT).show()
            finish()
        }
    }
}
