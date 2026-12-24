package com.aman.lumora.agent

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.aman.lumora.SettingsSwitch
import com.aman.lumora.SettingsValue
import io.github.amandhakar.agenttools.AgentAccess

/** Called when Lumora starts: keeps the daily "on this day" and screenshot check scheduled while events are on. */
fun syncAgentSchedule(context: Context) {
    val prefs = AgentPrefs(context)
    if (prefs.enabled && prefs.events) AgentDaily.schedule(context) else AgentDaily.cancel(context)
}

private fun granted(context: Context, permission: String) =
    context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/** Settings > AI agents. Everything is off until the user turns it on. */
fun LazyListScope.agentSettingsItems(label: @Composable (String) -> Unit) {
    item { label("AI agents") }
    item { AgentSettingsBody() }
}

@Composable
private fun AgentSettingsBody() {
    val context = LocalContext.current
    val prefs = remember { AgentPrefs(context) }
    var enabled by remember { mutableStateOf(prefs.enabled) }
    var events by remember { mutableStateOf(prefs.events) }
    var readText by remember { mutableStateOf(prefs.readText) }
    var places by remember { mutableStateOf(prefs.places) }
    var wallpaper by remember { mutableStateOf(prefs.wallpaper) }
    var transcripts by remember { mutableStateOf(prefs.transcripts) }
    val transcriptsOff = remember { if (Build.VERSION.SDK_INT < 33) "Needs Android 13 or newer." else null }

    var allowed by remember { mutableIntStateOf(0) }
    // Also refreshed on coming back from the access screen, where apps can be removed.
    LifecycleResumeEffect(Unit) {
        allowed = AgentAccess.list(context).count { it.allowed }
        onPauseOrDispose { }
    }

    val notifyLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    val locationLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) {
            places = false
            prefs.places = false
        }
    }

    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) {
            transcripts = false
            prefs.transcripts = false
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        SettingsSwitch(
            "Let AI agents use Lumora",
            "Agent apps like Agent Bridge can find photos, show small previews, make albums and get photos ready to share. " +
                "Private Space, Hidden Space and hidden albums are never visible to them. Each agent app needs your OK once.",
            enabled,
        ) {
            enabled = it
            prefs.enabled = it
            if (it && Build.VERSION.SDK_INT >= 33 && !granted(context, Manifest.permission.POST_NOTIFICATIONS)) {
                notifyLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            syncAgentSchedule(context)
        }
        if (enabled) {
            SettingsSwitch(
                "Tell agents about new things",
                "Once a day: photos from this day in past years, and when screenshots pile up.",
                events,
            ) {
                events = it
                prefs.events = it
                syncAgentSchedule(context)
            }
            SettingsSwitch(
                "Read words in photos",
                "Lets agents search for text in photos, like a Wi-Fi password or a receipt. Lumora reads it on this phone; " +
                    "turning this off deletes what it read.",
                readText,
            ) {
                readText = it
                prefs.readText = it
                if (!it) MediaIndex.clearText(context)
            }
            SettingsSwitch(
                "Where photos were taken",
                "Lets agents search by place and get a photo's location, for example to navigate there with Pinpoint. " +
                    "Turning this off deletes the saved locations.",
                places,
            ) {
                places = it
                prefs.places = it
                if (it) {
                    if (Build.VERSION.SDK_INT >= 29 && !granted(context, Manifest.permission.ACCESS_MEDIA_LOCATION)) {
                        locationLauncher.launch(Manifest.permission.ACCESS_MEDIA_LOCATION)
                    }
                } else {
                    MediaIndex.clearLocations(context)
                }
            }
            SettingsSwitch(
                "Transcribe videos",
                transcriptsOff ?: ("Lets agents get the words spoken in a video. Android's on-device speech recognizer " +
                    "does it on this phone, so the sound isn't sent anywhere. Android asks for the microphone permission " +
                    "because its recognizer needs it; Lumora never records."),
                transcripts,
                enabled = transcriptsOff == null,
            ) {
                transcripts = it
                prefs.transcripts = it
                if (it && !granted(context, Manifest.permission.RECORD_AUDIO)) {
                    micLauncher.launch(Manifest.permission.RECORD_AUDIO)
                }
            }
            SettingsSwitch(
                "Change the wallpaper",
                "Lets agents set one of your photos as the home or lock screen wallpaper.",
                wallpaper,
            ) {
                wallpaper = it
                prefs.wallpaper = it
            }
            SettingsValue("Agent apps and activity", if (allowed == 0) "None allowed" else "$allowed allowed") {
                context.startActivity(Intent(context, AgentAccessScreenActivity::class.java))
            }
        }
    }
}
