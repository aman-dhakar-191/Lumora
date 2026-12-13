package com.aman.lumora

import android.content.Intent
import android.graphics.SurfaceTexture
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.LruCache
import android.view.Surface
import android.view.TextureView
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import androidx.fragment.app.FragmentActivity
import coil.compose.AsyncImage
import coil.imageLoader
import coil.request.CachePolicy
import coil.request.ImageRequest
import coil.request.SuccessResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Tells the gallery not to close Private Space when Lumora stops only because Private Space
 * itself opened a system screen (the screen-lock prompt or the folder picker).
 */
object PrivateSpaceGuard {
    @Volatile var systemScreenOpen = false
    @Volatile var busy = false
}

/** Decrypted thumbnails live in memory only and are dropped whenever Private Space closes. */
private object PrivateThumbnails {
    val cache = object : LruCache<String, ImageBitmap>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    val gate = Semaphore(3)
}

@Composable
fun PrivateSpaceScreen(
    hiddenAlbums: List<AlbumSummary>,
    onUnhide: (String) -> Unit,
    onRestoreToLumora: (PrivateSpaceStore.Album, List<Uri>) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()
    val store = remember { PrivateSpaceStore(context) }
    val hiddenStore = remember { HiddenSpaceStore(context) }
    var hiddenStorageAlbums by remember { mutableStateOf<List<HiddenSpaceStore.Album>>(emptyList()) }
    var deleteHiddenTarget by remember { mutableStateOf<HiddenSpaceStore.Album?>(null) }
    var unlocked by remember { mutableStateOf(false) }
    var lockError by remember { mutableStateOf<String?>(null) }
    var availability by remember { mutableStateOf(PrivateSpaceLock.availability(context)) }

    DisposableEffect(activity) {
        // Keep screenshots enabled in debug builds so the entire app can be captured during
        // development. Private Space remains protected in release builds.
        if (!BuildConfig.DEBUG) {
            activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        onDispose {
            if (!BuildConfig.DEBUG) {
                activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
            }
            PrivateThumbnails.cache.evictAll()
            PrivateSpaceGuard.systemScreenOpen = false
            PrivateSpaceGuard.busy = false
        }
    }

    fun unlock() {
        val host = activity ?: return
        availability = PrivateSpaceLock.availability(context)
        if (availability != PrivateSpaceLock.Availability.Ready) return
        PrivateSpaceGuard.systemScreenOpen = true
        PrivateSpaceLock.authenticate(host,
            onSuccess = { PrivateSpaceGuard.systemScreenOpen = false; lockError = null; unlocked = true },
            onError = { message -> PrivateSpaceGuard.systemScreenOpen = false; lockError = message })
    }

    LaunchedEffect(Unit) { unlock() }
    BackHandler(onBack = onClose)

    Box(Modifier.fillMaxSize().background(LumoraColors.Background).statusBarsPadding().navigationBarsPadding()) {
        if (!unlocked) LockedView(availability, lockError, onUnlock = ::unlock, onClose = onClose,
            onOpenSettings = { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) })
        else UnlockedPrivateSpace(store, hiddenAlbums, onUnhide, onRestoreToLumora,
            onLock = { unlocked = false; PrivateThumbnails.cache.evictAll() }, onClose = onClose)
    }
}

@Composable
private fun LockedView(
    availability: PrivateSpaceLock.Availability,
    error: String?,
    onUnlock: () -> Unit,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit
) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp)) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close", tint = LumoraColors.TextPrimary) }
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Surface(shape = CircleShape, color = LumoraColors.SurfaceHigh, modifier = Modifier.size(88.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Rounded.Lock, null, tint = LumoraColors.Accent, modifier = Modifier.size(40.dp))
                }
            }
            Spacer(Modifier.height(20.dp))
            Text("Private Space", color = LumoraColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            val body = when (availability) {
                PrivateSpaceLock.Availability.Ready -> "Unlock with your fingerprint, face or screen lock."
                PrivateSpaceLock.Availability.NoScreenLock -> "Set a screen lock on this phone to use Private Space. Your encrypted albums stay safe until then."
                PrivateSpaceLock.Availability.Unavailable -> "This phone's screen lock isn't available right now. Try again in a moment."
            }
            Text(body, color = LumoraColors.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
            error?.let {
                Spacer(Modifier.height(10.dp))
                Text(it, color = LumoraColors.Danger, fontSize = 13.sp, textAlign = TextAlign.Center)
            }
            Spacer(Modifier.height(28.dp))
            if (availability == PrivateSpaceLock.Availability.NoScreenLock) {
                Button(onClick = onOpenSettings, modifier = Modifier.fillMaxWidth().height(52.dp)) { Text("Set a screen lock") }
            } else {
                Button(onClick = onUnlock, modifier = Modifier.fillMaxWidth().height(52.dp)) {
                    Icon(Icons.Rounded.Fingerprint, null); Spacer(Modifier.width(10.dp)); Text("Unlock")
                }
            }
        }
    }
}

private sealed interface PrivateView {
    data object Home : PrivateView
    data class Encrypted(val album: PrivateSpaceStore.Album) : PrivateView
    data class Hidden(val key: String) : PrivateView
    data class HiddenStored(val id: String) : PrivateView
}

@Composable
private fun UnlockedPrivateSpace(
    store: PrivateSpaceStore,
    hiddenAlbums: List<AlbumSummary>,
    onUnhide: (String) -> Unit,
    onRestoreToLumora: (PrivateSpaceStore.Album, List<Uri>) -> Unit,
    onLock: () -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var albums by remember { mutableStateOf<List<PrivateSpaceStore.Album>>(emptyList()) }
    var view by remember { mutableStateOf<PrivateView>(PrivateView.Home) }
    var progress by remember { mutableStateOf<String?>(null) }
    var progressFraction by remember { mutableFloatStateOf(0f) }
    var notice by remember { mutableStateOf<String?>(null) }
    var showImportChoice by remember { mutableStateOf(false) }
    var decryptConfirm by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var restoreConfirm by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var decryptTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var renameTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var deleteTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }

    suspend fun reload() {
        albums = withContext(Dispatchers.IO) { runCatching { store.albums() }.getOrDefault(emptyList()) }
        hiddenStorageAlbums = withContext(Dispatchers.IO) { runCatching { hiddenStore.albums() }.getOrDefault(emptyList()) }
    }

    LaunchedEffect(Unit) {
        reload()
        val needsUpgrade = withContext(Dispatchers.IO) { runCatching { store.hasLegacyItems() }.getOrDefault(false) }
        if (needsUpgrade) {
            progress = "Upgrading encryption…"
            val count = withContext(Dispatchers.IO) {
                store.upgradeLegacyItems { done, total -> progressFraction = done / total.coerceAtLeast(1).toFloat() }
            }
            progress = null
            if (count > 0) notice = "Upgraded $count items to the new encryption."
            reload()
        }
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        PrivateSpaceGuard.systemScreenOpen = false
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Reading folder…"
            progressFraction = 0f
            try {
                val result = withContext(Dispatchers.IO) {
                    store.importFolder(uri) { done, total, phase ->
                        progress = "$phase ${minOf(done + 1, total)} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                reload()
                // Every encrypted copy is verified by now. Each original is checked once more
                // right before it is deleted; anything that fails a check stays where it is.
                val outcome = withContext(Dispatchers.IO) {
                    store.deleteVerifiedOriginals(result) { done, total ->
                        progress = "Removing originals ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                notice = when {
                    outcome.kept > 0 -> "Encrypted ${result.album.itemCount} items into ${result.album.name}. " +
                        "${outcome.kept} originals were kept because they changed or couldn't be checked again, so they still show in galleries."
                    outcome.folderRemoved -> "${result.album.name} is encrypted. The originals and their folder are gone from every gallery."
                    else -> "${result.album.name} is encrypted and the originals are gone. The empty folder couldn't be removed."
                }
            } catch (error: Throwable) {
                notice = error.message ?: "Encryption failed. Nothing was changed."
            } finally {
                progress = null
                PrivateSpaceGuard.busy = false
            }
        }
    }

    val restoreToLumora: (PrivateSpaceStore.Album) -> Unit = { album ->
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Restoring to Lumora…"
            progressFraction = 0f
            try {
                val (restoredAlbum, uris) = withContext(Dispatchers.IO) {
                    store.restoreAlbumToMediaStore(album.id) { done, total ->
                        progress = "Restoring ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                reload()
                onRestoreToLumora(restoredAlbum, uris)
                notice = restoredAlbum.name + " restored to Lumora."
            } catch (error: Throwable) {
                notice = error.message ?: "Restore failed. The encrypted album is still available."
            } finally {
                progress = null
                PrivateSpaceGuard.busy = false
            }
        }
    }

    val decryptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        PrivateSpaceGuard.systemScreenOpen = false
        val album = decryptTarget
        decryptTarget = null
        if (uri == null || album == null) return@rememberLauncherForActivityResult
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Decrypting…"
            progressFraction = 0f
            try {
                val outcome = withContext(Dispatchers.IO) {
                    store.decryptAlbum(album.id, uri) { done, total ->
                        progress = "Decrypting ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                reload()
                notice = if (outcome.encryptedRemoved) "${album.name} is decrypted. Its ${outcome.restored} items are back in the folder you picked."
                else "${outcome.failed} items couldn't be written and checked, so ${album.name} stays encrypted. Nothing was lost."
            } catch (error: Throwable) {
                notice = error.message ?: "Decrypting failed. The album is still encrypted."
            } finally {
                progress = null
                PrivateSpaceGuard.busy = false
            }
        }
    }

    fun startImport() {
        showImportChoice = false
        PrivateSpaceGuard.systemScreenOpen = true
        picker.launch(null)
    }

    when (val current = view) {
        is PrivateView.Encrypted -> {
            EncryptedAlbumView(store, current.album, onBack = { view = PrivateView.Home }, onLock = onLock)
            return
        }
        is PrivateView.Hidden -> {
            val album = hiddenAlbums.firstOrNull { it.key == current.key }
            if (album != null) {
                HiddenAlbumView(album, onBack = { view = PrivateView.Home }, onUnhide = { onUnhide(album.key); view = PrivateView.Home })
                return
            }
            view = PrivateView.Home
        }
        is PrivateView.HiddenStored -> {
            val album = hiddenStorageAlbums.firstOrNull { it.id == current.id }
            if (album != null) {
                HiddenStoredAlbumView(hiddenStore, album, onBack = { view = PrivateView.Home })
                return
            }
            view = PrivateView.Home
        }
        PrivateView.Home -> Unit
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close Private Space", tint = LumoraColors.TextPrimary) }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text("Private Space", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                Text("Encrypted albums and unencrypted Hidden Space · locks when you leave", color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
            IconButton(onClick = onLock) { Icon(Icons.Rounded.Lock, "Lock now", tint = LumoraColors.Accent) }
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Button(onClick = { showImportChoice = true }, enabled = progress == null,
                    modifier = Modifier.fillMaxWidth().height(52.dp), shape = RoundedCornerShape(16.dp)) {
                    Icon(Icons.Rounded.CreateNewFolder, null); Spacer(Modifier.width(10.dp)); Text("Add a folder")
                }
            }
            progress?.let { text ->
                item {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(LumoraColors.Surface).padding(14.dp)) {
                        Text(text, color = LumoraColors.TextPrimary, fontSize = 13.sp)
                        Spacer(Modifier.height(8.dp))
                        LinearProgressIndicator(progress = { progressFraction }, modifier = Modifier.fillMaxWidth())
                        Spacer(Modifier.height(6.dp))
                        Text("Keep Lumora open until this finishes.", color = LumoraColors.TextMuted, fontSize = 12.sp)
                    }
                }
            }
            notice?.let { text ->
                item {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(LumoraColors.Surface).padding(start = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(text, color = LumoraColors.Teal, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
                        IconButton(onClick = { notice = null }) { Icon(Icons.Rounded.Close, "Dismiss", tint = LumoraColors.TextMuted) }
                    }
                }
            }
            item { SectionLabel("Encrypted albums") }
            if (albums.isEmpty()) {
                item {
                    Text("Add a folder to encrypt it. Once every file is checked, the originals are removed so they don't show in any gallery.",
                        color = LumoraColors.TextSecondary, fontSize = 13.sp)
                }
            }
            items(albums, key = { it.id }) { album ->
                var menu by remember(album.id) { mutableStateOf(false) }
                PrivateRow(
                    icon = Icons.Rounded.Folder,
                    title = album.name,
                    subtitle = buildString {
                        append("${album.itemCount} items")
                        if (album.videoCount > 0) append(" · ${album.videoCount} videos")
                    },
                    onClick = { view = PrivateView.Encrypted(album) },
                    onMenu = { menu = true }
                ) {
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Rename") }, leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                            onClick = { menu = false; renameTarget = album })
                        DropdownMenuItem(text = { Text("Restore to Lumora") }, leadingIcon = { Icon(Icons.Rounded.PhotoLibrary, null) },
                            enabled = progress == null, onClick = { menu = false; restoreConfirm = album })
                        DropdownMenuItem(text = { Text("Decrypt to folder") }, leadingIcon = { Icon(Icons.Rounded.LockOpen, null) },
                            enabled = progress == null, onClick = { menu = false; decryptConfirm = album })
                        DropdownMenuItem(text = { Text("Delete for good", color = LumoraColors.Danger) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = LumoraColors.Danger) },
                            onClick = { menu = false; deleteTarget = album })
                    }
                }
            }
            item { SectionLabel("Hidden Space · not encrypted") }
            item {
                Text("These files are stored in Lumora's private app storage, but are not encrypted. They are separate from the encrypted albums below.",
                    color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
            if (hiddenStorageAlbums.isEmpty()) {
                item { Text("Albums moved here without encryption will appear here.", color = LumoraColors.TextMuted, fontSize = 13.sp) }
            }
            items(hiddenStorageAlbums, key = { "hidden-storage:${it.id}" }) { album ->
                var menu by remember(album.id) { mutableStateOf(false) }
                PrivateRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = album.name,
                    subtitle = "${album.itemCount} items · not encrypted",
                    onClick = { view = PrivateView.HiddenStored(album.id) },
                    onMenu = { menu = true }
                ) {
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Delete for good", color = LumoraColors.Danger) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = LumoraColors.Danger) },
                            onClick = { menu = false; deleteHiddenTarget = album })
                    }
                }
            }
            item { SectionLabel("Hidden in Lumora · files untouched") }
            if (hiddenAlbums.isEmpty()) {
                item {
                    Text("Hide an album from its menu in Albums. It disappears from Photos and Albums and shows up only here.",
                        color = LumoraColors.TextSecondary, fontSize = 13.sp)
                }
            }
            items(hiddenAlbums, key = { it.key }) { album ->
                var menu by remember(album.key) { mutableStateOf(false) }
                PrivateRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = album.name,
                    subtitle = "${album.photos.size} photos · files untouched",
                    cover = album.photos.firstOrNull()?.uri,
                    onClick = { view = PrivateView.Hidden(album.key) },
                    onMenu = { menu = true }
                ) {
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(text = { Text("Unhide") }, leadingIcon = { Icon(Icons.Rounded.Visibility, null) },
                            onClick = { menu = false; onUnhide(album.key) })
                    }
                }
            }
        }
    }

    deleteHiddenTarget?.let { album ->
        AlertDialog(
            onDismissRequest = { deleteHiddenTarget = null },
            title = { Text("Delete \"${album.name}\" from Hidden Space?") },
            text = { Text("This permanently deletes ${album.itemCount} unencrypted files stored by Lumora. Any originals that were not removed during the move are unaffected.") },
            confirmButton = {
                TextButton(onClick = {
                    deleteHiddenTarget = null
                    scope.launch {
                        withContext(Dispatchers.IO) { hiddenStore.deleteAlbum(album.id) }
                        reload()
                    }
                }) { Text("Delete for good", color = LumoraColors.Danger) }
            },
            dismissButton = { TextButton(onClick = { deleteHiddenTarget = null }) { Text("Cancel") } }
        )
    }

    if (showImportChoice) {
        AlertDialog(
            onDismissRequest = { showImportChoice = false },
            icon = { Icon(Icons.Rounded.EnhancedEncryption, null, tint = LumoraColors.Accent) },
            title = { Text("Encrypt a folder") },
            text = {
                Text("Lumora encrypts every photo and video in the folder and checks each encrypted copy. " +
                    "Then it deletes the originals and the empty folder, so they don't show in Lumora or any other gallery. " +
                    "Anything that can't be checked is left where it is. You can decrypt the album later.")
            },
            confirmButton = { TextButton(onClick = { startImport() }) { Text("Choose folder") } },
            dismissButton = { TextButton(onClick = { showImportChoice = false }) { Text("Cancel") } }
        )
    }

    restoreConfirm?.let { album ->
        AlertDialog(
            onDismissRequest = { restoreConfirm = null },
            icon = { Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.Accent) },
            title = { Text("Restore \"${album.name}\" to Lumora?") },
            text = { Text("Lumora will decrypt and verify all ${album.itemCount} items, put them back in the phone's media library, and restore the original Lumora album. The encrypted copy is kept unless every item verifies.") },
            confirmButton = {
                TextButton(enabled = progress == null, onClick = {
                    restoreConfirm = null
                    restoreToLumora(album)
                }) { Text("Restore to Lumora") }
            },
            dismissButton = { TextButton(onClick = { restoreConfirm = null }) { Text("Cancel") } }
        )
    }

    decryptConfirm?.let { album ->
        AlertDialog(
            onDismissRequest = { decryptConfirm = null },
            icon = { Icon(Icons.Rounded.LockOpen, null, tint = LumoraColors.Accent) },
            title = { Text("Decrypt \"${album.name}\"?") },
            text = {
                Text("Pick a folder (or make a new one) for the ${album.itemCount} items. Each file is checked after it's written. " +
                    "The encrypted album is removed only when every file checks out, and the photos then show in your galleries again.")
            },
            confirmButton = {
                TextButton(onClick = {
                    decryptConfirm = null
                    decryptTarget = album
                    PrivateSpaceGuard.systemScreenOpen = true
                    decryptPicker.launch(null)
                }) { Text("Choose folder") }
            },
            dismissButton = { TextButton(onClick = { decryptConfirm = null }) { Text("Cancel") } }
        )
    }

    renameTarget?.let { album ->
        NameDialog("Rename album", album.name, "Rename", onDismiss = { renameTarget = null }) { name ->
            renameTarget = null
            scope.launch { withContext(Dispatchers.IO) { store.renameAlbum(album.id, name) }; reload() }
        }
    }

    deleteTarget?.let { album ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            icon = { Icon(Icons.Rounded.Warning, null, tint = LumoraColors.Danger) },
            title = { Text("Delete \"${album.name}\" for good?") },
            text = {
                Text("These ${album.itemCount} items exist only here, encrypted. Deleting erases them permanently and they can't be recovered. " +
                    "To keep them, choose Decrypt instead.")
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { withContext(Dispatchers.IO) { store.deleteAlbum(album.id) }; reload() }
                }) { Text("Delete for good", color = LumoraColors.Danger) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null; decryptConfirm = album }) { Text("Decrypt instead") } }
        )
    }
}

@Composable
private fun ImportOption(icon: androidx.compose.ui.graphics.vector.ImageVector, title: String, body: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(LumoraColors.Background).clickable(onClick = onClick).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = LumoraColors.Accent)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(title, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
            Text(body, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
private fun PrivateRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    cover: Uri? = null,
    onClick: () -> Unit,
    onMenu: () -> Unit,
    menu: @Composable () -> Unit
) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).clickable(onClick = onClick)
        .padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(icon, null, tint = LumoraColors.Accent)
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        Box {
            IconButton(onClick = onMenu) { Icon(Icons.Rounded.MoreVert, "Options for $title", tint = LumoraColors.TextMuted) }
            menu()
        }
    }
}

@Composable
private fun HiddenStoredAlbumView(store: HiddenSpaceStore, album: HiddenSpaceStore.Album, onBack: () -> Unit) {
    val photos = remember(album.id) { store.photos(album.id) }
    var viewing by remember { mutableStateOf<GalleryPhoto?>(null) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar(album.name, "${album.itemCount} items · not encrypted", onBack)
        if (photos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No readable files in this hidden album.", color = LumoraColors.TextSecondary)
            }
        } else {
            LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                items(photos, key = { it.key }) { photo ->
                    AsyncImage(photo.uri, photo.name, Modifier.fillMaxWidth().aspectRatio(1f)
                        .clip(RoundedCornerShape(5.dp)).clickable { viewing = photo }, contentScale = ContentScale.Crop)
                }
            }
        }
    }
    viewing?.let { photo -> PhotoViewer(photos, photo.key, onClose = { viewing = null }) }
}

@Composable
private fun HiddenAlbumView(album: AlbumSummary, onBack: () -> Unit, onUnhide: () -> Unit) {
    var viewing by remember { mutableStateOf<GalleryPhoto?>(null) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar(album.name, "${album.photos.size} hidden photos", onBack) {
            TextButton(onClick = onUnhide) { Text("Unhide") }
        }
        LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            items(album.photos, key = { it.key }) { photo ->
                AsyncImage(photo.uri, photo.name, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(5.dp))
                    .clickable { viewing = photo }, contentScale = ContentScale.Crop)
            }
        }
    }
    viewing?.let { photo -> PhotoViewer(album.photos, photo.key, onClose = { viewing = null }) }
}

@Composable
private fun PrivateTopBar(title: String, subtitle: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, color = LumoraColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        actions()
    }
}

@Composable
private fun EncryptedAlbumView(store: PrivateSpaceStore, album: PrivateSpaceStore.Album, onBack: () -> Unit, onLock: () -> Unit) {
    var items by remember { mutableStateOf<List<PrivateSpaceStore.Item>?>(null) }
    var openIndex by remember { mutableIntStateOf(-1) }
    LaunchedEffect(album.id) {
        items = withContext(Dispatchers.IO) { store.items(album.id).sortedWith(compareBy({ it.relativePath.lowercase() }, { it.name.lowercase() })) }
    }
    val list = items
    if (list != null && openIndex in list.indices) {
        EncryptedViewer(store, list, openIndex, onClose = { openIndex = -1 })
        return
    }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar(album.name, "${album.itemCount} encrypted items", onBack) {
            IconButton(onClick = onLock) { Icon(Icons.Rounded.Lock, "Lock now", tint = LumoraColors.Accent) }
        }
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }
        LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            list.groupBy { it.relativePath }.forEach { (folder, group) ->
                if (list.any { it.relativePath.isNotEmpty() }) {
                    item(span = { GridItemSpan(maxLineSpan) }, key = "header:$folder") {
                        Text(folder.ifBlank { album.name }, color = LumoraColors.Accent, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                            modifier = Modifier.fillMaxWidth().padding(start = 8.dp, top = 12.dp, bottom = 6.dp))
                    }
                }
                items(group, key = { it.id }) { item ->
                    EncryptedThumbnail(store, item, Modifier.clickable { openIndex = list.indexOf(item) })
                }
            }
        }
    }
}

@Composable
private fun EncryptedThumbnail(store: PrivateSpaceStore, item: PrivateSpaceStore.Item, modifier: Modifier) {
    val context = LocalContext.current
    var bitmap by remember(item.id) { mutableStateOf(PrivateThumbnails.cache.get(item.id)) }
    var failed by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id) {
        if (bitmap != null) return@LaunchedEffect
        val loaded = PrivateThumbnails.gate.withPermit {
            withContext(Dispatchers.IO) { runCatching { decodePrivate(context, store, item, 360) }.getOrNull() }
        }
        if (loaded != null) { PrivateThumbnails.cache.put(item.id, loaded); bitmap = loaded } else failed = true
    }
    Box(modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(5.dp)).background(LumoraColors.Surface)
        .semantics { contentDescription = item.name }, contentAlignment = Alignment.Center) {
        val image = bitmap
        when {
            image != null -> Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            failed -> Icon(if (item.isVideo) Icons.Rounded.Movie else Icons.Rounded.BrokenImage, null, tint = LumoraColors.TextMuted)
            else -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        if (item.isVideo) {
            Icon(Icons.Rounded.PlayCircle, "Video", tint = Color.White, modifier = Modifier.align(Alignment.BottomEnd).padding(5.dp).size(22.dp))
        }
    }
}

/** Decrypts in memory and decodes at roughly [size] px. Videos return a frame from about one second in. */
private suspend fun decodePrivate(context: android.content.Context, store: PrivateSpaceStore, item: PrivateSpaceStore.Item, size: Int): ImageBitmap? {
    if (item.isVideo) {
        val source = store.openVideo(item)
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(source)
            val frame = if (Build.VERSION.SDK_INT >= 27)
                retriever.getScaledFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC, size, size)
            else retriever.getFrameAtTime(1_000_000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            frame?.asImageBitmap()
        } finally {
            retriever.release()
            source.close()
        }
    }
    var bytes: ByteArray? = store.readBytes(item)
    try {
        val request = ImageRequest.Builder(context).data(bytes).size(size)
            .memoryCachePolicy(CachePolicy.DISABLED).diskCachePolicy(CachePolicy.DISABLED).allowHardware(false).build()
        val result = context.imageLoader.execute(request) as? SuccessResult ?: return null
        return result.drawable.toBitmap().asImageBitmap()
    } finally {
        bytes?.fill(0)
        bytes = null
    }
}

@Composable
private fun EncryptedViewer(store: PrivateSpaceStore, items: List<PrivateSpaceStore.Item>, startIndex: Int, onClose: () -> Unit) {
    val context = LocalContext.current
    val pager = rememberPagerState(initialPage = startIndex, pageCount = { items.size })
    BackHandler(onBack = onClose)
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        HorizontalPager(pager, Modifier.fillMaxSize(), key = { items[it].id }) { page ->
            val item = items[page]
            if (item.isVideo) EncryptedVideoPlayer(store, item, active = pager.currentPage == page)
            else {
                var image by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
                var failed by remember(item.id) { mutableStateOf(false) }
                LaunchedEffect(item.id) {
                    image = withContext(Dispatchers.IO) { runCatching { decodePrivate(context, store, item, 2048) }.getOrNull() }
                    failed = image == null
                }
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    image?.let { ZoomableBitmap(it, item.name) }
                        ?: if (failed) Text("Couldn't open this item", color = LumoraColors.TextSecondary)
                        else CircularProgressIndicator()
                }
            }
        }
        Row(Modifier.fillMaxWidth().align(Alignment.TopCenter).background(LumoraColors.Scrim).padding(horizontal = 8.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.ArrowBack, "Back to album", tint = Color.White) }
            Column(Modifier.weight(1f)) {
                Text(items[pager.currentPage].name, color = Color.White, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${pager.currentPage + 1} of ${items.size}", color = Color.White.copy(alpha = 0.7f), fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun ZoomableBitmap(bitmap: ImageBitmap, description: String) {
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val state = rememberTransformableState { zoom, pan, _ ->
        scale = (scale * zoom).coerceIn(1f, 5f)
        offset = if (scale > 1f) offset + pan else Offset.Zero
    }
    Image(bitmap, description, contentScale = ContentScale.Fit,
        modifier = Modifier.fillMaxSize()
            .graphicsLayer { scaleX = scale; scaleY = scale; translationX = offset.x; translationY = offset.y }
            .transformable(state, enabled = scale > 1f)
            .pointerInput(Unit) {
                detectTapGestures(onDoubleTap = { if (scale > 1f) { scale = 1f; offset = Offset.Zero } else scale = 2.5f })
            })
}

/** Plays an encrypted video by decrypting 64 KiB segments on demand; no plaintext file is written. */
@Composable
private fun EncryptedVideoPlayer(store: PrivateSpaceStore, item: PrivateSpaceStore.Item, active: Boolean) {
    var player by remember(item.id) { mutableStateOf<MediaPlayer?>(null) }
    var prepared by remember(item.id) { mutableStateOf(false) }
    var playing by remember(item.id) { mutableStateOf(false) }
    var duration by remember(item.id) { mutableIntStateOf(0) }
    var position by remember(item.id) { mutableIntStateOf(0) }
    var aspect by remember(item.id) { mutableFloatStateOf(16f / 9f) }
    var error by remember(item.id) { mutableStateOf<String?>(null) }
    var surface by remember(item.id) { mutableStateOf<Surface?>(null) }

    DisposableEffect(item.id) {
        val mediaPlayer = MediaPlayer()
        var source: android.media.MediaDataSource? = null
        try {
            source = store.openVideo(item)
            mediaPlayer.setDataSource(source)
            mediaPlayer.setOnPreparedListener { duration = it.duration; prepared = true }
            mediaPlayer.setOnVideoSizeChangedListener { _, w, h -> if (w > 0 && h > 0) aspect = w.toFloat() / h }
            mediaPlayer.setOnCompletionListener { playing = false; position = duration }
            mediaPlayer.setOnErrorListener { _, _, _ -> error = "This video can't be played on this phone"; playing = false; true }
            mediaPlayer.prepareAsync()
            player = mediaPlayer
        } catch (e: Exception) {
            error = e.message ?: "Couldn't open this video"
        }
        onDispose {
            player = null
            mediaPlayer.release()
            source?.close()
            surface?.release()
        }
    }
    LaunchedEffect(player, surface) { player?.setSurface(surface) }
    LaunchedEffect(active) { if (!active) { player?.takeIf { prepared && it.isPlaying }?.pause(); playing = false } }
    LaunchedEffect(playing) {
        while (playing) { position = player?.currentPosition ?: position; delay(250) }
    }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        AndroidView(factory = { ctx ->
            TextureView(ctx).apply {
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(texture: SurfaceTexture, w: Int, h: Int) { surface = Surface(texture) }
                    override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, w: Int, h: Int) {}
                    override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { player?.setSurface(null); surface = null; return true }
                    override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {}
                }
            }
        }, modifier = Modifier.fillMaxWidth().aspectRatio(aspect))

        error?.let { Text(it, color = LumoraColors.TextSecondary, modifier = Modifier.padding(24.dp), textAlign = TextAlign.Center) }
        if (error == null) {
            if (!prepared) CircularProgressIndicator()
            else if (!playing) {
                Surface(shape = CircleShape, color = LumoraColors.Scrim, modifier = Modifier.size(72.dp).clickable {
                    player?.let { if (position >= duration) it.seekTo(0); it.start(); playing = true }
                }) {
                    Box(contentAlignment = Alignment.Center) { Icon(Icons.Rounded.PlayArrow, "Play", tint = Color.White, modifier = Modifier.size(40.dp)) }
                }
            }
        }
        if (prepared && error == null) {
            Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().background(LumoraColors.Scrim).padding(horizontal = 16.dp, vertical = 8.dp)) {
                Slider(value = position.toFloat(), valueRange = 0f..duration.coerceAtLeast(1).toFloat(),
                    onValueChange = { position = it.toInt(); player?.seekTo(it.toInt()) })
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = {
                        player?.let { if (playing) { it.pause(); playing = false } else { it.start(); playing = true } }
                    }) { Icon(if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow, if (playing) "Pause" else "Play", tint = Color.White) }
                    Text("${formatTime(position)} / ${formatTime(duration)}", color = Color.White, fontSize = 12.sp)
                }
            }
        }
    }
}

private fun formatTime(ms: Int): String {
    val total = ms / 1000
    return "%d:%02d".format(total / 60, total % 60)
}
