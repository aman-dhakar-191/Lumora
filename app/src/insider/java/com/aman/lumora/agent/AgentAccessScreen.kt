package com.aman.lumora.agent

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.drawable.Drawable
import android.os.Bundle
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.History
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import coil.compose.AsyncImage
import com.aman.lumora.DangerButton
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
import com.aman.lumora.PickerTopBar
import com.aman.lumora.SectionLabel
import com.aman.lumora.TimelineScroller
import com.aman.lumora.rememberListSource
import io.github.amandhakar.agenttools.AgentAccess
import io.github.amandhakar.agenttools.AgentActivityLog
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Settings > AI agents > Agent apps and activity: which agent apps the user allowed or refused, and what they did.
 * Lumora's own screen over the SDK's records, in place of the SDK's plain one.
 */
class AgentAccessScreenActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // The same "Block screenshots" setting as the rest of Lumora.
        if (getSharedPreferences("lumora_settings", MODE_PRIVATE).getBoolean("secure_screenshots", true)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContent { LumoraTheme { AgentAccessScreen(onBack = ::finish) } }
    }
}

private class AgentApp(val agent: AgentAccess.Agent, val name: String, val icon: Drawable)

private class Call(val entry: AgentActivityLog.Entry, val agentName: String)

private class AccessData(val apps: List<AgentApp>, val calls: List<Call>)

private fun load(context: Context): AccessData {
    val pm = context.packageManager
    fun name(pkg: String, saved: String) = try {
        pm.getApplicationInfo(pkg, 0).loadLabel(pm).toString()
    } catch (_: PackageManager.NameNotFoundException) {
        saved.ifEmpty { pkg }
    }
    fun icon(pkg: String) = try {
        pm.getApplicationIcon(pkg)
    } catch (_: PackageManager.NameNotFoundException) {
        pm.defaultActivityIcon
    }
    return AccessData(
        AgentAccess.list(context).map { AgentApp(it, name(it.packageName, it.label), icon(it.packageName)) },
        AgentActivityLog.all(context).take(100).map { Call(it, name(it.agentPackage, it.agentLabel)) },
    )
}

/** "find_photos" reads as "Find photos". */
private fun toolTitle(tool: String) = tool.replace('_', ' ').replaceFirstChar { it.uppercase() }

@Composable
private fun AgentAccessScreen(onBack: () -> Unit) {
    val context = LocalContext.current.applicationContext
    var version by remember { mutableIntStateOf(0) }
    var data by remember { mutableStateOf<AccessData?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    // Agents can call while this is in the background.
    LifecycleResumeEffect(Unit) {
        version++
        onPauseOrDispose { }
    }
    LaunchedEffect(version) { data = withContext(Dispatchers.IO) { load(context) } }

    Column(Modifier.fillMaxSize().background(LumoraColors.Background).systemBarsPadding()) {
        PickerTopBar("Agent access", "Agent apps that asked to use Lumora", onBack = onBack)
        // Read from the phone's own storage, so it is there almost at once; nothing shows until then.
        val shown = data ?: return@Column
        val list = rememberLazyListState()
        Box(Modifier.fillMaxSize()) {
            LazyColumn(Modifier.fillMaxSize(), state = list, contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                item(key = "apps") { SectionLabel("Agent apps") }
                if (shown.apps.isEmpty()) item(key = "no-apps") { Empty(Icons.Rounded.SmartToy, "No agent app has asked yet.") }
                items(shown.apps, key = { "app:" + it.agent.key }) { app ->
                    AppRow(app, Modifier.animateItem()) {
                        AgentAccess.remove(context, app.agent.key)
                        version++
                    }
                }
                if (shown.apps.isNotEmpty()) item(key = "apps-note") {
                    Text("Remove an app and it has to ask you again.", color = LumoraColors.TextMuted, fontSize = 12.sp,
                        modifier = Modifier.padding(horizontal = 4.dp))
                }
                item(key = "activity") {
                    SectionLabel("Activity", Modifier.padding(top = 16.dp)) {
                        if (shown.calls.isNotEmpty()) TextButton(onClick = { confirmClear = true }) { Text("Clear") }
                    }
                }
                if (shown.calls.isEmpty()) item(key = "no-calls") {
                    Empty(Icons.Rounded.History, "No calls yet. Each call an agent app makes shows here: which tool, when and why.")
                }
                items(shown.calls) { CallCard(it) }
            }
            TimelineScroller(rememberListSource(list))
        }
    }

    if (confirmClear) AlertDialog(
        onDismissRequest = { confirmClear = false },
        title = { Text("Clear activity?") },
        text = { Text("The list of what agent apps did is erased for good.") },
        confirmButton = {
            DangerButton("Clear activity") {
                AgentActivityLog.clear(context)
                confirmClear = false
                version++
            }
        },
        dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("Cancel") } },
    )
}

private fun Modifier.card() = fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)

@Composable
private fun AppRow(app: AgentApp, modifier: Modifier, onRemove: () -> Unit) {
    val context = LocalContext.current
    Row(modifier.card().heightIn(min = 64.dp).padding(start = 16.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        AsyncImage(app.icon, contentDescription = null, modifier = Modifier.size(40.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(app.name, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val state = if (app.agent.allowed) "Allowed" else "Not allowed"
            Text("$state since ${DateFormat.getMediumDateFormat(context).format(app.agent.since)}",
                color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        TextButton(onClick = onRemove, colors = ButtonDefaults.textButtonColors(contentColor = LumoraColors.Danger)) {
            Text("Remove")
        }
    }
}

@Composable
private fun CallCard(call: Call) {
    val context = LocalContext.current
    val entry = call.entry
    val failed = entry.outcome == AgentActivityLog.ERROR
    Column(Modifier.card().padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(toolTitle(entry.tool), color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.weight(1f))
            Spacer(Modifier.width(12.dp))
            Text(entry.outcome.replaceFirstChar { it.uppercase() },
                color = when {
                    failed -> LumoraColors.Danger
                    entry.outcome == AgentActivityLog.DONE -> LumoraColors.Teal
                    else -> LumoraColors.TextSecondary
                },
                fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        }
        if (entry.reason.isNotEmpty()) Text("“${entry.reason}”", color = LumoraColors.TextPrimary, fontSize = 14.sp)
        val time = DateUtils.getRelativeDateTimeString(context, entry.time, DateUtils.MINUTE_IN_MILLIS, DateUtils.WEEK_IN_MILLIS, 0)
        Text("${call.agentName} · $time · ${entry.durationMs} ms", color = LumoraColors.TextSecondary, fontSize = 12.sp)
        if (entry.arguments.length > 2) {
            Text(entry.arguments, color = LumoraColors.TextMuted, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
        }
        if (entry.message.isNotEmpty()) {
            Text(entry.message, color = if (failed) LumoraColors.Danger else LumoraColors.TextSecondary, fontSize = 13.sp)
        }
    }
}

@Composable
private fun Empty(icon: ImageVector, text: String) {
    Column(Modifier.card().padding(horizontal = 24.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Box(Modifier.size(56.dp).clip(CircleShape).background(LumoraColors.Accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
            Icon(icon, null, tint = LumoraColors.Accent, modifier = Modifier.size(28.dp))
        }
        Spacer(Modifier.height(12.dp))
        Text(text, color = LumoraColors.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
    }
}
