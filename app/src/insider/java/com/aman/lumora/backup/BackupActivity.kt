// Settings > Backup: the locations (computers and Google Drive), what goes to each, and the Restore button.
package com.aman.lumora.backup

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.format.Formatter
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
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
import com.aman.lumora.AlbumSummary
import com.aman.lumora.PickerAlbumTile
import com.aman.lumora.PickerSectionHeader
import com.aman.lumora.TimelineScroller
import com.aman.lumora.rememberGridSource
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
private data class Counts(val selected: Int, val backedUp: Int, val waitingBytes: Long)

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
        var remind by remember { mutableStateOf(BackupReminder.isOn(context)) }
        var cleaning by remember { mutableStateOf<String?>(null) }
        var drive by remember { mutableStateOf<DriveSetup?>(null) }
        var allowed by remember { mutableStateOf(permitted()) }

        val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            allowed = permitted()
            version++
        }
        val notifications = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { version++ }

        LaunchedEffect(version, status.running) {
            val loaded = withContext(Dispatchers.IO) { BackupStore.locations(context) }
            locations = loaded
            withContext(Dispatchers.IO) {
                BackupJob.sync(context)
                BackupReminder.sync(context)
                if (!status.running) BackupReminder.check(context, onlyUpdate = true)
            }
            if (loaded.isEmpty() || status.running) return@LaunchedEffect
            val (phone, now) = withContext(Dispatchers.IO) {
                val phone = PhoneLibrary.load(context)
                val hashes = BackupStore.hashes(context)
                phone to loaded.associate { location ->
                    val record = BackupStore.record(context, location.id)
                    val selected = phone.selected(location)
                    val waiting = selected.filterNot { phone.cached(it, hashes)?.sha in record.keys }
                    location.id to Counts(selected.size, selected.size - waiting.size, waiting.sumOf { it.sizeBytes })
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

        val connectDrive = rememberDrivePermission(onMessage = { pairing = false; message = it }) { result ->
            scope.launch {
                try {
                    drive = readDrive(result)
                } catch (e: Exception) {
                    message = e.message ?: "Couldn't reach Google Drive"
                } finally {
                    pairing = false
                }
            }
        }

        val cleaned = locations?.firstOrNull { it.id == cleaning }
        BackHandler(cleaned != null) { cleaning = null }
        if (cleaned != null) {
            CleanupScreen(cleaned, onBack = { cleaning = null; version++ })
            return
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
                onCleanUp = { start { cleaning = current.id } },
                onRemove = {
                    BackupStore.remove(context, current.id)
                    open = null
                    version++
                })
            return
        }

        Column(Modifier.fillMaxSize()) {
            PickerTopBar("Backup", "Copies of your photos on your computer or in Google Drive", onBack = { finish() })
            LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (status.running) item { Progress(status) }
                val note = message ?: status.result.takeIf { it.isNotBlank() }
                if (note != null && !status.running) item { Note(note) }
                if (pairing) item { Note("Connecting…") }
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
                    Note("Add Google Drive, or run Lumora Backup on your PC, choose Pair a phone there and add it here.")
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
                        if (location.isDrive) Text(location.account, color = LumoraColors.TextMuted,
                            fontSize = 12.sp, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
                        if (location.lastMessage.isNotBlank()) Text(location.lastMessage, color = LumoraColors.TextMuted,
                            fontSize = 12.sp, modifier = Modifier.padding(start = 16.dp, top = 4.dp))
                    }
                }
                item { SettingsValue("Add a backup location", "Drive or PC") { adding = true } }
                if (!locations.isNullOrEmpty()) {
                    item {
                        Button(onClick = { start { BackupService.backUp(context) } }, enabled = !status.running,
                            modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) { Text("Back up now") }
                    }
                    item {
                        SettingsSwitch("Tell me when there's something to back up",
                            if (remind && !BackupReminder.allowed(context)) "Notifications are off for Lumora. Turn this off and on to allow them."
                            else "One quiet notification with how many are waiting.", remind) { on ->
                            remind = on
                            scope.launch(Dispatchers.IO) { BackupReminder.set(context, on) }
                            if (on && Build.VERSION.SDK_INT >= 33 && !BackupReminder.allowed(context)) {
                                notifications.launch(Manifest.permission.POST_NOTIFICATIONS)
                            }
                        }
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
            SheetChoice("Google Drive", false) {
                adding = false
                pairing = true
                message = null
                connectDrive("")
            }
            SheetChoice("Scan the code on the PC", false) { adding = false; scan() }
            SheetChoice("Type or paste the code", false) { adding = false; typing = true }
        }
        drive?.let { setup ->
            DriveLockDialog(setup, onDismiss = { drive = null }) { added ->
                drive = null
                message = "Google Drive is connected. Nothing is uploaded until you tap Back up now or turn on automatic backup."
                version++
                if (!permitted()) permissions.launch(neededPermissions())
            }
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
        onCleanUp: () -> Unit,
        onRemove: () -> Unit
    ) {
        val context = LocalContext.current
        val scope = rememberCoroutineScope()
        var signIn by remember(location.id) { mutableStateOf(false) }
        var checked by remember(location.id) { mutableIntStateOf(0) }
        val allowDrive = rememberDrivePermission(onMessage = { signIn = true }) { result ->
            scope.launch {
                runCatching { DriveAuth.tokenOf(result) }.onSuccess { checked++ }
            }
        }
        var about by remember(location.id) { mutableStateOf("Checking…") }
        var choosing by remember { mutableStateOf(false) }
        var passkey by remember(location.id) { mutableStateOf(false) }
        var removing by remember { mutableStateOf(false) }
        LaunchedEffect(location.id, checked, status.running) {
            if (location.isDrive) {
                if (status.running) return@LaunchedEffect
                about = withContext(Dispatchers.IO) {
                    runCatching {
                        val quota = BackupTargets.drive(context, location).quota()
                        signIn = false
                        val limit = quota.limit
                        val free = quota.free
                        if (limit == null || free == null) quota.email
                        else "${quota.email} · ${Formatter.formatShortFileSize(context, free)} free of ${Formatter.formatShortFileSize(context, limit)}"
                    }.getOrElse {
                        signIn = it is DriveSignInNeeded
                        it.message ?: "Not reachable right now"
                    }
                }
                return@LaunchedEffect
            }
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
                counts?.let { c ->
                    item {
                        Note("${c.backedUp} of ${c.selected} backed up" +
                            if (c.waitingBytes > 0) " · ${Formatter.formatShortFileSize(context, c.waitingBytes)} waiting" else "")
                    }
                }
                if (signIn) item {
                    Button(onClick = { allowDrive(location.account) }, modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                        Text("Connect Google Drive again")
                    }
                }
                item {
                    SettingsSwitch("Back up automatically", if (location.isDrive)
                        "Now and then while charging on Wi-Fi. Drive's space is shared with Gmail and Photos."
                    else "Now and then while the phone is charging on Wi-Fi.", location.auto) { on ->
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
                item { SettingsValue("Clean up this backup", "Review") { onCleanUp() } }
                if (location.isDrive && BackupPasskeys.supported) item {
                    SettingsValue("Unlock with a passkey", if (location.passkey) "On" else "Set up") { passkey = true }
                }
                if (location.isDrive) item {
                    Note("Files are locked on this phone before they go to Drive. 500 MB is always left free, so Gmail keeps working.")
                }
                item {
                    TextButton(onClick = { removing = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("Remove this location", color = LumoraColors.Danger)
                    }
                }
            }
        }

        if (passkey) PasskeySetupDialog(location, onDismiss = { passkey = false }) {
            passkey = false
            // Reads the location again, so the row says On.
            onChange { it }
        }
        if (choosing) ActionSheet("What to back up", onDismiss = { choosing = false }, fullHeight = true) {
            SheetChoice("All photos and videos", location.everything) { onChange { it.copy(everything = true) } }
            SheetChoice("Chosen albums", !location.everything) { onChange { it.copy(everything = false) } }
            if (!location.everything) AlbumCards(library?.albums.orEmpty(), location.chosen, Modifier.weight(1f, fill = false)) { key, on ->
                onChange { it.copy(chosen = if (on) it.chosen + key else it.chosen - key) }
            }
        }
        if (removing) AlertDialog(
            onDismissRequest = { removing = false },
            title = { Text("Remove ${location.name}?") },
            text = {
                Text(if (location.isDrive) "This phone stops backing up there. The Lumora Backup folder stays in your Google Drive."
                    else "This phone stops backing up there. The copies on the PC stay.")
            },
            confirmButton = { DangerButton("Remove") { removing = false; onRemove() } },
            dismissButton = { TextButton(onClick = { removing = false }) { Text("Cancel") } }
        )
    }

    /** The albums to choose from, as the cards "Add to album" uses, ticked when chosen. */
    @Composable
    private fun AlbumCards(albums: List<BackupAlbum>, chosen: Set<String>, modifier: Modifier, onTick: (String, Boolean) -> Unit) {
        val (own, phone) = albums.partition { it.album.kind == AlbumSummary.Kind.Lumora }
        // Two folders can share a name (Pictures/Instagram and Movies/Instagram): say which is which.
        val shared = phone.groupBy { it.album.name.lowercase() }.filterValues { it.size > 1 }.keys
        val grid = rememberLazyGridState()
        Box(modifier) {
            LazyVerticalGrid(GridCells.Adaptive(minSize = 104.dp), state = grid, modifier = Modifier.fillMaxWidth(),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                fun cards(group: List<BackupAlbum>) = items(group, key = { it.key }) { item ->
                    val on = item.key in chosen
                    PickerAlbumTile(item.album, selected = on,
                        note = if (item.album.name.lowercase() in shared) item.folder.substringBefore('/') else null) {
                        onTick(item.key, !on)
                    }
                }
                if (own.isNotEmpty()) {
                    item(key = "lumora-header", span = { GridItemSpan(maxLineSpan) }) {
                        PickerSectionHeader("Lumora albums", "Albums you made in Lumora.")
                    }
                    cards(own)
                }
                if (phone.isNotEmpty()) {
                    item(key = "phone-header", span = { GridItemSpan(maxLineSpan) }) {
                        PickerSectionHeader("Phone albums", "Hidden albums are backed up only when you tick them.")
                    }
                    cards(phone)
                }
            }
            TimelineScroller(rememberGridSource(grid))
        }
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
