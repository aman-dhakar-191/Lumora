package com.aman.lumora

import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.background
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.lazy.LazyRow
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
import androidx.compose.ui.semantics.onLongClick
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
import kotlinx.coroutines.ensureActive
import androidx.compose.ui.graphics.asAndroidBitmap
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.semantics.Role

/**
 * Tells the gallery not to close Private Space when Lumora stops only because Private Space
 * itself opened a system screen (the screen-lock prompt or the folder picker).
 */
object PrivateSpaceGuard {
    @Volatile var systemScreenOpen = false
    @Volatile var busy = false
}

/**
 * Decrypted thumbnails live in memory only and are dropped whenever Private Space closes. What is
 * saved for next time is encrypted ([PrivateSpaceStore.thumbnails]).
 */
private object PrivateThumbnails {
    val cache = object : LruCache<String, ImageBitmap>((Runtime.getRuntime().maxMemory() / 6).coerceAtMost(96L * 1024 * 1024).toInt()) {
        override fun sizeOf(key: String, value: ImageBitmap) = value.width * value.height * 4
    }
    val gate = Semaphore(3)
    /** Video lengths, read while making the thumbnail. In memory only, like the thumbnails. */
    val durations = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** The saved tile, which opens without touching the whole file. Saved as the video length, then the picture. */
    fun saved(store: PrivateSpaceStore, item: PrivateSpaceStore.Item): ImageBitmap? {
        val bytes = store.thumbnails.get(item.id) ?: return null
        val length = java.nio.ByteBuffer.wrap(bytes).long
        if (length > 0) durations[item.id] = length
        return android.graphics.BitmapFactory.decodeByteArray(bytes, 8, bytes.size - 8)?.asImageBitmap()
    }

    /** Makes the tile from the whole file and saves it, encrypted. */
    suspend fun make(context: android.content.Context, store: PrivateSpaceStore, item: PrivateSpaceStore.Item): ImageBitmap? {
        val image = decodePrivate(context, store, item, 480) ?: return null
        val out = java.io.ByteArrayOutputStream()
        java.io.DataOutputStream(out).writeLong(durations[item.id] ?: 0L)
        val bitmap = image.asAndroidBitmap()
        bitmap.compress(if (bitmap.hasAlpha()) android.graphics.Bitmap.CompressFormat.PNG
            else android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
        store.thumbnails.put(item.id, out.toByteArray())
        return image
    }
}

@Composable
fun PrivateSpaceScreen(
    onRestoreToLumora: (PrivateSpaceStore.Album, List<Uri>) -> Unit,
    onClose: () -> Unit,
    galleryPhotos: List<GalleryPhoto> = emptyList(),
    incoming: List<GalleryPhoto> = emptyList(),
    incomingFromShare: Boolean = false,
    onIncomingHandled: () -> Unit = {},
    onOriginalsChanged: () -> Unit = {},
    /** Drives the way in from the gallery; [ready] turns true once that has finished. */
    reveal: PrivateReveal? = null,
    ready: Boolean = true
) {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()
    val store = remember { PrivateSpaceStore(context) }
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
            store.thumbnails.forgetKey()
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

    // Android's unlock prompt waits for the way in to finish, so it doesn't cover the animation.
    var asked by remember { mutableStateOf(false) }
    LaunchedEffect(ready) { if (ready && !asked) { asked = true; unlock() } }
    BackHandler(onBack = onClose)

    SideEffect { reveal?.unlocked = unlocked }

    Box(Modifier.fillMaxSize().background(LumoraColors.Background)) {
        // Behind the content and up under the status bar, where the page has just left.
        if (!unlocked && reveal != null) PullWater(reveal)
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        if (!unlocked) LockedView(availability, lockError, onUnlock = ::unlock, onClose = onClose,
            onOpenSettings = { context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS)) }, reveal = reveal)
        else {
            // Made here, inside the unlocked branch, so its pictures are gone the moment Private Space locks.
            val albumZoom = rememberAlbumZoom(remember {
                context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE).getBoolean("motion_screens", true)
            })
            AlbumZoomHost(albumZoom, Modifier.fillMaxSize()) {
                UnlockedPrivateSpace(store, onRestoreToLumora,
                    onLock = { unlocked = false; PrivateThumbnails.cache.evictAll(); store.thumbnails.forgetKey() }, onClose = onClose,
                    galleryPhotos = galleryPhotos, incoming = incoming, incomingFromShare = incomingFromShare,
                    onIncomingHandled = onIncomingHandled, onOriginalsChanged = onOriginalsChanged)
            }
        }
        }
    }
}

/**
 * What the Water pull uncovers: the locked screen itself, so it is already in place when the page
 * has slid away. It holds nothing private.
 */
@Composable
fun PrivatePullBackdrop(reveal: PrivateReveal) {
    Box(Modifier.fillMaxSize().background(LumoraColors.Background).clearAndSetSemantics {}) {
        PullWater(reveal)
        Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
            LockedView(PrivateSpaceLock.Availability.Ready, null, onUnlock = {}, onClose = {}, onOpenSettings = {}, reveal = reveal)
        }
    }
}

@Composable
private fun LockedView(
    availability: PrivateSpaceLock.Availability,
    error: String?,
    onUnlock: () -> Unit,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    reveal: PrivateReveal? = null
) {
    // On the way in, the words and buttons wait until the page is almost there.
    val detail = Modifier.graphicsLayer { alpha = reveal?.let { PrivatePullMath.detail(it.open.value) } ?: 1f }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(8.dp).then(detail)) {
            IconButton(onClick = onClose) { Icon(Icons.Rounded.Close, "Close", tint = LumoraColors.TextPrimary) }
        }
        Column(Modifier.fillMaxSize().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            LockBadge(reveal)
            Column(Modifier.fillMaxWidth().then(detail), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(20.dp))
            Text("Private Space", color = LumoraColors.TextPrimary, fontSize = 24.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold)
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
}

/**
 * The locked screen's lock. On the way in it starts where the pull is (in the uncovered strip, or
 * as the Fill tile itself) and travels to its place, growing as it goes.
 */
@Composable
private fun LockBadge(reveal: PrivateReveal?) {
    val hot by remember(reveal) {
        derivedStateOf { reveal != null && reveal.style == PrivatePullStyle.Water && reveal.armed && reveal.open.value < 0.25f }
    }
    // Fill: how much the badge still looks like the tile it came from (1) rather than the lock (0).
    val tile by remember(reveal) {
        derivedStateOf {
            if (reveal != null && reveal.style == PrivatePullStyle.Fill && reveal.fromPull) 1f - reveal.open.value.coerceIn(0f, 1f) else 0f
        }
    }
    val opened = reveal != null && reveal.armed && tile > 0.5f
    // Water: the lock floats bare in the water while pulling; its circle comes in as the page leaves.
    val disc by remember(reveal) {
        derivedStateOf {
            if (reveal != null && reveal.style == PrivatePullStyle.Water) (reveal.open.value * 2f).coerceIn(0f, 1f) else 1f
        }
    }
    val statusTop = WindowInsets.statusBars.getTop(LocalDensity.current).toFloat()
    Box(Modifier.size(88.dp).onGloballyPositioned { reveal?.lockRestY = it.positionInRoot().y + it.size.height / 2f }) {
        Box(Modifier.fillMaxSize().graphicsLayer {
            clip = true
            shape = CircleShape
            val state = reveal ?: return@graphicsLayer
            val open = state.open.value
            if (open >= 1f) return@graphicsLayer
            val asTile = state.style == PrivatePullStyle.Fill && state.fromPull
            // The tile's 22dp corners at this size, rounding off into the lock's circle.
            if (asTile) shape = RoundedCornerShape(27.dp.toPx() + (44.dp.toPx() - 27.dp.toPx()) * open)
            val rest = state.lockRestY
            if (rest <= 0f) { alpha = 0f; return@graphicsLayer }
            val y: Float
            val from: Float
            if (state.style == PrivatePullStyle.Water) {
                val offset = state.pageOffset(this)
                y = PrivatePullMath.sheetLockY(offset, state.height.toFloat(), rest, statusTop)
                from = 0.45f + 0.2f * state.pull.value.coerceIn(0f, 1f)
                // It appears once the uncovered space is tall enough to hold it.
                if (open == 0f) alpha = ((offset - 40.dp.toPx()) / 40.dp.toPx()).coerceIn(0f, 1f)
            } else {
                y = state.originY(this) + (rest - state.originY(this)) * open
                // The tile's size, popped if it was full when let go.
                from = if (!asTile) 0.5f else if (state.armed) 72f * 1.12f / 88f else 72f / 88f
            }
            translationY = y - rest
            val scale = from + (1f - from) * open
            scaleX = scale; scaleY = scale
        }.background(if (hot) LumoraColors.Accent
            else lerp(LumoraColors.SurfaceHigh, LumoraColors.Accent, tile).copy(alpha = disc)),
            contentAlignment = Alignment.Center) {
            Icon(if (hot || opened) Icons.Rounded.LockOpen else Icons.Rounded.Lock, null,
                tint = if (hot) LumoraColors.OnAccent else lerp(LumoraColors.Accent, LumoraColors.OnAccent, tile),
                modifier = Modifier.size(40.dp))
        }
    }
}

private sealed interface PrivateView {
    data object Home : PrivateView
    data class Encrypted(val album: PrivateSpaceStore.Album) : PrivateView
    data class HiddenStored(val id: String) : PrivateView
    /** Picking normal photos to encrypt; [target] null means "choose the album afterwards". */
    data class Picker(val target: PrivateSpaceStore.Album?) : PrivateView
    data object Settings : PrivateView
    /** Choosing an encrypted album's cover. */
    data class Cover(val album: PrivateSpaceStore.Album) : PrivateView
}

/** What to move out of Private Space: a whole album, or only [itemIds] from it. */
private data class MoveOut(val album: PrivateSpaceStore.Album, val itemIds: Set<String>? = null) {
    val count: Int get() = itemIds?.size ?: album.itemCount
}

/** Photos waiting for the owner to choose which private album they go into. */
private data class PendingAdd(val photos: List<GalleryPhoto>, val fromShare: Boolean)

/** Originals Android has been asked to delete after they were encrypted and verified. */
private data class PendingOriginals(val albumName: String, val added: Int, val requested: List<Uri>, val alsoKept: Int, val directDeleted: Int)

@Composable
private fun UnlockedPrivateSpace(
    store: PrivateSpaceStore,
    onRestoreToLumora: (PrivateSpaceStore.Album, List<Uri>) -> Unit,
    onLock: () -> Unit,
    onClose: () -> Unit,
    galleryPhotos: List<GalleryPhoto>,
    incoming: List<GalleryPhoto>,
    incomingFromShare: Boolean,
    onIncomingHandled: () -> Unit,
    onOriginalsChanged: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val hiddenStore = remember { HiddenSpaceStore(context) }
    var hiddenStorageAlbums by remember { mutableStateOf<List<HiddenSpaceStore.Album>>(emptyList()) }
    var deleteHiddenTarget by remember { mutableStateOf<HiddenSpaceStore.Album?>(null) }
    var albums by remember { mutableStateOf<List<PrivateSpaceStore.Album>>(emptyList()) }
    // Each album's cover item, shown (decrypted in memory) only here inside unlocked Private Space.
    var covers by remember { mutableStateOf<Map<String, PrivateSpaceStore.Item>>(emptyMap()) }
    var view by remember { mutableStateOf<PrivateView>(PrivateView.Home) }
    val hapticView = androidx.compose.ui.platform.LocalView.current
    var progress by remember { mutableStateOf<String?>(null) }
    var progressFraction by remember { mutableFloatStateOf(0f) }
    var notice by remember { mutableStateOf<String?>(null) }
    var showImportChoice by remember { mutableStateOf(false) }
    var restoreConfirm by remember { mutableStateOf<MoveOut?>(null) }
    var decryptTarget by remember { mutableStateOf<MoveOut?>(null) }
    var renameTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var deleteTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var actionsFor by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var hiddenActionsFor by remember { mutableStateOf<HiddenSpaceStore.Album?>(null) }
    var chooseAlbumFor by remember { mutableStateOf<PendingAdd?>(null) }
    var newAlbumFor by remember { mutableStateOf<PendingAdd?>(null) }
    var pendingOriginals by remember { mutableStateOf<PendingOriginals?>(null) }
    var addPhotosEnabled by remember { mutableStateOf(PrivateSpaceSettings.addPhotosEnabled(context)) }
    val albumZoom = LocalAlbumZoom.current
    // Kept here so the list is where it was when an album shrinks back into its row.
    val homeList = rememberLazyListState()

    suspend fun reload() {
        albums = withContext(Dispatchers.IO) { runCatching { store.albums() }.getOrDefault(emptyList()) }
        covers = withContext(Dispatchers.IO) { runCatching { store.coverItems() }.getOrDefault(emptyMap()) }
        hiddenStorageAlbums = withContext(Dispatchers.IO) { runCatching { hiddenStore.albums() }.getOrDefault(emptyList()) }
    }

    LaunchedEffect(Unit) {
        reload()
        if (hiddenStorageAlbums.isNotEmpty()) {
            // Unencrypted Hidden Space is retired: encrypt each album, verify it, then remove the plaintext copy.
            PrivateSpaceGuard.busy = true
            var moved = 0
            var failed = 0
            for (legacy in hiddenStorageAlbums) {
                progress = "Encrypting ${legacy.name}…"
                progressFraction = 0f
                val ok = withContext(Dispatchers.IO) {
                    runCatching {
                        val photos = hiddenStore.photos(legacy.id)
                        if (photos.size != legacy.itemCount) return@runCatching false
                        if (photos.isNotEmpty()) {
                            store.importGalleryAlbum(legacy.name, photos) { done, total, _ ->
                                progressFraction = done / total.coerceAtLeast(1).toFloat()
                            }
                        }
                        hiddenStore.deleteAlbum(legacy.id)
                        true
                    }.getOrDefault(false)
                }
                if (ok) moved++ else failed++
            }
            progress = null
            PrivateSpaceGuard.busy = false
            notice = when {
                failed > 0 -> "Encrypted $moved unencrypted albums. $failed couldn't be encrypted yet and were left as they were."
                moved > 0 -> "Encrypted $moved albums that were stored without encryption."
                else -> null
            }
            reload()
        }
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

    // Saves any missing tiles ahead of time, so scrolling finds them ready. Stops when Private Space locks.
    LaunchedEffect(albums, progress == null) {
        if (progress != null || albums.isEmpty()) return@LaunchedEffect
        withContext(Dispatchers.IO) {
            val all = runCatching { albums.flatMap { store.items(it.id) } }.getOrNull() ?: return@withContext
            store.thumbnails.keepOnly(all.mapTo(HashSet()) { it.id })
            all.forEach { item ->
                ensureActive()
                if (!store.thumbnails.has(item.id))
                    PrivateThumbnails.gate.withPermit { runCatching { PrivateThumbnails.make(context, store, item) } }
            }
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

    // After items leave an open album, show it with its new count, or go home if it's gone.
    fun refreshOpenAlbum(albumId: String) {
        (view as? PrivateView.Encrypted)?.takeIf { it.album.id == albumId }?.let {
            view = albums.firstOrNull { a -> a.id == albumId }?.let { a -> PrivateView.Encrypted(a) } ?: PrivateView.Home
        }
    }

    val restoreToLumora: (MoveOut) -> Unit = { target ->
        val album = target.album
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Moving out of Private Space…"
            progressFraction = 0f
            try {
                val outcome = withContext(Dispatchers.IO) {
                    store.restoreAlbumToMediaStore(album.id, target.itemIds) { done, total ->
                        progress = "Moving ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                val restoredAlbum = outcome.album
                val uris = outcome.uris
                reload()
                refreshOpenAlbum(album.id)
                onRestoreToLumora(restoredAlbum, uris)
                val where = outcome.folders.singleOrNull()?.let { " They're in $it." } ?: ""
                val skipped = if (outcome.skipped > 0) " ${outcome.skipped} were already there as exact copies, so Lumora didn't copy them again." else ""
                notice = (if (target.itemIds == null) restoredAlbum.name + " is out of Private Space and back in your galleries."
                    else "${uris.size} items are out of Private Space and back in your galleries.") + where + skipped
            } catch (error: Throwable) {
                notice = error.message ?: "Moving out failed. The album is still safe in Private Space."
            } finally {
                progress = null
                PrivateSpaceGuard.busy = false
            }
        }
    }

    val decryptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        PrivateSpaceGuard.systemScreenOpen = false
        val target = decryptTarget
        decryptTarget = null
        if (uri == null || target == null) return@rememberLauncherForActivityResult
        val album = target.album
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Decrypting…"
            progressFraction = 0f
            try {
                val outcome = withContext(Dispatchers.IO) {
                    store.decryptAlbum(album.id, uri, target.itemIds) { done, total ->
                        progress = "Decrypting ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }
                }
                reload()
                refreshOpenAlbum(album.id)
                notice = if (target.itemIds != null) {
                    if (outcome.failed == 0) "${outcome.restored} items are out of Private Space, in the folder you picked."
                    else "${outcome.restored} items moved out. ${outcome.failed} couldn't be written and checked, so they stay in Private Space."
                } else if (outcome.encryptedRemoved) "${album.name} is decrypted. Its ${outcome.restored} items are back in the folder you picked."
                else "${outcome.failed} items couldn't be written and checked, so ${album.name} stays encrypted. Nothing was lost."
            } catch (error: Throwable) {
                notice = error.message ?: "Decrypting failed. The album is still encrypted."
            } finally {
                progress = null
                PrivateSpaceGuard.busy = false
            }
        }
    }

    // Photos selected in the gallery or shared from another app arrive here once unlocked.
    LaunchedEffect(incoming) {
        if (incoming.isNotEmpty() && addPhotosEnabled) {
            chooseAlbumFor = PendingAdd(incoming, incomingFromShare)
            onIncomingHandled()
        }
    }

    val originalsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        PrivateSpaceGuard.systemScreenOpen = false
        val pending = pendingOriginals
        pendingOriginals = null
        if (pending == null) return@rememberLauncherForActivityResult
        scope.launch {
            val approved = result.resultCode == android.app.Activity.RESULT_OK
            val removed = if (!approved) 0 else withContext(Dispatchers.IO) {
                pending.requested.count { uri ->
                    runCatching {
                        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { it.moveToFirst() } ?: true
                    }.getOrDefault(true).not()
                }
            }
            val deleted = pending.directDeleted + removed
            val kept = pending.alsoKept + (pending.requested.size - removed)
            notice = when {
                !approved -> "Added ${pending.added} items to ${pending.albumName}. You didn't allow removing the originals, so they're still in your galleries."
                kept == 0 -> "Added ${pending.added} items to ${pending.albumName}. The originals are gone from every gallery."
                else -> "Added ${pending.added} items to ${pending.albumName}. $deleted originals were removed and $kept were kept."
            }
            onOriginalsChanged()
        }
    }

    /**
     * Encrypts [sources] into [target] (or a new album called [newName]), verifies every copy,
     * then asks Android to remove only originals whose bytes still match their encrypted copy.
     * Nothing is ever decrypted to shared storage here.
     */
    fun addPhotos(target: PrivateSpaceStore.Album?, newName: String?, sources: List<GalleryPhoto>, fromShare: Boolean) {
        if (sources.isEmpty()) return
        scope.launch {
            PrivateSpaceGuard.busy = true
            progress = "Encrypting…"
            progressFraction = 0f
            try {
                val onProgress: (Int, Int, String) -> Unit = { done, total, phase ->
                    progress = "$phase ${minOf(done + 1, total)} of $total"
                    progressFraction = done / total.coerceAtLeast(1).toFloat()
                }
                val result = withContext(Dispatchers.IO) {
                    if (target != null) store.addToAlbum(target.id, sources, onProgress)
                    else store.importGalleryAlbum(newName?.trim()?.take(80)?.ifBlank { null } ?: "Private album", sources, onProgress = onProgress)
                }
                reload()
                (view as? PrivateView.Encrypted)?.let { current -> if (current.album.id == result.album.id) view = PrivateView.Encrypted(result.album) }
                progress = "Checking originals before removal…"
                val safeMediaUris = if (Build.VERSION.SDK_INT >= 30) withContext(Dispatchers.IO) { store.verifiedMediaStoreSources(result).distinct() } else emptyList()
                // Files shared from other apps belong to those apps, so only media-library originals are ever removed.
                val direct = if (fromShare) PrivateSpaceStore.DeleteResult(0, result.verifiedSources.count { it.uri !in safeMediaUris })
                else withContext(Dispatchers.IO) {
                    store.deleteVerifiedGallerySources(result, onProgress = { done, total ->
                        progress = "Removing originals ${done + 1} of $total"
                        progressFraction = done / total.coerceAtLeast(1).toFloat()
                    }, skipUris = safeMediaUris.toSet())
                }
                val added = result.verifiedSources.size
                hapticView.performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY)
                if (Build.VERSION.SDK_INT >= 30 && safeMediaUris.isNotEmpty()) {
                    val request = withContext(Dispatchers.IO) {
                        android.provider.MediaStore.createDeleteRequest(context.contentResolver, safeMediaUris)
                    }
                    pendingOriginals = PendingOriginals(result.album.name, added, safeMediaUris, direct.kept, direct.deleted)
                    PrivateSpaceGuard.systemScreenOpen = true
                    originalsLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                } else {
                    notice = when {
                        direct.kept == 0 -> "Added $added items to ${result.album.name}. The originals are gone from every gallery."
                        fromShare -> "Added $added items to ${result.album.name}. The files you shared are still in the app they came from."
                        else -> "Added $added items to ${result.album.name}. ${direct.kept} originals were kept because Android or their app didn't allow removing them."
                    }
                    onOriginalsChanged()
                }
            } catch (error: Throwable) {
                notice = error.message ?: "Adding failed. Nothing was changed."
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

    // Closing or locking cancels the running job part way, so ask first.
    var leaving by remember { mutableStateOf<(() -> Unit)?>(null) }
    fun leave(action: () -> Unit) { if (progress != null) leaving = action else action() }
    BackHandler(enabled = progress != null) { leaving = onClose }
    LaunchedEffect(progress == null) { if (progress == null) leaving = null }
    leaving?.let { action ->
        AlertDialog(
            onDismissRequest = { leaving = null },
            title = { Text("Stop before it finishes?") },
            text = { Text("Private Space is still working. If you stop now, the items not done yet stay where they are, " +
                "and originals already copied may still show in galleries.") },
            confirmButton = { TextButton(onClick = { leaving = null; action() }) { Text("Stop", color = LumoraColors.Danger) } },
            dismissButton = { TextButton(onClick = { leaving = null }) { Text("Keep going") } }
        )
    }

    when (val current = view) {
        is PrivateView.Encrypted -> {
            EncryptedAlbumView(store, current.album,
                onBack = { albumZoom.closeFrom { view = PrivateView.Home } },
                onLock = { leave(onLock) },
                busy = progress != null, progress = progress, progressFraction = progressFraction, notice = notice,
                onDismissNotice = { notice = null },
                onAddPhotos = if (addPhotosEnabled) ({ view = PrivateView.Picker(current.album) }) else null,
                onMoveOut = { ids -> restoreConfirm = MoveOut(current.album, ids) },
                onSetCover = { item ->
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { store.setCover(current.album.id, item.id) } }
                        reload()
                        notice = "Album cover set."
                    }
                })
            restoreConfirm?.let { target ->
                MoveOutSheet(target, enabled = progress == null,
                    onDismiss = { restoreConfirm = null },
                    onMoveBack = { restoreConfirm = null; restoreToLumora(target) },
                    onChooseFolder = {
                        restoreConfirm = null
                        decryptTarget = target
                        PrivateSpaceGuard.systemScreenOpen = true
                        decryptPicker.launch(null)
                    })
            }
            return
        }
        is PrivateView.Picker -> {
            GalleryPickerView(galleryPhotos, current.target?.name,
                onCancel = { view = current.target?.let { PrivateView.Encrypted(it) } ?: PrivateView.Home },
                onDone = { picked ->
                    val target = current.target
                    if (target != null) {
                        view = PrivateView.Encrypted(target)
                        addPhotos(target, null, picked, fromShare = false)
                    } else {
                        view = PrivateView.Home
                        chooseAlbumFor = PendingAdd(picked, fromShare = false)
                    }
                })
            return
        }
        is PrivateView.Cover -> {
            val album = current.album
            var items by remember(album.id) { mutableStateOf<List<PrivateSpaceStore.Item>?>(null) }
            LaunchedEffect(album.id) { items = withContext(Dispatchers.IO) { runCatching { store.sortedItems(album.id) }.getOrDefault(emptyList()) } }
            val loaded = items
            if (loaded == null) Box(Modifier.fillMaxSize().background(LumoraColors.Background), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            else {
                val coverId = albums.firstOrNull { it.id == album.id }?.coverItemId
                fun finish(itemId: String?, message: String) {
                    view = PrivateView.Home
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { store.setCover(album.id, itemId) } }
                        reload()
                        notice = message
                    }
                }
                CoverPickerScreen(album.name, loaded, keyOf = { it.id }, nameOf = { it.name },
                    currentKey = coverId ?: covers[album.id]?.id, chosen = coverId != null,
                    onPick = { item -> finish(item.id, "Album cover set for ${album.name}.") },
                    onUseDefault = { finish(null, "${album.name} shows its newest item as cover again.") },
                    onClose = { view = PrivateView.Home }) { item ->
                    EncryptedThumbnail(store, item, Modifier)
                }
            }
            return
        }
        PrivateView.Settings -> {
            PrivateSettingsView(addPhotosEnabled, onAddPhotosChange = { on ->
                addPhotosEnabled = on
                PrivateSpaceSettings.setAddPhotosEnabled(context, on)
            }, onBack = { view = PrivateView.Home })
            return
        }
        is PrivateView.HiddenStored -> {
            val album = hiddenStorageAlbums.firstOrNull { it.id == current.id }
            if (album != null) {
                HiddenStoredAlbumView(hiddenStore, album,
                    onBack = { albumZoom.closeFrom { view = PrivateView.Home } })
                return
            }
            view = PrivateView.Home
        }
        PrivateView.Home -> Unit
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { leave(onClose) }) { Icon(Icons.Rounded.Close, "Close Private Space", tint = LumoraColors.TextPrimary) }
            Column(Modifier.weight(1f).padding(start = 4.dp)) {
                Text("Private Space", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold)
                Text("Encrypted · hidden from every gallery, Lumora included · locks when you leave", color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
            IconButton(onClick = { view = PrivateView.Settings }) { Icon(Icons.Rounded.Settings, "Private Space settings", tint = LumoraColors.TextPrimary) }
            IconButton(onClick = { leave(onLock) }) { Icon(Icons.Rounded.Lock, "Lock now", tint = LumoraColors.Accent) }
        }
        Box(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.fillMaxSize(), state = homeList,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 12.dp, bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                // One filled button: Add photos when it is switched on, otherwise Add a folder.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val wide = Modifier.weight(1f).height(48.dp)
                    val folder: @Composable RowScope.() -> Unit = {
                        Icon(Icons.Rounded.CreateNewFolder, null); Spacer(Modifier.width(8.dp)); Text("Add a folder")
                    }
                    if (addPhotosEnabled) {
                        Button(onClick = { view = PrivateView.Picker(null) }, enabled = progress == null, modifier = wide) {
                            Icon(Icons.Rounded.AddPhotoAlternate, null); Spacer(Modifier.width(8.dp)); Text("Add photos")
                        }
                        FilledTonalButton(onClick = { showImportChoice = true }, enabled = progress == null, modifier = wide, content = folder)
                    } else Button(onClick = { showImportChoice = true }, enabled = progress == null, modifier = wide, content = folder)
                }
            }
            progress?.let { text ->
                item {
                    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(14.dp)) {
                        ProgressWithTile(text, progressFraction)
                    }
                }
            }
            notice?.let { text ->
                item {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(start = 14.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(text, color = LumoraColors.Teal, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
                        IconButton(onClick = { notice = null }) { Icon(Icons.Rounded.Close, "Dismiss", tint = LumoraColors.TextMuted) }
                    }
                }
            }
            item { SectionLabel("Encrypted albums") }
            if (albums.isEmpty()) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.EnhancedEncryption, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(48.dp))
                        Spacer(Modifier.height(12.dp))
                        Text("Add a folder to encrypt it. Once every file is checked, the originals are removed so they don't show in any gallery.",
                            color = LumoraColors.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
                    }
                }
            }
            items(albums, key = { it.id }) { album ->
                val coverItem = covers[album.id]
                val coverContent: (@Composable () -> Unit)? =
                    if (coverItem == null) null else ({ EncryptedThumbnail(store, coverItem, Modifier, showBadge = false) })
                PrivateRow(
                    icon = Icons.Rounded.Folder,
                    title = album.name,
                    subtitle = mediaCountText(album.itemCount - album.videoCount, album.videoCount),
                    coverContent = coverContent,
                    zoomId = "private:${album.id}",
                    onClick = { view = PrivateView.Encrypted(album) },
                    onMenu = { actionsFor = album }
                )
            }
            if (hiddenStorageAlbums.isNotEmpty()) {
                item { SectionLabel("Not encrypted yet") }
                item {
                    Text("These were moved here before Private Space was encryption-only. Lumora encrypts them each time you open Private Space; " +
                        "anything listed here couldn't be encrypted yet and stays untouched.",
                        color = LumoraColors.TextSecondary, fontSize = 12.sp)
                }
            }
            items(hiddenStorageAlbums, key = { "hidden-storage:${it.id}" }) { album ->
                PrivateRow(
                    icon = Icons.Rounded.VisibilityOff,
                    title = album.name,
                    subtitle = "${album.itemCount} items · not encrypted",
                    zoomId = "private-hidden:${album.id}",
                    onClick = { view = PrivateView.HiddenStored(album.id) },
                    onMenu = { hiddenActionsFor = album }
                )
            }
        }
        TimelineScroller(rememberListSource(homeList))
        }
    }

    actionsFor?.let { album ->
        ActionSheet(album.name, onDismiss = { actionsFor = null }, fullHeight = true) {
            fun row(action: () -> Unit): () -> Unit = { actionsFor = null; action() }
            SheetRow(Icons.Rounded.Edit, "Rename", onClick = row { renameTarget = album })
            if (album.itemCount > 0) SheetRow(Icons.Rounded.Wallpaper, "Change cover", onClick = row { view = PrivateView.Cover(album) })
            SheetRow(Icons.Rounded.LockOpen, "Move out of Private Space", enabled = progress == null,
                onClick = row { restoreConfirm = MoveOut(album) })
            SheetRow(Icons.Rounded.DeleteOutline, "Delete for good", LumoraColors.Danger, onClick = row { deleteTarget = album })
        }
    }

    hiddenActionsFor?.let { album ->
        ActionSheet(album.name, onDismiss = { hiddenActionsFor = null }) {
            SheetRow(Icons.Rounded.DeleteOutline, "Delete for good", LumoraColors.Danger,
                onClick = { hiddenActionsFor = null; deleteHiddenTarget = album })
        }
    }

    chooseAlbumFor?.let { pending ->
        ChoosePrivateAlbumScreen(store, albums, covers, pending,
            onDismiss = { chooseAlbumFor = null },
            onPick = { album -> chooseAlbumFor = null; addPhotos(album, null, pending.photos, pending.fromShare) },
            onNew = { chooseAlbumFor = null; newAlbumFor = pending })
    }

    newAlbumFor?.let { pending ->
        NameDialog("New private album", "", "Encrypt", onDismiss = { newAlbumFor = null }) { name ->
            newAlbumFor = null
            addPhotos(null, name, pending.photos, pending.fromShare)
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

    restoreConfirm?.let { target ->
        MoveOutSheet(target, enabled = progress == null,
            onDismiss = { restoreConfirm = null },
            onMoveBack = { restoreConfirm = null; restoreToLumora(target) },
            onChooseFolder = {
                restoreConfirm = null
                decryptTarget = target
                PrivateSpaceGuard.systemScreenOpen = true
                decryptPicker.launch(null)
            })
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
                    "To keep them, move the album out of Private Space instead.")
            },
            confirmButton = {
                TextButton(onClick = {
                    deleteTarget = null
                    scope.launch { withContext(Dispatchers.IO) { store.deleteAlbum(album.id) }; reload() }
                }) { Text("Delete ${itemsCount(album.itemCount)} for good", color = LumoraColors.Danger) }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = { deleteTarget = null }) { Text("Cancel") }
                    TextButton(onClick = { deleteTarget = null; restoreConfirm = MoveOut(album) }) { Text("Move out") }
                }
            }
        )
    }
}

@Composable
private fun PrivateRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    subtitle: String,
    cover: Uri? = null,
    coverContent: (@Composable () -> Unit)? = null,
    zoomId: String,
    onClick: () -> Unit,
    onMenu: () -> Unit
) {
    val zoom = LocalAlbumZoom.current
    val press = remember { MutableInteractionSource() }
    Row(Modifier.albumZoomOrigin(zoomId).pressShrink(press).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .clickable(interactionSource = press, indication = LocalIndication.current) { zoom.openFrom(zoomId, onClick) }
        .padding(start = 12.dp, top = 10.dp, bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(52.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            when {
                coverContent != null -> coverContent()
                cover != null -> AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else -> Icon(icon, null, tint = LumoraColors.Accent)
            }
        }
        Column(Modifier.weight(1f).padding(start = 14.dp)) {
            Text(title, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        IconButton(onClick = onMenu) { Icon(Icons.Rounded.MoreVert, "Options for $title", tint = LumoraColors.TextMuted) }
    }
}

@Composable
private fun HiddenStoredAlbumView(store: HiddenSpaceStore, album: HiddenSpaceStore.Album, onBack: () -> Unit) {
    val photos = remember(album.id) { store.photos(album.id) }
    var viewing by remember { mutableStateOf<GalleryPhoto?>(null) }
    val locator = remember { ThumbnailLocator() }
    val gridState = rememberLazyGridState()
    val viewerPrefs = rememberViewerPrefs()
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar(album.name, "${album.itemCount} items · not encrypted", onBack)
        if (photos.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Text("No readable files in this hidden album.", color = LumoraColors.TextSecondary)
            }
        } else {
            Box(Modifier.fillMaxSize()) {
            LazyVerticalGrid(GridCells.Fixed(3), state = gridState,
                modifier = Modifier.fillMaxSize().thumbnailSource(locator, gridState) { key -> photos.indexOfFirst { it.key == key }.takeIf { it >= 0 } },
                contentPadding = PaddingValues(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                items(photos, key = { it.key }) { photo ->
                    Box {
                        AsyncImage(photo.uri, photo.name, Modifier.fillMaxWidth().aspectRatio(1f)
                            .clip(RoundedCornerShape(4.dp)).clickable { viewing = photo }, contentScale = ContentScale.Crop,
                            onSuccess = { state -> locator.rememberThumbnail(photo.key, state.result.memoryCacheKey) })
                        if (photo.isVideo) VideoDurationBadge(rememberVideoDuration(photo), Modifier.align(Alignment.BottomEnd).padding(5.dp))
                    }
                }
            }
            TimelineScroller(rememberGridSource(gridState))
            }
        }
    }
    viewing?.let { photo ->
        PhotoViewer(photos, photo.key, dragToCloseDirection = viewerPrefs.dismissDirection, locator = locator,
            animate = viewerPrefs.animate, onClose = { viewing = null })
    }
}

@Composable
private fun PrivateTopBar(title: String, subtitle: String, onBack: () -> Unit, actions: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
        Column(Modifier.weight(1f).padding(start = 4.dp)) {
            Text(title, color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 13.sp)
        }
        actions()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun EncryptedAlbumView(
    store: PrivateSpaceStore,
    album: PrivateSpaceStore.Album,
    onBack: () -> Unit,
    onLock: () -> Unit,
    busy: Boolean,
    progress: String?,
    progressFraction: Float,
    notice: String?,
    onDismissNotice: () -> Unit,
    onAddPhotos: (() -> Unit)?,
    onMoveOut: (Set<String>) -> Unit,
    onSetCover: (PrivateSpaceStore.Item) -> Unit
) {
    val context = LocalContext.current
    var items by remember { mutableStateOf<List<PrivateSpaceStore.Item>?>(null) }
    // When each item came into Private Space (its encrypted file's time) and its size, for the sort menu.
    var addedById by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var sizeById by remember { mutableStateOf<Map<String, Long>>(emptyMap()) }
    var openIndex by remember { mutableIntStateOf(-1) }
    val selected = remember(album.id) { mutableStateListOf<String>() }
    val gridSort = GridSortSetting.current(context)
    val locator = remember { ThumbnailLocator() }
    val gridState = rememberLazyGridState()
    LaunchedEffect(album.id, album.itemCount) {
        items = withContext(Dispatchers.IO) { store.sortedItems(album.id) }
        selected.retainAll(items.orEmpty().map { it.id }.toSet())
        // Older albums don't know when each item was taken: work it out once, then sort again.
        if (items.orEmpty().any { it.dateSeconds <= 0L }) {
            val filled = withContext(Dispatchers.IO) { runCatching { store.fillMissingDates(album.id) }.getOrDefault(0) }
            if (filled > 0) items = withContext(Dispatchers.IO) { store.sortedItems(album.id) }
        }
        val loaded = items.orEmpty()
        withContext(Dispatchers.IO) {
            loaded.associate { it.id to it.file.lastModified() / 1000 } to loaded.associate { it.id to (if (it.size > 0) it.size else it.file.length()) }
        }.let { (added, sizes) -> addedById = added; sizeById = sizes }
    }
    val accessors = remember(addedById, sizeById) {
        GridSort.Accessors<PrivateSpaceStore.Item>(
            added = { addedById[it.id] ?: it.dateSeconds },
            captured = { it.dateSeconds },
            name = { it.name },
            size = { sizeById[it.id] ?: it.size }
        )
    }
    val list = remember(items, gridSort, accessors) { items?.let { gridSort.sort(it, accessors) } }
    // The viewer opens over the album, so each item can grow out of its tile and shrink back.
    if (list != null && openIndex in list.indices) {
        EncryptedViewer(store, list, openIndex, locator,
            onMoveOut = { item -> openIndex = -1; onMoveOut(setOf(item.id)) },
            onSetCover = onSetCover,
            onClose = { openIndex = -1 })
    }
    BackHandler(onBack = { if (selected.isNotEmpty()) selected.clear() else onBack() })
    Column(Modifier.fillMaxSize()) {
        if (selected.isNotEmpty()) Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { selected.clear() }) { Icon(Icons.Rounded.Close, "Cancel selection", tint = LumoraColors.TextPrimary) }
            Text("${selected.size} selected", color = LumoraColors.TextPrimary, fontSize = 18.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
            TextButton(onClick = { selected.clear(); selected.addAll(list.orEmpty().map { it.id }) }) { Text("Select all") }
        } else PrivateTopBar(album.name, "${album.itemCount} encrypted items", onBack) {
            GridSortButton(gridSort) { GridSortSetting.set(context, it) }
            if (onAddPhotos != null) IconButton(onClick = onAddPhotos, enabled = !busy) { Icon(Icons.Rounded.AddPhotoAlternate, "Add photos", tint = LumoraColors.Accent) }
            IconButton(onClick = onLock) { Icon(Icons.Rounded.Lock, "Lock now", tint = LumoraColors.Accent) }
        }
        progress?.let { text ->
            Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.Surface).padding(14.dp)) {
                ProgressWithTile(text, progressFraction)
            }
        }
        notice?.let { text ->
            Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.Surface).padding(start = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(text, color = LumoraColors.Teal, fontSize = 13.sp, modifier = Modifier.weight(1f).padding(vertical = 12.dp))
                IconButton(onClick = onDismissNotice) { Icon(Icons.Rounded.Close, "Dismiss", tint = LumoraColors.TextMuted) }
            }
        }
        if (list == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
            return@Column
        }
        // Date sorts show a header for each day; when the album came from several folders, the
        // header names them (never a place, so nothing is looked up for private photos).
        val days = remember(list, gridSort, accessors) {
            if (!gridSort.field.isDate) null else DayGroups.group(list, { gridSort.dayOf(it, accessors) ?: 0L })
        }
        val severalFolders = remember(list) { list.map { it.relativePath.trim('/').lowercase() }.distinct().size > 1 }
        val indexById = remember(list, days) {
            val map = HashMap<String, Int>(list.size * 2)
            var index = 0
            if (days == null) list.forEach { map[it.id] = index++ }
            else days.forEach { day -> index++; day.items.forEach { map[it.id] = index++ } }
            map
        }
        val keys = remember(list) { list.map { it.id } }
        val positionById = remember(list) { HashMap<String, Int>(list.size * 2).also { m -> list.forEachIndexed { i, it -> m[it.id] = i } } }
        val timeline = rememberPhotoGridSource(gridState,
            remember(list, days) { days?.map { it.items.size }?.toIntArray() ?: intArrayOf(list.size) },
            headers = days != null, labels = rememberTimelineLabels(list, gridSort, accessors))
        Box(Modifier.weight(1f)) {
        LazyVerticalGrid(GridCells.Adaptive(GridTileSize.current(context).dp), state = gridState,
            modifier = Modifier.fillMaxSize().pinchToResizeGrid().thumbnailSource(locator, gridState) { indexById[it] }
                .dragToSelect(gridState, keys, selected, startPadding = 3.dp),
            contentPadding = PaddingValues(3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val tiles: androidx.compose.foundation.lazy.grid.LazyGridScope.(List<PrivateSpaceStore.Item>) -> Unit = { group ->
                items(group, key = { it.id }) { item ->
                    val isSelected = item.id in selected
                    Box {
                        // Long press is handled by the grid (press and slide to select more); screen readers still get it here.
                        EncryptedThumbnail(store, item, Modifier.clickable {
                                if (selected.isNotEmpty()) { if (isSelected) selected.remove(item.id) else selected.add(item.id) }
                                else openIndex = positionById[item.id] ?: -1
                            }.semantics { onLongClick("Select") { if (!isSelected) selected.add(item.id); true } }
                            .graphicsLayer { if (isSelected) { scaleX = 0.88f; scaleY = 0.88f } })
                        if (selected.isNotEmpty()) SelectionCheck(isSelected, Modifier.align(Alignment.TopStart))
                    }
                }
            }
            if (days == null) tiles(list)
            else days.forEachIndexed { i, day ->
                item(span = { GridItemSpan(maxLineSpan) }, key = "day:$i:${day.epochDay}") {
                    DayHeader(day.title, if (severalFolders) privateDayLabel(day.items) else null)
                }
                tiles(day.items)
            }
        }
        TimelineScroller(timeline)
        }
        if (selected.isNotEmpty()) Surface(color = LumoraColors.NavBar) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = 6.dp)) {
                BarAction(Icons.Rounded.LockOpen, "Move out", enabled = !busy) { onMoveOut(selected.toSet()) }
            }
        }
    }
}

@Composable
private fun EncryptedThumbnail(store: PrivateSpaceStore, item: PrivateSpaceStore.Item, modifier: Modifier, showBadge: Boolean = true) {
    val context = LocalContext.current
    var bitmap by remember(item.id) { mutableStateOf(PrivateThumbnails.cache.get(item.id)) }
    var failed by remember(item.id) { mutableStateOf(false) }
    LaunchedEffect(item.id) {
        if (bitmap != null) return@LaunchedEffect
        var loaded = withContext(Dispatchers.IO) { runCatching { PrivateThumbnails.saved(store, item) }.getOrNull() }
        if (loaded == null) {
            // Not saved yet. A tile that only flashes by shouldn't start decrypting a whole file.
            delay(120)
            loaded = PrivateThumbnails.gate.withPermit {
                withContext(Dispatchers.IO) {
                    runCatching { PrivateThumbnails.saved(store, item) ?: PrivateThumbnails.make(context, store, item) }.getOrNull()
                }
            }
        }
        if (loaded != null) { PrivateThumbnails.cache.put(item.id, loaded); bitmap = loaded } else failed = true
    }
    Box(modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(4.dp)).background(LumoraColors.Surface)
        .semantics { contentDescription = item.name }, contentAlignment = Alignment.Center) {
        val image = bitmap
        when {
            image != null -> Image(image, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            failed -> Icon(if (item.isVideo) Icons.Rounded.Movie else Icons.Rounded.BrokenImage, null, tint = LumoraColors.TextMuted)
            else -> CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
        }
        if (item.isVideo && showBadge) {
            VideoDurationBadge(if (bitmap != null) PrivateThumbnails.durations[item.id] ?: 0L else 0L,
                Modifier.align(Alignment.BottomEnd).padding(5.dp))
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
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                ?.takeIf { it > 0 }?.let { PrivateThumbnails.durations[item.id] = it }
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
private fun EncryptedViewer(
    store: PrivateSpaceStore,
    items: List<PrivateSpaceStore.Item>,
    startIndex: Int,
    locator: ThumbnailLocator,
    onMoveOut: (PrivateSpaceStore.Item) -> Unit,
    onSetCover: (PrivateSpaceStore.Item) -> Unit,
    onClose: () -> Unit
) {
    val context = LocalContext.current
    val prefs = rememberViewerPrefs()
    MediaViewer(
        items = items, initialKey = items[startIndex].id,
        keyOf = { it.id }, nameOf = { it.name }, isVideo = { it.isVideo },
        media = { item ->
            // The cached thumbnail shows at once, so the item can animate while the full picture decrypts.
            val thumbnail = remember(item.id) { PrivateThumbnails.cache.get(item.id) }
            var full by remember(item.id) { mutableStateOf<ImageBitmap?>(null) }
            var failed by remember(item.id) { mutableStateOf(false) }
            if (!item.isVideo) LaunchedEffect(item.id) {
                full = withContext(Dispatchers.IO) { runCatching { decodePrivate(context, store, item, 2048) }.getOrNull() }
                failed = full == null
            }
            val bitmap = full ?: thumbnail
            val painter = remember(bitmap) { bitmap?.let { BitmapPainter(it) } ?: ColorPainter(Color.Transparent) }
            ViewerMedia(painter, loading = !item.isVideo && full == null && !failed,
                error = if (failed && thumbnail == null) "Couldn't open this item" else null)
        },
        video = { item, active -> EncryptedVideoPlayer(store, item, active) },
        dragToCloseDirection = prefs.dismissDirection, locator = locator, animate = prefs.animate,
        onMoveOut = onMoveOut,
        onSetCover = onSetCover,
        onClose = onClose
    )
}

/** The photo viewer choices from Lumora's Settings. */
private class ViewerPrefs(val dismissDirection: String, val animate: Boolean)

@Composable
private fun rememberViewerPrefs(): ViewerPrefs {
    val context = LocalContext.current
    return remember {
        val settings = context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE)
        ViewerPrefs(settings.getString("photo_dismiss_direction", "down") ?: "down", settings.getBoolean("motion_photos", true))
    }
}

@Composable
private fun EncryptedVideoPlayer(store: PrivateSpaceStore, item: PrivateSpaceStore.Item, active: Boolean) {
    val context = LocalContext.current
    val gestures = remember { videoGesturesEnabled(context) }
    // Private videos stream through Lumora's decrypting source, never through a file.
    LumoraVideoPlayer(item.id, active, open = { player ->
        store.openVideo(item).also { player.setDataSource(it) }
    }, gestures = gestures)
}

/** The same look as the gallery's "Add to album" screen. Covers are decrypted in memory, like everywhere in here. */
@Composable
private fun ChoosePrivateAlbumScreen(
    store: PrivateSpaceStore,
    albums: List<PrivateSpaceStore.Album>,
    covers: Map<String, PrivateSpaceStore.Item>,
    pending: PendingAdd,
    onDismiss: () -> Unit,
    onPick: (PrivateSpaceStore.Album) -> Unit,
    onNew: () -> Unit
) {
    BackHandler(onBack = onDismiss)
    // Blocks touches from reaching the list underneath.
    Column(Modifier.fillMaxSize().background(LumoraColors.Background)
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        PrivateTopBar("Add ${pending.photos.size} to private album", "Pick an album or make a new one", onDismiss)
        val albumGrid = rememberLazyGridState()
        Box(Modifier.fillMaxSize()) {
        LazyVerticalGrid(
            columns = GridCells.Adaptive(minSize = 104.dp),
            state = albumGrid,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                PickerSectionHeader("Private albums",
                    if (pending.fromShare) "Lumora encrypts and checks each item. Originals in your media library are removed only after you allow it; files from other apps stay in those apps."
                    else "Lumora encrypts and checks each item, then asks Android to remove the originals.")
            }
            item(key = "new") { PickerNewTile("New album", "Encrypted", Icons.Rounded.Add, onNew) }
            items(albums, key = { it.id }) { album -> PrivatePickerTile(store, album, covers[album.id]) { onPick(album) } }
        }
        TimelineScroller(rememberGridSource(albumGrid))
        }
    }
}

@Composable
private fun PrivatePickerTile(store: PrivateSpaceStore, album: PrivateSpaceStore.Album, cover: PrivateSpaceStore.Item?, onClick: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    Column(Modifier.pressShrink(press).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .clickable(interactionSource = press, indication = LocalIndication.current, onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            if (cover != null) EncryptedThumbnail(store, cover, Modifier, showBadge = false)
            else Icon(Icons.Rounded.Folder, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(32.dp))
        }
        Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(album.name, color = LumoraColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(mediaCountText(album.itemCount - album.videoCount, album.videoCount), color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
    }
}

/** Picks normal (unencrypted) photos and videos from the phone to move into Private Space. */
@Composable
private fun GalleryPickerView(
    photos: List<GalleryPhoto>,
    targetName: String?,
    onCancel: () -> Unit,
    onDone: (List<GalleryPhoto>) -> Unit
) {
    val context = LocalContext.current
    val chosen = remember { mutableStateListOf<String>() }
    var folder by remember { mutableStateOf<String?>(null) }
    val folders = remember(photos) { photos.groupBy { it.albumName }.entries.sortedByDescending { it.value.size }.map { it.key }.filter { it.isNotBlank() } }
    // The same order, day headers, tile size and selection look as the gallery's grid.
    val sort = GridSortSetting.current(context)
    val shown = remember(photos, folder, sort) {
        sort.sort(if (folder == null) photos else photos.filter { it.albumName == folder }, GridSort.gallery)
    }
    val days = remember(shown, sort) {
        if (!sort.field.isDate) null else DayGroups.group(shown, { sort.dayOf(it, GridSort.gallery) ?: 0L })
    }
    fun toggle(photo: GalleryPhoto) { if (!chosen.remove(photo.key)) chosen.add(photo.key) }
    BackHandler(onBack = onCancel)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar(if (targetName != null) "Add to $targetName" else "Add photos",
            if (chosen.isEmpty()) "Pick photos and videos to encrypt" else "${chosen.size} selected", onCancel) {
            GridSortButton(sort) { GridSortSetting.set(context, it) }
        }
        if (photos.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text("No photos to show. Allow Lumora to see your photos first.", color = LumoraColors.TextSecondary, textAlign = TextAlign.Center)
            }
            return@Column
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            item { PillChip("All", selected = folder == null) { folder = null } }
            items(folders, key = { it }) { name -> PillChip(name, selected = folder == name) { folder = name } }
        }
        val pickerState = rememberLazyGridState()
        val shownKeys = remember(shown) { shown.map { it.key } }
        val timeline = rememberPhotoGridSource(pickerState,
            remember(shown, days) { days?.map { it.items.size }?.toIntArray() ?: intArrayOf(shown.size) },
            headers = days != null, labels = rememberTimelineLabels(shown, sort, GridSort.gallery))
        Box(Modifier.weight(1f)) {
        LazyVerticalGrid(GridCells.Adaptive(GridTileSize.current(context).dp), state = pickerState,
            contentPadding = PaddingValues(3.dp),
            modifier = Modifier.fillMaxSize().pinchToResizeGrid().dragToSelect(pickerState, shownKeys, chosen, startPadding = 3.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            val tiles: androidx.compose.foundation.lazy.grid.LazyGridScope.(List<GalleryPhoto>) -> Unit = { group ->
                photoTiles(group, chosen, onOpen = ::toggle, onLongPress = ::toggle, locator = null, cornerLabel = null)
            }
            if (days == null) tiles(shown)
            else days.forEachIndexed { i, day ->
                item(span = { GridItemSpan(maxLineSpan) }, key = "day:$i:${day.epochDay}") {
                    GalleryDayHeader(day.title, day.items, showAlbums = folder == null)
                }
                tiles(day.items)
            }
        }
        TimelineScroller(timeline)
        }
        Button(enabled = chosen.isNotEmpty(), modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).height(48.dp),
            onClick = {
                val byKey = photos.associateBy { it.key }
                onDone(chosen.mapNotNull { byKey[it] })
            }) { Text(if (chosen.isEmpty()) "Add" else "Add ${itemsCount(chosen.size)}") }
    }
}

/** Settings that only exist inside unlocked Private Space, kept apart from Lumora's normal Settings. */
@Composable
private fun PrivateSettingsView(addPhotos: Boolean, onAddPhotosChange: (Boolean) -> Unit, onBack: () -> Unit) {
    val context = LocalContext.current
    var shareTarget by remember { mutableStateOf(PrivateSpaceSettings.shareTargetEnabled(context)) }
    var pullStyle by remember { mutableStateOf(PrivateSpaceSettings.pullStyle(context)) }
    BackHandler(onBack = onBack)
    Column(Modifier.fillMaxSize()) {
        PrivateTopBar("Private Space settings", "Only shown while Private Space is unlocked", onBack)
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            PullStyleCard(pullStyle) { pullStyle = it; PrivateSpaceSettings.setPullStyle(context, it) }
            PrivateSwitchRow("Add photos to private albums",
                "Adds Add photos in Private Space and a Private Space button when you select photos in the gallery. " +
                    "Your private albums are listed only after you unlock with your screen lock.",
                checked = addPhotos, enabled = true) { on ->
                onAddPhotosChange(on)
                if (!on) shareTarget = false
            }
            PrivateSwitchRow("Show in share menu",
                "Adds \"Save to Private Space\" when you share photos from other apps. While this is off, it doesn't appear in any share menu.",
                checked = shareTarget && addPhotos, enabled = addPhotos) { on ->
                shareTarget = on
                PrivateSpaceSettings.setShareTargetEnabled(context, on)
            }
        }
    }
}

@Composable
private fun PullStyleCard(current: PrivatePullStyle, onSelect: (PrivatePullStyle) -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(vertical = 8.dp)) {
        Text("Pull-down animation", color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
        listOf(
            Triple(PrivatePullStyle.Water, "Water", "The page slides down and the space above it fills with colour."),
            Triple(PrivatePullStyle.Fill, "Fill", "A lock tile fills as you pull, then becomes the lock.")
        ).forEach { (style, title, body) ->
            Row(Modifier.fillMaxWidth().selectable(selected = current == style, role = Role.RadioButton) { onSelect(style) }
                .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, color = LumoraColors.TextPrimary)
                    Spacer(Modifier.height(2.dp))
                    Text(body, color = LumoraColors.TextSecondary, fontSize = 12.sp)
                }
                Spacer(Modifier.width(12.dp))
                RadioButton(selected = current == style, onClick = null)
            }
        }
    }
}

@Composable
private fun PrivateSwitchRow(title: String, body: String, checked: Boolean, enabled: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .clickable(enabled = enabled) { onChange(!checked) }.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = if (enabled) LumoraColors.TextPrimary else LumoraColors.TextMuted, fontWeight = FontWeight.Medium)
            Spacer(Modifier.height(4.dp))
            Text(body, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, enabled = enabled, onCheckedChange = onChange)
    }
}


/** One sheet for moving a whole album or selected items out of Private Space. */
@Composable
private fun MoveOutSheet(target: MoveOut, enabled: Boolean, onDismiss: () -> Unit, onMoveBack: () -> Unit, onChooseFolder: () -> Unit) {
    val one = target.count == 1
    val what = if (target.itemIds == null) "\"${target.album.name}\" (${itemsCount(target.count)})" else if (one) "this item" else "${target.count} items"
    ActionSheet("Move out of Private Space", onDismiss = onDismiss, fullHeight = true) {
        Text("Lumora decrypts $what and puts ${if (one && target.itemIds != null) "it" else "everything"} back where it came from, so it shows in your galleries again. " +
            "Each file is checked, and its encrypted copy is removed only after it checks out.",
            color = LumoraColors.TextSecondary, fontSize = 14.sp, modifier = Modifier.padding(horizontal = 24.dp, vertical = 8.dp))
        SheetRow(Icons.Rounded.LockOpen, "Move back", enabled = enabled, onClick = onMoveBack)
        SheetRow(Icons.Rounded.Folder, "Choose a different folder", enabled = enabled, onClick = onChooseFolder)
    }
}

private fun itemsCount(n: Int) = if (n == 1) "1 item" else "$n items"

@Composable
internal fun ProgressWithTile(text: String, fraction: Float) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        FillTile(fraction, Modifier.size(56.dp))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("$text · ${(fraction * 100).toInt()}%", color = LumoraColors.TextPrimary, fontSize = 14.sp)
            Text("Keep Lumora open until this finishes.", color = LumoraColors.TextMuted, fontSize = 12.sp)
        }
    }
}
