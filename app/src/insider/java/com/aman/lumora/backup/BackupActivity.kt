// Settings > PC backup: the locations, what goes to each, and the Restore button.
package com.aman.lumora.backup

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aman.lumora.ActionSheet
import com.aman.lumora.DangerButton
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
import com.aman.lumora.PickerTopBar
import com.aman.lumora.SectionLabel
import com.aman.lumora.SettingsSwitch
import com.aman.lumora.SettingsValue
import com.aman.lumora.SheetChoice
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions
import com.google.mlkit.vision.codescanner.GmsBarcodeScanning
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** How far one location is behind. */
private data class Counts(val selected: Int, val backedUp: Int)

class BackupActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Follows Settings > Privacy > Block screenshots, like the rest of Lumora.
        if (getSharedPreferences("lumora_settings", MODE_PRIVATE).getBoolean("secure_screenshots", true)) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        setContent {
            LumoraTheme {
                Box(Modifier.fillMaxSize().background(LumoraColors.Background).safeDrawingPadding()) { Screen() }
            }
        }
    }

    private fun neededPermissions(): Array<String> = buildList {
        if (Build.VERSION.SDK_INT >= 33) {
            add(Manifest.permission.READ_MEDIA_IMAGES)
            add(Manifest.permission.READ_MEDIA_VIDEO)
        } else add(Manifest.permission.READ_EXTERNAL_STORAGE)
        if (Build.VERSION.SDK_INT >= 29) add(Manifest.permission.ACCESS_MEDIA_LOCATION)
    }.toTypedArray()

    @Composable
    private fun Screen() {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        val status by BackupRunner.status.collectAsState()
        var version by remember { mutableIntStateOf(0) }
        var locations by remember { mutableStateOf<List<BackupLocation>?>(null) }
        var library by remember { mutableStateOf<PhoneLibrary?>(null) }
        var counts by remember { mutableStateOf<Map<String, Counts>>(emptyMap()) }
        var open by remember { mutableStateOf<String?>(null) }
        var adding by remember { mutableStateOf(false) }
        var typing by remember { mutableStateOf(false) }
        var pairing by remember { mutableStateOf(false) }
        var message by remember { mutableStateOf<String?>(null) }
        var includeDeleted by remember { mutableStateOf(false) }
        var allowed by remember { mutableStateOf(permitted()) }

        val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            allowed = permitted()
            version++
        }
        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

        LaunchedEffect(version, status.running) {
            val loaded = withContext(Dispatchers.IO) { BackupStore.locations(context) }
            locations = loaded
            withContext(Dispatchers.IO) { BackupJob.sync(context) }
            if (loaded.isEmpty() || status.running) return@LaunchedEffect
            val (phone, now) = withContext(Dispatchers.IO) {
                val phone = PhoneLibrary.load(context)
                val hashes = BackupStore.hashes(context)
                phone to loaded.associate { location ->
                    val record = BackupStore.record(context, location.id)
                    val selected = phone.selected(location)
                    location.id to Counts(selected.size, selected.count { phone.cached(it, hashes)?.sha in record.keys })
                }
            }
            library = phone
            counts = now
        }

        fun pair(text: String) {
            val code = PairingCode.parse(text)
            if (code == null) {
                message = "That isn't a Lumora Backup pairing code."
                return
            }
            pairing = true
            scope.launch {
                try {
                    withContext(Dispatchers.IO) {
                        val who = "pair-" + Wire.hex(Wire.sha256(code.secret).copyOf(8))
                        val reply = BackupClient(who, code.secret, code.endpoint).pair("${Build.MANUFACTURER} ${Build.MODEL}")
                        BackupStore.put(context, BackupLocation(reply.getString("location"), reply.getString("name"),
                            reply.getString("device"), Wire.fromBase64(reply.getString("key")), code.endpoint.urls,
                            code.endpoint.accessId, code.endpoint.accessSecret))
                    }
                    message = "Paired with ${code.name}. Tap Back up now, or it starts by itself while charging on Wi-Fi."
                    version++
                    if (!permitted()) permissions.launch(neededPermissions())
                } catch (e: Exception) {
                    message = e.message ?: "Couldn't pair"
                } finally {
                    pairing = false
                }
            }
        }

        fun scan() {
            val options = GmsBarcodeScannerOptions.Builder().setBarcodeFormats(Barcode.FORMAT_QR_CODE).build()
            GmsBarcodeScanning.getClient(this@BackupActivity, options).startScan()
                .addOnSuccessListener { pair(it.rawValue.orEmpty()) }
                .addOnFailureListener { message = "The scanner couldn't start (${it.message}). Type the code instead." }
        }

        fun start(work: () -> Unit) {
            if (!permitted()) {
                permissions.launch(neededPermissions())
                return
            }
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != android.content.pm.PackageManager.PERMISSION_GRANTED
            ) notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
            message = null
            work()
        }

        val current = locations?.firstOrNull { it.id == open }
        BackHandler(current != null) { open = null }
        if (current != null) {
            LocationScreen(current, counts[current.id], library, status,
                onBack = { open = null },
                onChange = { change ->
                    BackupStore.update(context, current.id, change)
                    version++
                },
                onBackUp = { start { BackupService.backUp(context, current.id) } },
                onRemove = {
                    BackupStore.remove(context, current.id)
                    open = null
                    version++
                })
            return
        }

        Column(Modifier.fillMaxSize()) {
            PickerTopBar("PC backup", "Copies of your photos on your own computers", onBack = { finish() })
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.running) item { Progress(status) }
                val note = message ?: status.result.takeIf { it.isNotBlank() }
                if (note != null && !status.running) item { Note(note) }
                if (pairing) item { Note("Pairing…") }
                if (!allowed && !locations.isNullOrEmpty()) item {
                    Column {
                        Note("Backup needs all photos and videos, and their locations. Without locations the copies would lose where they were taken.")
                        Row {
                            TextButton(onClick = { permissions.launch(neededPermissions()) }) { Text("Allow") }
                            TextButton(onClick = {
                                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
                            }) { Text("Open app settings") }
                        }
                    }
                }
                item { SectionLabel("Locations") }
                if (locations?.isEmpty() == true) item {
                    Note("Run Lumora Backup on your PC, choose Pair a phone there, then add it here.")
                }
                items(locations.orEmpty(), key = { it.id }) { location ->
                    val c = counts[location.id]
                    Column {
                        SettingsValue(location.name, when {
                            c == null -> ""
                            c.selected == 0 -> "Nothing chosen"
                            c.selected == c.backedUp -> "All backed up"
                            else -> "${c.selected - c.backedUp} waiting"
                        }) { open = location.id }
                        if (location.lastMessage.isNotBlank()) Text(location.lastMessage, color = LumoraColors.TextMuted,
                            fontSize = 12.sp, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
                    }
                }
                item { SettingsValue("Add a backup location", "Scan its code") { adding = true } }
                if (!locations.isNullOrEmpty()) {
                    item {
                        Button(onClick = { start { BackupService.backUp(context) } }, enabled = !status.running,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Back up now") }
                    }
                    item { SectionLabel("Restore", Modifier.padding(top = 12.dp)) }
                    item {
                        Note("Downloads only what this phone doesn't have, into the same folders and albums.")
                    }
                    item {
                        SettingsSwitch("Include photos I deleted", "Also bring back the ones deleted on the phone after they were backed up.",
                            includeDeleted) { includeDeleted = it }
                    }
                    item {
                        OutlinedButton(onClick = { start { BackupService.restore(context, includeDeleted) } }, enabled = !status.running,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Restore missing photos") }
                    }
                    item { Note("Private Space is never backed up. Hidden albums are backed up only when you tick them.") }
                }
            }
        }

        if (adding) ActionSheet("Add a backup location", onDismiss = { adding = false }) {
            SheetChoice("Scan the code on the PC", false) { adding = false; scan() }
            SheetChoice("Type or paste the code", false) { adding = false; typing = true }
        }
        if (typing) {
            var text by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { typing = false },
                title = { Text("Pairing code") },
                text = {
                    OutlinedTextField(text, { text = it }, maxLines = 4, shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth())
                },
                confirmButton = { TextButton(onClick = { typing = false; pair(text) }, enabled = text.isNotBlank()) { Text("Pair") } },
                dismissButton = { TextButton(onClick = { typing = false }) { Text("Cancel") } }
            )
        }
    }

    private fun permitted() = PhoneLibrary.hasFullAccess(this) && PhoneLibrary.hasLocationAccess(this)

    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun LocationScreen(
        location: BackupLocation,
        counts: Counts?,
        library: PhoneLibrary?,
        status: RunStatus,
        onBack: () -> Unit,
        onChange: ((BackupLocation) -> BackupLocation) -> Unit,
        onBackUp: () -> Unit,
        onRemove: () -> Unit
    ) {
        var about by remember(location.id) { mutableStateOf("Checking…") }
        var choosing by remember { mutableStateOf(false) }
        var removing by remember { mutableStateOf(false) }
        LaunchedEffect(location.id) {
            about = withContext(Dispatchers.IO) {
                runCatching {
                    val info = location.client().connect()
                    if (!info.optBoolean("online")) "Its folder isn't available. Is the drive plugged in?"
                    else buildList {
                        add("Online")
                        info.optLong("freeBytes").takeIf { it > 0 }?.let { add("${it / (1L shl 30)} GB free") }
                        if (!info.optBoolean("receive", true)) add("backups turned off")
                        if (!info.optBoolean("restore", true)) add("restore turned off")
                        else if (info.optBoolean("restoreApproval")) add("restore asks on the PC")
                    }.joinToString(" · ")
                }.getOrElse { it.message ?: "Not reachable right now" }
            }
        }

        Column(Modifier.fillMaxSize()) {
            PickerTopBar(location.name, about, onBack = onBack)
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.running) item { Progress(status) }
                else if (status.result.isNotBlank()) item { Note(status.result) }
                counts?.let { c -> item { Note("${c.backedUp} of ${c.selected} backed up") } }
                item {
                    SettingsSwitch("Back up automatically", "Now and then while the phone is charging on Wi-Fi.", location.auto) { on ->
                        onChange { it.copy(auto = on) }
                    }
                }
                item {
                    SettingsValue("What to back up", when {
                        location.everything -> "All photos and videos"
                        location.chosen.size == 1 -> "1 album"
                        else -> "${location.chosen.size} albums"
                    }) { choosing = true }
                }
                item {
                    Button(onClick = onBackUp, enabled = !status.running, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Back up now")
                    }
                }
                item {
                    TextButton(onClick = { removing = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Remove this location", color = LumoraColors.Danger)
                    }
                }
            }
        }

        if (choosing) ActionSheet("What to back up", onDismiss = { choosing = false }, fullHeight = true) {
            SheetChoice("All photos and videos", location.everything) { onChange { it.copy(everything = true) } }
            SheetChoice("Chosen albums", !location.everything) { onChange { it.copy(everything = false) } }
            if (!location.everything) LazyColumn(Modifier.weight(1f, fill = false)) {
                items(library?.albums.orEmpty(), key = { it.key }) { album ->
                    val checked = album.key in location.chosen
                    Row(Modifier.fillMaxWidth().heightIn(min = 52.dp)
                        .toggleable(value = checked, role = Role.Checkbox) { on ->
                            onChange { it.copy(chosen = if (on) it.chosen + album.key else it.chosen - album.key) }
                        }.padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(album.name, color = LumoraColors.TextPrimary, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text("${album.detail} · ${album.count}", color = LumoraColors.TextSecondary, fontSize = 12.sp,
                                maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Checkbox(checked = checked, onCheckedChange = null)
                    }
                }
            }
        }
        if (removing) AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove ${location.name}?") },
            text = { Text("This phone stops backing up there. The copies on the PC stay.") },
            confirmButton = { DangerButton("Remove") { removing = false; onRemove() } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } }
        )
    }

    @Composable
    private fun Progress(status: RunStatus) {
        val context = LocalContext.current
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(16.dp)) {
            Text(status.title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(8.dp))
            if (status.total > 0) LinearProgressIndicator({ status.done.toFloat() / status.total }, Modifier.fillMaxWidth())
            else LinearProgressIndicator(Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (status.total > 0) "${status.done} of ${status.total}" else "", color = LumoraColors.TextSecondary,
                    fontSize = 12.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { BackupService.stop(context) }) { Text("Stop") }
            }
        }
    }

    @Composable
    private fun Note(text: String) {
        Text(text, color = LumoraColors.TextSecondary, fontSize = 13.sp, modifier = Modifier.padding(horizontal = 4.dp))
    }
}
