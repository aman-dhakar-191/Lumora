package com.aman.lumora

import com.aman.lumora.agent.agentSettingsItems
import com.aman.lumora.memorybook.memoryBookSettingsItems
import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import android.view.HapticFeedbackConstants
import android.view.View
import androidx.compose.animation.*
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.material.icons.outlined.PhotoAlbum
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.LocalIndication
import androidx.compose.animation.core.CubicBezierEasing
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyGridScope
import androidx.compose.foundation.lazy.grid.LazyGridState
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.onLongClick
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.pullToRefresh
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import androidx.compose.ui.zIndex
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.draw.drawWithContent

/** Which of Lumora's animations are on, from Settings > Motion. */
private data class MotionSettings(val photos: Boolean = true, val screens: Boolean = true, val pull: Boolean = true)

private data class PendingEncryptedMove(
    val album: AlbumSummary,
    val requestedUris: List<Uri>,
    val allMediaStoreUris: List<Uri>,
    val totalSourceCount: Int,
    val directDeleted: Int,
    val directKept: Int,
    val keptNames: List<String> = emptyList()
)

/** A result that stays on screen until it's dismissed, for outcomes the owner has to be able to read. */
private data class ResultNotice(val title: String, val text: String)

/** "a.jpg, b.mp4 and 12 more", for telling which items stayed behind. */
private fun namesText(names: List<String>, total: Int = names.size): String {
    val shown = names.take(6)
    val more = total - shown.size
    return shown.joinToString(", ") + if (more > 0) " and $more more" else ""
}

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = getColor(R.color.lumora_background)
        window.navigationBarColor = getColor(R.color.lumora_background)
        val night = resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES
        androidx.core.view.WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = !night
            isAppearanceLightNavigationBars = !night
        }
        val secureScreenshots = getSharedPreferences("lumora_settings", MODE_PRIVATE)
            .getBoolean("secure_screenshots", true)
        if (secureScreenshots) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        PrivateSpaceStore.wipeLegacyPreviews(this)
        PrivateSpaceLock.forgetLegacyPin(this)
        val shared = if (PrivateSpaceSettings.isShareLaunch(this, intent?.component?.className)) sharedUris(intent) else emptyList()
        setContent { LumoraTheme { LumoraApp(shared, onShareDone = { finish() }) } }
    }

    /** Uris another app shared with "Save to Private Space". */
    private fun sharedUris(intent: android.content.Intent): List<Uri> {
        val uris = mutableListOf<Uri>()
        when (intent.action) {
            android.content.Intent.ACTION_SEND ->
                androidx.core.content.IntentCompat.getParcelableExtra(intent, android.content.Intent.EXTRA_STREAM, Uri::class.java)?.let { uris += it }
            android.content.Intent.ACTION_SEND_MULTIPLE ->
                androidx.core.content.IntentCompat.getParcelableArrayListExtra(intent, android.content.Intent.EXTRA_STREAM, Uri::class.java)?.let { uris += it }
        }
        intent.clipData?.let { clip -> for (i in 0 until clip.itemCount) clip.getItemAt(i).uri?.let { uris += it } }
        return uris.filter { it.scheme == "content" }.distinct()
    }
}

private enum class Tab { Photos, Albums, Settings }

/** What the selection bar acts on: the Photos tab, or one album's grid. */
private data class SelectionScope(val lumoraAlbumId: String? = null)

/**
 * A Recently deleted step. Lumora asks first and changes phone items ([media]) itself where it has
 * All files access; otherwise Android's own prompt is the question. Hidden albums' files and picked
 * items are handled by Lumora once that is answered.
 */
private data class BinAction(
    val kind: Kind,
    val media: List<Uri> = emptyList(),
    val hiddenPhotos: List<GalleryPhoto> = emptyList(),
    val picked: List<GalleryPhoto> = emptyList(),
    val hiddenBin: List<RecentlyDeleted.Item> = emptyList(),
    /** Phone items Lumora already changed itself, while the rest wait on Android's prompt. */
    val changed: List<Uri> = emptyList(),
    /** Deleting duplicates: each copy's key to the key of the copy that stays. */
    val standIns: Map<String, String> = emptyMap()
) {
    enum class Kind { Trash, Restore, DeleteForever, Purge }
    val total: Int get() = media.size + hiddenPhotos.size + picked.size + hiddenBin.size
    val galleryKeys: Set<String> get() = (hiddenPhotos + picked).map { it.key }.toSet()
}

private fun dayText(days: Int) = if (days == 1) "1 day" else "$days days"
private fun itemsText(n: Int) = if (n == 1) "1 item" else "$n items"

@OptIn(ExperimentalFoundationApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun LumoraApp(sharedUris: List<Uri> = emptyList(), onShareDone: () -> Unit = {}) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val libraryStore = remember { LibraryStore(context) }
    fun hasMediaAccess(): Boolean = if (Build.VERSION.SDK_INT >= 34) {
        val images = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED
        val videos = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
        val selected = ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
        images || videos || selected
    } else if (Build.VERSION.SDK_INT >= 33) {
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    } else ContextCompat.checkSelfPermission(context, Manifest.permission.READ_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED
    fun hasVideoAccess(): Boolean = Build.VERSION.SDK_INT < 33 ||
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VIDEO) == PackageManager.PERMISSION_GRANTED
    fun hasPartialAccess(): Boolean = Build.VERSION.SDK_INT >= 34 &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED &&
        ContextCompat.checkSelfPermission(context, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED) == PackageManager.PERMISSION_GRANTED
    var hasAccess by remember { mutableStateOf(hasMediaAccess()) }
    var videoAccess by remember { mutableStateOf(hasVideoAccess()) }
    var photos by remember { mutableStateOf<List<GalleryPhoto>>(emptyList()) }
    var library by remember { mutableStateOf<Library?>(null) }
    var loading by remember { mutableStateOf(false) }
    var loadFailed by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(Tab.Photos) }
    var lastTab by remember { mutableStateOf(Tab.Photos) }
    var searchOpen by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    val focusManager = LocalFocusManager.current
    var mediaFilter by remember { mutableStateOf("Home") }
    var showAlbumVideos by remember { mutableStateOf(false) }
    var showAlbumAllPhotos by remember { mutableStateOf(false) }
    var openAlbumKey by remember { mutableStateOf<String?>(null) }
    var viewer by remember { mutableStateOf<Pair<List<GalleryPhoto>, String>?>(null) }
    val thumbnailLocator = remember { ThumbnailLocator() }
    LaunchedEffect(viewer != null) { if (viewer != null) focusManager.clearFocus() }
    var privateOpen by remember { mutableStateOf(false) }
    var privateInstantClose by remember { mutableStateOf(false) }
    val reveal = remember { PrivateReveal(PrivateSpaceSettings.pullStyle(context)) }
    // Private Space stays drawn while it animates out, and asks to unlock once it has animated in.
    var privateShown by remember { mutableStateOf(false) }
    var privateReady by remember { mutableStateOf(false) }
    // Photos waiting to go into a private album. Private albums are listed only after unlock.
    var privateIncoming by remember { mutableStateOf<List<GalleryPhoto>>(emptyList()) }
    var privateIncomingFromShare by remember { mutableStateOf(false) }
    var addToPrivateEnabled by remember { mutableStateOf(PrivateSpaceSettings.addPhotosEnabled(context)) }
    val selected = remember { mutableStateListOf<String>() }
    var showAddToAlbum by remember { mutableStateOf(false) }
    var newAlbumFromSelection by remember { mutableStateOf(false) }
    var addToAlbumCount by remember { mutableIntStateOf(0) }
    var newPhoneAlbumFromSelection by remember { mutableStateOf(false) }
    // Phone albums are folders: Copy (the default) leaves the originals where they are.
    // Phone albums start on Move (Aman's choice); Android 10 and older can only copy.
    var phoneAlbumMove by remember { mutableStateOf(PhoneAlbums.canMove) }
    var pendingPhoneTransfer by remember { mutableStateOf<Pair<List<GalleryPhoto>, PhoneAlbums.Target>?>(null) }
    var pendingHiddenRemoval by remember { mutableStateOf<Pair<PhoneAlbums.Result, PhoneAlbums.Target>?>(null) }
    var transferProgress by remember { mutableStateOf<String?>(null) }
    var transferFraction by remember { mutableFloatStateOf(0f) }
    var allFilesNeededFor by remember { mutableStateOf<String?>(null) }
    var createAlbum by remember { mutableStateOf(false) }
    var renameAlbum by remember { mutableStateOf<Library.LumoraAlbum?>(null) }
    var deleteAlbum by remember { mutableStateOf<Library.LumoraAlbum?>(null) }
    var removePickedAlbum by remember { mutableStateOf(false) }
    var lumoraOnlyCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var encryptAlbumCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var pendingEncryptedMove by remember { mutableStateOf<PendingEncryptedMove?>(null) }
    var encryptProgress by remember { mutableStateOf<String?>(null) }
    var encryptProgressFraction by remember { mutableFloatStateOf(0f) }
    var snackbar by remember { mutableStateOf<String?>(null) }
    val snackbarHost = remember { SnackbarHostState() }
    val view = LocalView.current
    // Recently deleted: what is in the bin, how long it is kept, and steps waiting on Android's prompt.
    var binItems by remember { mutableStateOf<List<RecentlyDeleted.Item>>(emptyList()) }
    var showBin by remember { mutableStateOf(false) }
    var binKeepDays by remember { mutableIntStateOf(RecentlyDeleted.keepDays(context)) }
    var binNeedsApproval by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var pendingBin by remember { mutableStateOf<BinAction?>(null) }
    var confirmBin by remember { mutableStateOf<BinAction?>(null) }
    var binViewerKey by remember { mutableStateOf<String?>(null) }
    var showDuplicates by remember { mutableStateOf(false) }
    val duplicateScan = remember { DuplicateScan() }

    val settings = remember { context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE) }
    var homeAlbumMode by remember { mutableStateOf(settings.getString("home_album_mode", "all") ?: "all") }
    var homeAlbumId by remember { mutableStateOf(settings.getString("home_album_id", "") ?: "") }
    var photoDismissDirection by remember { mutableStateOf(settings.getString("photo_dismiss_direction", "down") ?: "down") }
    var secureScreenshots by remember { mutableStateOf(settings.getBoolean("secure_screenshots", true)) }
    var motion by remember {
        mutableStateOf(MotionSettings(settings.getBoolean("motion_photos", true),
            settings.getBoolean("motion_screens", true), settings.getBoolean("motion_pull", true)))
    }
    SideEffect {
        val window = (context as? FragmentActivity)?.window ?: return@SideEffect
        if (secureScreenshots) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
    }
    val preferences = remember { context.getSharedPreferences("lumora_album_preferences", android.content.Context.MODE_PRIVATE) }
    val pinned = remember {
        mutableStateListOf<String>().apply {
            // 1.x stored bare MediaStore bucket ids.
            addAll(preferences.getStringSet("pinned_album_ids", emptySet()).orEmpty().map { if (':' in it) it else "device:$it" })
        }
    }
    var albumSort by remember { mutableStateOf(preferences.getString("album_sort", "Name A–Z") ?: "Name A–Z") }
    // Covers the owner picked, album key to item key. Private Space albums keep theirs in Private Space.
    val albumCovers = remember { mutableStateMapOf<String, String>().apply { putAll(AlbumCovers.all(context)) } }
    var coverPickerKey by remember { mutableStateOf<String?>(null) }
    fun setAlbumCover(albumKey: String, itemKey: String?) {
        if (itemKey == null) albumCovers.remove(albumKey) else albumCovers[albumKey] = itemKey
        AlbumCovers.set(context, albumKey, itemKey)
    }

    val permissions = remember {
        when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    var accessBlocked by remember { mutableStateOf(false) }
    var partialAccess by remember { mutableStateOf(hasPartialAccess()) }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasAccess = hasMediaAccess()
        videoAccess = hasVideoAccess()
        partialAccess = hasPartialAccess()
        accessBlocked = !hasAccess && (context as? Activity)?.let { activity ->
            permissions.none { activity.shouldShowRequestPermissionRationale(it) } } == true
    }
    val videoPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasAccess = hasMediaAccess()
        videoAccess = hasVideoAccess()
    }

    val refreshLock = remember { Mutex() }
    suspend fun refresh() = refreshLock.withLock {
        // Only an empty grid shows the loading state, so a reload while browsing doesn't blank it.
        loading = photos.isEmpty()
        val loaded = library ?: withContext(Dispatchers.IO) { libraryStore.load() }.also { library = it }
        val read = withContext(Dispatchers.IO) { runCatching { loadPhotos(context, loaded.lumoraOnly, loaded.pickedMedia) } }
        loadFailed = read.isFailure
        photos = read.getOrDefault(photos)
        // Anything kept longer than the Recently deleted setting goes now. Phone items Android
        // won't let Lumora remove on its own wait for the owner's OK.
        val keep = RecentlyDeleted.keepDays(context)
        val (bin, purge) = withContext(Dispatchers.IO) {
            val listed = RecentlyDeleted.list(context, loaded.lumoraOnly)
            val purge = RecentlyDeleted.purgeExpired(context, listed, keep)
            (if (purge.removed > 0) RecentlyDeleted.list(context, loaded.lumoraOnly) else listed) to purge
        }
        binItems = bin
        binNeedsApproval = purge.needsApproval
        if (bin.isEmpty()) binViewerKey = null
        if (purge.removed > 0) snackbar = "Deleted ${itemsText(purge.removed)} for good after ${dayText(keep)} in Recently deleted."
        loading = false
    }
    LaunchedEffect(hasAccess, videoAccess) { if (hasAccess) refresh() }

    fun updateLibrary(change: (Library) -> Library) {
        val next = change(library ?: Library())
        library = next
        scope.launch(Dispatchers.IO) { libraryStore.save(next) }
    }
    var snackbarUndo by remember { mutableStateOf<(() -> Unit)?>(null) }
    // Counted so the same words twice in a row still show again, each with its own Undo.
    var snackbarCount by remember { mutableIntStateOf(0) }
    fun toast(message: String, undo: (() -> Unit)? = null) { snackbarUndo = undo; snackbar = message; snackbarCount++ }
    // Set by the Undo on a delete message; runs further down, where the restore can be asked for.
    var undoDelete by remember { mutableStateOf<BinAction?>(null) }
    LaunchedEffect(snackbar, snackbarCount) {
        val message = snackbar ?: return@LaunchedEffect
        val undo = snackbarUndo
        snackbarUndo = null
        val result = snackbarHost.showSnackbar(message, actionLabel = if (undo != null) "Undo" else null,
            duration = if (undo != null) SnackbarDuration.Long else SnackbarDuration.Short)
        snackbar = null
        if (result == SnackbarResult.ActionPerformed) undo?.invoke()
    }
    var resultNotice by remember { mutableStateOf<ResultNotice?>(null) }
    var duplicateMatches by remember { mutableStateOf<List<DuplicateAlbums.Match>>(emptyList()) }
    var duplicateProgress by remember { mutableStateOf<String?>(null) }
    // Once every item of a hidden album is in Private Space, the hidden folder is no longer an
    // album: stop listing it (its .nomedia marker and empty folder go too). Nothing private shows.
    fun finishEncryptedMove(album: AlbumSummary) {
        view.confirmHaptic()
        when (album.kind) {
            AlbumSummary.Kind.Lumora -> {
                val sourceId = album.key.removePrefix("lumora:")
                updateLibrary { it.deleteAlbum(sourceId) }
            }
            AlbumSummary.Kind.LumoraOnly -> {
                val folder = library?.lumoraOnly?.firstOrNull { it.key == album.key }
                if (folder != null) scope.launch {
                    val gone = withContext(Dispatchers.IO) { runCatching { LumoraOnlyFolders.retireIfEmpty(context, folder) }.getOrDefault(false) }
                    if (gone) updateLibrary { current -> current.copy(lumoraOnly = current.lumoraOnly.filterNot { it.key == folder.key }) }
                    refresh()
                }
            }
            AlbumSummary.Kind.Device -> Unit
        }
        pinned.remove(album.key)
        preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
        // Nothing about an album that went into Private Space stays in the gallery's settings.
        setAlbumCover(album.key, null)
    }
    // An AI agent changed Lumora's albums (Settings > AI agents): reload them so the app doesn't save over the change.
    LaunchedEffect(Unit) {
        com.aman.lumora.agent.syncAgentSchedule(context)
        var seen = com.aman.lumora.agent.LibraryChanges.version.value
        com.aman.lumora.agent.LibraryChanges.version.collect { v ->
            if (v != seen) {
                seen = v
                library = withContext(Dispatchers.IO) { libraryStore.load() }
            }
        }
    }
    LaunchedEffect(sharedUris) {
        if (sharedUris.isEmpty()) return@LaunchedEffect
        val incoming = withContext(Dispatchers.IO) {
            sharedUris.mapNotNull { uri ->
                runCatching {
                    val mime = context.contentResolver.getType(uri) ?: return@runCatching null
                    if (!mime.startsWith("image/") && !mime.startsWith("video/")) return@runCatching null
                    val name = context.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)
                        ?.use { c -> if (c.moveToFirst()) c.getString(0) else null }
                        ?: ("shared_" + System.currentTimeMillis() + "." + (android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: "bin"))
                    GalleryPhoto("shared:$uri", uri, name, 0L, "", "", "", mime.startsWith("video/"), mime)
                }.getOrNull()
            }
        }
        if (incoming.isEmpty()) { toast("Nothing in that share can go into Private Space."); return@LaunchedEffect }
        privateIncoming = incoming
        privateIncomingFromShare = true
        privateInstantClose = false
        privateOpen = true
    }
    val encryptedDeleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = pendingEncryptedMove
        pendingEncryptedMove = null
        if (pending == null) return@rememberLauncherForActivityResult
        scope.launch {
            val approved = result.resultCode == Activity.RESULT_OK
            val deleted = if (approved) withContext(Dispatchers.IO) {
                pending.requestedUris.count { uri ->
                    runCatching {
                        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { it.moveToFirst() } ?: true
                    }.getOrDefault(true).not()
                }
            } else 0
            val complete = approved && deleted == pending.allMediaStoreUris.size &&
                pending.requestedUris.size == pending.allMediaStoreUris.size &&
                pending.allMediaStoreUris.size + pending.directDeleted == pending.totalSourceCount &&
                pending.directKept == 0
            if (complete) finishEncryptedMove(pending.album)
            val keptCount = pending.totalSourceCount - pending.directDeleted - deleted
            resultNotice = when {
                complete -> ResultNotice("Moved to Private Space", "${pending.album.name} is encrypted and every original was removed.")
                approved -> ResultNotice("Some originals are still in your gallery",
                    "${pending.album.name} is safely encrypted in Private Space, but $keptCount of ${pending.totalSourceCount} originals " +
                        "are still in the gallery, so the album still shows there." +
                        (if (pending.keptNames.isNotEmpty()) " Still there: ${namesText(pending.keptNames, maxOf(pending.keptNames.size, pending.directKept))}." else "") +
                        " You can delete them yourself; the encrypted copies are already checked.")
                else -> ResultNotice("Originals were kept",
                    "${pending.album.name} is encrypted in Private Space, but Android's request to remove the originals wasn't approved, " +
                        "so all of them are still in your gallery. You can delete them yourself; the encrypted copies are already checked.")
            }
            refresh()
        }
    }

    // Private Space locks and closes whenever Lumora leaves the screen, except while it is showing
    // its own system screen (unlock prompt, folder picker) or finishing an import.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !PrivateSpaceGuard.systemScreenOpen && !PrivateSpaceGuard.busy) { privateInstantClose = true; privateOpen = false; privateIncoming = emptyList() }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // Photos and videos saved while Lumora is open or in the background (downloads, app saves,
    // screenshots) show without restarting it: reload when Lumora comes back to the screen and
    // when Android's media library changes, waiting a moment so a burst of saves reloads once.
    var quietRefreshJob by remember { mutableStateOf<Job?>(null) }
    fun quietRefresh(waitMs: Long) {
        if (!hasAccess) return
        quietRefreshJob?.cancel()
        quietRefreshJob = scope.launch {
            delay(waitMs)
            if (!PrivateSpaceGuard.busy) refresh()
        }
    }
    DisposableEffect(lifecycle, hasAccess) {
        var wasStopped = false
        val mediaObserver = object : android.database.ContentObserver(android.os.Handler(android.os.Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) { quietRefresh(1_500) }
        }
        fun watch(on: Boolean) {
            runCatching {
                if (on) {
                    context.contentResolver.registerContentObserver(android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
                    context.contentResolver.registerContentObserver(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, mediaObserver)
                } else context.contentResolver.unregisterContentObserver(mediaObserver)
            }
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_START -> {
                    // Access may have been changed in Android's settings while Lumora was away.
                    if (wasStopped) { hasAccess = hasMediaAccess(); videoAccess = hasVideoAccess(); partialAccess = hasPartialAccess() }
                    if (hasAccess) watch(true)
                    if (wasStopped) quietRefresh(300)
                }
                Lifecycle.Event.ON_STOP -> { wasStopped = true; watch(false) }
                else -> Unit
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer); watch(false) }
    }

    // Pull down on a photo grid or the Albums tab to look for new photos and videos: Android is
    // asked to index files saved without telling it (Download, app folders), then Lumora reloads.
    var pullRefreshing by remember { mutableStateOf(false) }
    val pullRefreshState = rememberPullToRefreshState()
    fun pullRefresh() {
        if (pullRefreshing || !hasAccess) return
        pullRefreshing = true
        scope.launch {
            try {
                withContext(Dispatchers.IO) { runCatching { MediaRescan.run(context) } }
                refresh()
            } finally { pullRefreshing = false }
        }
    }

    // ---- Derived album data -------------------------------------------------------------------
    val lib = library ?: Library()
    val photoByKey = remember(photos) { photos.associateBy { it.key } }
    val coverChoices = albumCovers.toMap()
    val deviceAlbumsBase = remember(photos, lib.lumoraOnly, lib.albums) {
        val lumoraOnlyKeys = lib.lumoraOnly.map { it.key }.toSet()
        // A Lumora album's own folder (Pictures/Lumora/<album>) is that album, so it isn't listed
        // again as a phone album while everything in it belongs to the album.
        val albumFolders = lib.albums.mapNotNull { a -> a.folder?.let { it.trim('/').lowercase() to a.items.toSet() } }.toMap()
        photos.groupBy { it.albumKey }.mapNotNull { (key, items) ->
            val members = albumFolders[items.first().relativePath.trim('/').lowercase()]
            if (members != null && items.all { it.key in members }) return@mapNotNull null
            AlbumSummary(key, items.first().albumName, items,
                if (key in lumoraOnlyKeys) AlbumSummary.Kind.LumoraOnly else AlbumSummary.Kind.Device, items.first().folderPath,
                relativePath = items.first().relativePath, volume = items.first().volume)
        }
    }
    val lumoraAlbumsBase = remember(photoByKey, lib.albums) {
        lib.albums.map { album -> AlbumSummary(album.key, album.name, album.items.mapNotNull { photoByKey[it] }, AlbumSummary.Kind.Lumora) }
    }
    val deviceAlbums = remember(deviceAlbumsBase, coverChoices) { deviceAlbumsBase.map { it.copy(coverKey = coverChoices[it.key]) } }
    val lumoraAlbums = remember(lumoraAlbumsBase, coverChoices) { lumoraAlbumsBase.map { it.copy(coverKey = coverChoices[it.key]) } }
    val allAlbums = deviceAlbums + lumoraAlbums
    val visibleDeviceAlbums = deviceAlbums.sortedWith(
        compareByDescending<AlbumSummary> { it.key in pinned }.then(
            when (albumSort) {
                "Most photos" -> compareByDescending { it.photos.size }
                "Recently updated" -> compareByDescending { it.lastUpdated }
                else -> compareBy { it.name.lowercase() }
            }
        )
    )
    val visibleLumoraAlbums = lumoraAlbums
        .sortedWith(compareByDescending<AlbumSummary> { it.key in pinned }.thenBy { it.name.lowercase() })
    val timeline = photos
    // Every photo grid follows the one sort choice from the sort menu; photos and videos sort together.
    val gridSort = GridSortSetting.current(context)
    val sortedPhotos = remember(photos, gridSort) { gridSort.sort(photos, GridSort.gallery) }
    val gridRank = remember(sortedPhotos) { HashMap<String, Int>(sortedPhotos.size * 2).also { m -> sortedPhotos.forEachIndexed { i, p -> m[p.key] = i } } }
    fun inGridOrder(items: List<GalleryPhoto>) = items.sortedBy { gridRank[it.key] ?: Int.MAX_VALUE }
    val homePhotos = when (homeAlbumMode) {
        "camera" -> sortedPhotos.filter { it.albumName.equals("Camera", ignoreCase = true) }
        "album" -> sortedPhotos.filter { it.albumKey == "device:$homeAlbumId" || it.albumKey == homeAlbumId }
        else -> sortedPhotos
    }.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    // Photos tab follows the user's Settings source (All photos, Camera, or one album).
    // Video browsing is intentionally available only from the Albums tab.
    val filteredHomePhotos = homePhotos
    val albumPhotos = sortedPhotos.filterNot { it.isVideo }
    val albumVideos = sortedPhotos.filter { it.isVideo }
    // What the All photos and Videos screens show after a search. The grid, the viewer and Select all
    // must all use these, or Select all picks items the search has hidden.
    val shownAllPhotos = albumPhotos.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val shownVideos = albumVideos.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val videoCount = homePhotos.count { it.isVideo }
    val imageCount = homePhotos.size - videoCount
    val openAlbum = allAlbums.firstOrNull { it.key == openAlbumKey }
    val openAlbumSorted = remember(openAlbum, gridRank) { inGridOrder(openAlbum?.photos.orEmpty()) }
    val openAlbumPhotos = openAlbumSorted.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val selecting = selected.isNotEmpty()
    val selectionScope = SelectionScope(lumoraAlbumId = openAlbum?.takeIf { it.kind == AlbumSummary.Kind.Lumora }?.key?.removePrefix("lumora:"))

    // Albums grow out of their card and shrink back into it, when screen transitions are on.
    val albumZoom = rememberAlbumZoom(motion.screens)
    fun toggle(photo: GalleryPhoto) { if (photo.key in selected) selected.remove(photo.key) else selected.add(photo.key) }
    fun openPhoto(list: List<GalleryPhoto>, photo: GalleryPhoto) { if (selecting) toggle(photo) else viewer = list to photo.key }
    fun goTo(next: Tab) { albumZoom.forget(); selected.clear(); openAlbumKey = null; showAlbumVideos = false; showAlbumAllPhotos = false; showBin = false; showDuplicates = false; search = ""; searchOpen = false; if (tab != Tab.Settings) lastTab = tab; tab = next; mediaFilter = "Home" }

    // ---- Recently deleted ---------------------------------------------------------------------
    fun finishBin(action: BinAction) {
        scope.launch {
            val legacy = !RecentlyDeleted.androidBin
            val (lumoraDone, legacyDone) = withContext(Dispatchers.IO) {
                when (action.kind) {
                    BinAction.Kind.Trash -> action.hiddenPhotos.count { RecentlyDeleted.moveHiddenToBin(context, it) } to
                        (if (legacy) RecentlyDeleted.deleteLegacy(context, action.media) else 0)
                    BinAction.Kind.Restore -> action.hiddenBin.count { RecentlyDeleted.restoreHidden(context, it) } to 0
                    BinAction.Kind.DeleteForever, BinAction.Kind.Purge -> action.hiddenBin.count { RecentlyDeleted.deleteHidden(context, it) } to 0
                }
            }
            if (action.picked.isNotEmpty()) {
                val pickedKeys = action.picked.map { it.key }.toSet()
                updateLibrary { current -> current.copy(pickedMedia = current.pickedMedia.filterNot { it.key in pickedKeys }) }
            }
            // Android's prompt was approved, so every phone item it covered is done.
            val mediaDone = if (legacy) legacyDone else action.media.size
            val done = mediaDone + lumoraDone
            val failed = action.total - action.picked.size - done
            val keep = RecentlyDeleted.keepDays(context)
            toast(listOfNotNull(
                when (action.kind) {
                    BinAction.Kind.Trash -> when {
                        done == 0 -> null
                        legacy && legacyDone > 0 -> "Deleted ${itemsText(legacyDone)} for good (Android 10 and older has no Recently deleted)." +
                            if (lumoraDone > 0) " Moved ${itemsText(lumoraDone)} from hidden albums to Recently deleted." else ""
                        else -> "Moved ${itemsText(done)} to Recently deleted. You can restore them for ${dayText(keep)}."
                    }
                    BinAction.Kind.Restore -> if (done > 0) "Restored ${itemsText(done)}." else null
                    BinAction.Kind.DeleteForever -> if (done > 0) "Deleted ${itemsText(done)} for good." else null
                    BinAction.Kind.Purge -> if (done > 0) "Deleted ${itemsText(done)} for good after ${dayText(keep)} in Recently deleted." else null
                },
                if (action.picked.isNotEmpty()) "Removed ${itemsText(action.picked.size)} you picked from Lumora. The originals weren't touched." else null,
                if (failed > 0) "${itemsText(failed)} couldn't be changed and stayed where they were." else null
            ).joinToString(" ").ifBlank { "Nothing changed." },
                if (action.kind == BinAction.Kind.Trash && !legacy && action.media.isNotEmpty() && action.hiddenPhotos.isEmpty())
                    ({ undoDelete = BinAction(BinAction.Kind.Restore, media = action.media) }) else null)
            // 24: a confirm tick once something is really deleted.
            if (done > 0 && action.kind != BinAction.Kind.Restore) view.confirmHaptic()
            if (action.kind == BinAction.Kind.Trash) selected.clear()
            if (action.kind == BinAction.Kind.Restore || action.kind == BinAction.Kind.DeleteForever) selected.clear()
            if (action.kind == BinAction.Kind.Purge) binNeedsApproval = emptyList()
            // An open photo moves on to the next one once its photo is gone.
            viewer?.let { (list, key) ->
                val gone = action.galleryKeys + list.filter { it.uri in action.media }.map { it.key }
                if (action.kind == BinAction.Kind.Trash && key in gone) {
                    val index = list.indexOfFirst { it.key == key }
                    val rest = list.filterNot { it.key in gone }
                    viewer = if (rest.isEmpty()) null else rest to rest[index.coerceIn(0, rest.lastIndex)].key
                }
            }
            refresh()
            if (action.standIns.isNotEmpty()) {
                val left = photos.map { it.key }.toSet()
                val gone = action.standIns.filterKeys { it !in left }
                if (gone.isNotEmpty()) updateLibrary { it.withStandIns(gone) }
            }
        }
    }
    val binLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val action = pendingBin ?: return@rememberLauncherForActivityResult
        pendingBin = null
        if (result.resultCode == Activity.RESULT_OK) finishBin(action)
        else if (action.changed.isNotEmpty()) finishBin(action.copy(media = action.changed))
        else toast(when (action.kind) {
            BinAction.Kind.Restore -> "Android didn't allow the restore, so nothing changed."
            BinAction.Kind.Purge -> "Android kept the older items. You can delete them from Recently deleted."
            else -> "Android didn't allow it, so nothing was deleted."
        })
    }
    /** Android's prompt for [left]; [action] is finished as a whole once it is approved. */
    fun askAndroid(action: BinAction, left: List<Uri>) {
        val request = runCatching {
            when (action.kind) {
                BinAction.Kind.Trash -> RecentlyDeleted.trashRequest(context, left)
                BinAction.Kind.Restore -> RecentlyDeleted.restoreRequest(context, left)
                BinAction.Kind.DeleteForever, BinAction.Kind.Purge -> RecentlyDeleted.deleteRequest(context, left)
            }
        }.getOrNull()
        if (request == null) {
            if (action.changed.isNotEmpty()) finishBin(action.copy(media = action.changed))
            else toast("Android didn't open its prompt, so nothing changed.")
            return
        }
        pendingBin = action
        binLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
    }
    fun runBin(action: BinAction, confirmed: Boolean = false) {
        if (action.total == 0) return
        // One question per delete: Android's prompt where only Android can make the change, else Lumora's.
        if (BinRules.androidAsks(action.media.isNotEmpty(), RecentlyDeleted.androidBin,
                LumoraOnlyFolders.hasAllFilesAccess(), purge = action.kind == BinAction.Kind.Purge)) {
            askAndroid(action, action.media)
            return
        }
        // A restore needs no question.
        if (!confirmed && action.kind != BinAction.Kind.Restore) { confirmBin = action; return }
        if (action.media.isEmpty() || !RecentlyDeleted.androidBin) { finishBin(action); return }
        scope.launch {
            val left = withContext(Dispatchers.IO) {
                when (action.kind) {
                    BinAction.Kind.Trash -> RecentlyDeleted.setTrashedDirect(context, action.media, trashed = true)
                    BinAction.Kind.Restore -> RecentlyDeleted.setTrashedDirect(context, action.media, trashed = false)
                    BinAction.Kind.DeleteForever, BinAction.Kind.Purge -> RecentlyDeleted.deleteDirect(context, action.media)
                }
            }
            // Anything Android wouldn't let Lumora change still goes through its prompt.
            if (left.isEmpty()) finishBin(action)
            else askAndroid(action.copy(changed = action.media - left.toSet()), left)
        }
    }
    LaunchedEffect(undoDelete) { undoDelete?.let { undoDelete = null; runBin(it) } }
    var actionsFor by remember { mutableStateOf<String?>(null) }
    fun togglePin(album: AlbumSummary) {
        val wasPinned = album.key in pinned
        fun set(on: Boolean) {
            if (on && album.key !in pinned) pinned.add(album.key) else if (!on) pinned.remove(album.key)
            preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
        }
        set(!wasPinned)
        toast(if (wasPinned) "Unpinned ${album.name}." else "Pinned ${album.name}.", undo = { set(wasPinned) })
    }
    fun deleteFromGallery(items: List<GalleryPhoto>, standIns: Map<String, String> = emptyMap()) {
        val action = BinAction(BinAction.Kind.Trash,
            media = items.filter { RecentlyDeleted.isMediaStore(it.uri) }.map { it.uri },
            hiddenPhotos = items.filter { RecentlyDeleted.isHiddenFile(it) },
            picked = items.filter { RecentlyDeleted.isPicked(it) },
            standIns = standIns)
        if (action.total == 0) { toast("These can't be deleted from Lumora."); return }
        runBin(action)
    }
    fun binAction(kind: BinAction.Kind, items: List<RecentlyDeleted.Item>) =
        BinAction(kind, media = items.filterNot { it.hidden }.map { it.uri }, hiddenBin = items.filter { it.hidden })
    // Items kept past the setting that Android must approve: asked about at most once a day.
    LaunchedEffect(binNeedsApproval) {
        if (binNeedsApproval.isNotEmpty() && pendingBin == null && !privateOpen && RecentlyDeleted.androidBin &&
            RecentlyDeleted.mayAskToPurge(context)) {
            RecentlyDeleted.markAskedToPurge(context)
            toast("${itemsText(binNeedsApproval.size)} have been in Recently deleted longer than ${dayText(RecentlyDeleted.keepDays(context))}. Android asks before they're deleted for good.")
            runBin(BinAction(BinAction.Kind.Purge, media = binNeedsApproval))
        }
    }

    fun hideAlbum(album: AlbumSummary, run: () -> LumoraOnlyFolders.Outcome) {
        scope.launch {
            when (val outcome = withContext(Dispatchers.IO) { run() }) {
                is LumoraOnlyFolders.Outcome.Done -> {
                    updateLibrary { it.copy(lumoraOnly = it.lumoraOnly.filterNot { f -> f.treeUri == outcome.folder.treeUri } + outcome.folder) }
                    toast(if (outcome.stillListed == 0) "${album.name} is hidden from other galleries."
                        else "${album.name} is hidden, but Android still lists ${outcome.stillListed} items. Tap Repair in Settings.")
                    refresh()
                }
                is LumoraOnlyFolders.Outcome.Failed -> toast(outcome.message)
            }
        }
    }
    val lumoraOnlyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val album = lumoraOnlyCandidate ?: return@rememberLauncherForActivityResult
        lumoraOnlyCandidate = null
        if (uri == null) return@rememberLauncherForActivityResult
        hideAlbum(album) { LumoraOnlyFolders.enable(context, uri, album) }
    }
    // Back from the All files access screen: hide in one step if allowed, otherwise fall back to the folder picker.
    val allFilesAccessLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        val album = lumoraOnlyCandidate ?: return@rememberLauncherForActivityResult
        if (LumoraOnlyFolders.hasAllFilesAccess()) {
            lumoraOnlyCandidate = null
            hideAlbum(album) { LumoraOnlyFolders.enableDirect(context, album) }
        } else lumoraOnlyPicker.launch(LumoraOnlyFolders.initialUri(album.folderPath))
    }

    // After a move into a hidden album, Android asks once before removing the originals.
    val hiddenRemoveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { outcome ->
        val (result, target) = pendingHiddenRemoval ?: return@rememberLauncherForActivityResult
        pendingHiddenRemoval = null
        if (outcome.resultCode == Activity.RESULT_OK) {
            updateLibrary { it.removeEverywhere(result.movedAfterRemoval, target.lumoraAlbumId) }
            toast(PhoneAlbums.summary(result, target, move = true))
        } else toast(PhoneAlbums.summary(result.copy(done = result.done - result.removeAfter.size,
            copiedInstead = result.copiedInstead + result.removeAfter.size), target, move = true) +
            " Android kept the originals because removing them wasn't allowed.")
        scope.launch { refresh() }
    }
    val stopTransfer = remember { java.util.concurrent.atomic.AtomicBoolean(false) }
    fun transferToPhoneAlbum(items: List<GalleryPhoto>, target: PhoneAlbums.Target, move: Boolean) {
        showAddToAlbum = false
        scope.launch {
            val verb = if (move) "Moving" else "Copying"
            transferProgress = "$verb to ${target.name}…"
            transferFraction = 0f
            stopTransfer.set(false)
            val result = withContext(Dispatchers.IO) {
                PhoneAlbums.transfer(context, items, target, move, stop = { stopTransfer.get() }) { done, total ->
                    transferProgress = "$verb ${minOf(done + 1, total)} of $total to ${target.name}"
                    transferFraction = done / total.coerceAtLeast(1).toFloat()
                }
            }
            transferProgress = null
            // Whatever couldn't be added stays selected, so it can be tried again.
            selected.clear(); selected.addAll(result.failedKeys + result.stopped)
            if (result.needsAllFiles > 0) allFilesNeededFor = target.name
            // A move into a hidden album copies first; Android asks once before the originals go.
            val removeRequest = if (move && result.removeAfter.isNotEmpty() && Build.VERSION.SDK_INT >= 30) runCatching {
                android.provider.MediaStore.createDeleteRequest(context.contentResolver, result.removeAfter)
            }.getOrNull() else null
            if (removeRequest != null) {
                pendingHiddenRemoval = result to target
                hiddenRemoveLauncher.launch(IntentSenderRequest.Builder(removeRequest.intentSender).build())
            } else {
                val shown = if (move && result.removeAfter.isNotEmpty())
                    result.copy(done = result.done - result.removeAfter.size, copiedInstead = result.copiedInstead + result.removeAfter.size)
                else result
                toast(PhoneAlbums.summary(shown, target, move) + if (result.stopped.isEmpty()) "" else
                    " Stopped: ${result.stopped.size} weren't added and are still selected.")
                if (move && result.done > 0) view.confirmHaptic()
            }
            // Move takes items out of the album they were in, like any phone folder; Copy keeps both.
            if (move && result.movedKeys.isNotEmpty()) updateLibrary { it.removeEverywhere(result.movedKeys, target.lumoraAlbumId) }
            refresh()
            target.lumoraAlbumId?.let { id ->
                val names = result.placedNames.map { it.lowercase() }.toSet()
                val folder = target.relativePath.trim('/')
                val keys = photos.filter { it.relativePath.trim('/').equals(folder, ignoreCase = true) && it.name.lowercase() in names }
                    .map { it.key }
                if (keys.isNotEmpty()) updateLibrary { it.addTo(id, keys) }
            }
        }
    }
    // Android 11+ asks the owner once before Lumora moves photos other apps saved.
    val phoneMoveLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = pendingPhoneTransfer ?: return@rememberLauncherForActivityResult
        pendingPhoneTransfer = null
        if (result.resultCode == Activity.RESULT_OK) transferToPhoneAlbum(pending.first, pending.second, move = true)
        else toast("Android didn't allow the move, so nothing changed.")
    }
    val legacyWriteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val pending = pendingPhoneTransfer ?: return@rememberLauncherForActivityResult
        pendingPhoneTransfer = null
        if (granted) transferToPhoneAlbum(pending.first, pending.second, move = false)
        else toast("Lumora needs storage access to add photos to a phone album.")
    }
    fun startPhoneTransfer(target: PhoneAlbums.Target, items: List<GalleryPhoto> = selected.mapNotNull { photoByKey[it] }) {
        if (items.isEmpty()) { showAddToAlbum = false; return }
        val move = phoneAlbumMove && PhoneAlbums.canMove
        if (target.hiddenTreeUri == null && PhoneAlbums.needsLegacyWritePermission(context)) {
            pendingPhoneTransfer = items to target
            showAddToAlbum = false
            legacyWriteLauncher.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            return
        }
        if (move && Build.VERSION.SDK_INT >= 30 && target.hiddenTreeUri == null) {
            val uris = PhoneAlbums.movableUris(items, target)
            val request = if (uris.isEmpty()) null else runCatching {
                android.provider.MediaStore.createWriteRequest(context.contentResolver, uris)
            }.getOrNull()
            if (request != null) {
                pendingPhoneTransfer = items to target
                showAddToAlbum = false
                phoneMoveLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                return
            }
        }
        transferToPhoneAlbum(items, target, move)
    }
    // Lumora albums copy or move like phone albums; only the place differs. Each album gets its
    // own folder, Pictures/Lumora/<album>, the first time photos go into it.
    fun startLumoraAlbumTransfer(albumId: String) {
        val current = library ?: Library()
        val album = current.albums.firstOrNull { it.id == albumId } ?: run { showAddToAlbum = false; return }
        val chosen = selected.mapNotNull { photoByKey[it] }
        val items = chosen.filter { it.key !in album.items }
        if (items.isEmpty()) {
            showAddToAlbum = false; selected.clear()
            toast(if (chosen.size == 1) "It's already in ${album.name}." else "They're already in ${album.name}.")
            return
        }
        val folder = album.folder ?: PhoneAlbums.lumoraAlbumFolder(album.name) { path ->
            current.albums.any { it.id != album.id && it.folder.equals(path, ignoreCase = true) } ||
                photos.any { it.relativePath.trim('/').equals(path, ignoreCase = true) && it.key !in album.items }
        }.also { chosenFolder -> updateLibrary { it.withFolder(album.id, chosenFolder) } }
        startPhoneTransfer(PhoneAlbums.Target(album.name, folder, lumoraAlbumId = album.id), items)
    }

    val screenStates = rememberSaveableStateHolder()
    // A screen opened afresh starts at the top; only Back and tab switches restore where you were.
    fun freshScreen(key: String) = screenStates.removeState(key)

    var backProgress by remember { mutableFloatStateOf(0f) }
    PredictiveBackHandler(enabled = !privateOpen && (selecting || openAlbumKey != null || showAlbumVideos || showAlbumAllPhotos || showBin || showDuplicates || searchOpen || tab != Tab.Photos)) { swipe ->
        try {
        swipe.collect { if (motion.screens) backProgress = it.progress }
        when {
            selecting -> selected.clear()
            searchOpen -> { searchOpen = false; search = "" }
            showBin -> albumZoom.close { showBin = false }
            showDuplicates -> albumZoom.close { showDuplicates = false }
            openAlbumKey != null -> albumZoom.close { openAlbumKey = null }
            showAlbumVideos -> albumZoom.close { showAlbumVideos = false }
            showAlbumAllPhotos -> albumZoom.close { showAlbumAllPhotos = false }
            tab == Tab.Settings -> tab = lastTab
            mediaFilter != "Home" -> mediaFilter = "Home"
            else -> goTo(Tab.Photos)
        }
        } finally { backProgress = 0f }
    }


    fun openTab(item: Tab) {
        val inAlbum = tab == Tab.Albums && (openAlbumKey != null || showBin || showDuplicates || showAlbumVideos || showAlbumAllPhotos)
        if (item == Tab.Albums && inAlbum) albumZoom.closeSoon { goTo(item) } else goTo(item)
    }

    // Wide screens (tablets, unfolded phones) get a side rail in place of the bottom bar.
    val wide = LocalConfiguration.current.screenWidthDp >= 600
    val destinations = listOf(
        Triple(Tab.Photos, Icons.Rounded.GridView, Icons.Outlined.GridView),
        Triple(Tab.Albums, Icons.Rounded.PhotoAlbum, Icons.Outlined.PhotoAlbum))
    var headerHeight by remember { mutableIntStateOf(0) }

    val privateMounted = privateOpen || (privateShown && !privateInstantClose)
    SideEffect { reveal.follow = motion.pull }
    LaunchedEffect(privateOpen, privateInstantClose) {
        if (privateOpen) {
            reveal.style = PrivateSpaceSettings.pullStyle(context)
            privateShown = true
            focusManager.clearFocus()
            if (motion.screens) reveal.open.animateTo(1f, tween(380, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)))
            else reveal.open.snapTo(1f)
            reveal.armed = false
            reveal.pull.snapTo(0f)
            privateReady = true
        } else {
            privateReady = false
            if (privateShown && !privateInstantClose && motion.screens) {
                // The way out is the way in, backwards. The style may just have been changed.
                reveal.style = PrivateSpaceSettings.pullStyle(context)
                // Only the locked screen has a lock to turn back into the tile.
                if (reveal.unlocked) reveal.fromPull = false
                reveal.pull.snapTo(if (reveal.style == PrivatePullStyle.Fill && reveal.fromPull) 1f else 0f)
                reveal.open.animateTo(0f, tween(320, easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)))
                privateShown = false
                reveal.pull.animateTo(0f, tween(180))
            } else {
                privateShown = false
                reveal.style = PrivateSpaceSettings.pullStyle(context)
                reveal.open.snapTo(0f)
                reveal.pull.snapTo(0f)
            }
            reveal.armed = false
            reveal.fromPull = false
            reveal.unlocked = false
        }
    }
    val pullGesture = if (privateMounted) Modifier else reveal.gesture(
        onProgress = { progress ->
            scope.launch { reveal.pull.snapTo(progress) }
            val armed = progress >= 1f
            if (armed != reveal.armed) { reveal.armed = armed; if (motion.pull) view.thresholdHaptic(armed) }
        },
        onEnd = { triggered ->
            if (triggered) {
                if (motion.pull) view.confirmHaptic()
                reveal.fromPull = true
                privateInstantClose = false
                privateOpen = true
            } else {
                reveal.armed = false
                scope.launch { reveal.pull.animateTo(0f, spring(dampingRatio = 0.72f, stiffness = 420f)) }
            }
        })
    val sheetOutline = LumoraColors.Outline
    val statusTop = WindowInsets.statusBars.getTop(LocalDensity.current).toFloat()

    Scaffold(
        // The gesture sits outside the layer that slides, so the page moving can't disturb it.
        modifier = pullGesture.onSizeChanged { reveal.height = it.height }.graphicsLayer {
            // Closed at once (Lumora left the screen): the page is back without waiting for a frame.
            val stale = !privateOpen && privateInstantClose && reveal.open.value > 0f
            val offset = if (stale) 0f else reveal.pageOffset(this)
            // The page drops its blank status bar strip as it goes, so no empty band rides on top of it.
            val lift = PrivatePullMath.pageLift(offset, statusTop, 40.dp.toPx())
            translationY = offset - lift
            if (offset > 0.5f) {
                clip = true
                shape = SlidingPageShape(lift, 28.dp.toPx())
            }
        }.drawWithContent {
            drawContent()
            // A hairline along the sliding page's rounded top, since both sides share one background.
            val offset = reveal.pageOffset(this)
            if (offset > 0.5f) drawRoundRect(sheetOutline, size = Size(size.width, size.height + 40.dp.toPx()),
                topLeft = Offset(0f, PrivatePullMath.pageLift(offset, statusTop, 40.dp.toPx())),
                cornerRadius = CornerRadius(28.dp.toPx()), style = Stroke(1.dp.toPx()))
        },
        containerColor = LumoraColors.Background,
        snackbarHost = { SnackbarHost(snackbarHost) },
        bottomBar = {
            if (tab != Tab.Settings && !selecting && !wide) {
                NavigationBar(containerColor = LumoraColors.NavBar) {
                    destinations.forEach { (item, filled, outlined) ->
                        NavigationBarItem(
                            selected = tab == item, onClick = { openTab(item) },
                            icon = { Icon(if (tab == item) filled else outlined, contentDescription = null) }, label = { Text(item.name) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = LumoraColors.OnAccent, selectedTextColor = LumoraColors.Accent,
                                indicatorColor = LumoraColors.Accent, unselectedIconColor = LumoraColors.TextMuted,
                                unselectedTextColor = LumoraColors.TextMuted)
                        )
                    }
                }
            } else if (selecting) {
                SelectionActions(
                    inLumoraAlbum = selectionScope.lumoraAlbumId != null && !showBin,
                    inBin = showBin,
                    onDelete = {
                        if (showBin) runBin(binAction(BinAction.Kind.DeleteForever, binItems.filter { it.key in selected }))
                        else deleteFromGallery(selected.mapNotNull { photoByKey[it] })
                    },
                    onRestore = { runBin(binAction(BinAction.Kind.Restore, binItems.filter { it.key in selected })) },
                    onMoveToPrivate = if (!addToPrivateEnabled) null else ({
                        privateIncoming = selected.mapNotNull { photoByKey[it] }
                        privateIncomingFromShare = false
                        selected.clear()
                        privateInstantClose = false
                        privateOpen = true
                    }),
                    onShare = {
                        val items = selected.mapNotNull { photoByKey[it] }
                        if (items.isNotEmpty()) shareGalleryItems(context, items)
                    },
                    onAddToAlbum = { addToAlbumCount = selected.size; showAddToAlbum = true },
                    onRemoveFromAlbum = {
                        val id = selectionScope.lumoraAlbumId ?: return@SelectionActions
                        val count = selected.size
                        val folder = lib.albums.firstOrNull { it.id == id }?.folder?.trim('/')
                        val inFolder = folder != null && selected.any { key ->
                            photoByKey[key]?.relativePath?.trim('/')?.equals(folder, ignoreCase = true) == true
                        }
                        val removed = selected.toList()
                        updateLibrary { it.removeFrom(id, removed) }
                        selected.clear()
                        toast(if (inFolder) "Removed $count from album. The files are still on your phone, in $folder."
                            else "Removed $count from album. The photos are still on your phone.",
                            undo = { updateLibrary { it.addTo(id, removed) } })
                    }
                )
            }
        }
    ) { padding ->
        Row(Modifier.fillMaxSize().padding(padding)) {
        if (wide && tab != Tab.Settings && !selecting) NavigationRail(containerColor = LumoraColors.NavBar) {
            destinations.forEach { (item, filled, outlined) ->
                NavigationRailItem(selected = tab == item, onClick = { openTab(item) },
                    icon = { Icon(if (tab == item) filled else outlined, contentDescription = null) }, label = { Text(item.name) })
            }
        }
        AlbumZoomHost(albumZoom, Modifier.weight(1f).fillMaxHeight()) {
        Column(Modifier.fillMaxSize()) {
            if (selecting) {
                SelectionBar(
                    // As tall as the header it replaces, so the grid doesn't jump under the finger.
                    minHeight = with(LocalDensity.current) { headerHeight.toDp() },
                    count = selected.size,
                    onClear = { selected.clear() },
                    onSelectAll = {
                        val all = if (showBin) binItems.map { it.key } else when {
                            openAlbum != null -> openAlbumPhotos; showAlbumVideos -> shownVideos; showAlbumAllPhotos -> shownAllPhotos; else -> filteredHomePhotos
                        }.map { it.key }
                        selected.clear(); selected.addAll(all)
                    }
                )
            } else {
                Box(Modifier.onSizeChanged { headerHeight = it.height }) {
                Header(
                    tab = tab,
                    album = openAlbum,
                    photoCount = if (showBin) binItems.size else if (showAlbumAllPhotos) albumPhotos.size else timeline.size,
                    loading = loading,
                    photoFilter = when { showBin -> "Deleted"; showDuplicates -> "Duplicates"; showAlbumVideos -> "Videos"; showAlbumAllPhotos -> "All"; else -> "Home" },
                    videoCount = if (showAlbumVideos) albumVideos.size else videoCount,
                    searchOpen = searchOpen,
                    search = search,
                    canSearch = hasAccess && tab != Tab.Settings && (tab == Tab.Photos || openAlbum != null || showAlbumVideos || showAlbumAllPhotos),
                    onSearchToggle = { searchOpen = !searchOpen; if (!searchOpen) search = "" },
                    onSearchChange = { search = it },
                    onBack = { albumZoom.closeSoon { if (showBin) showBin = false else if (showDuplicates) showDuplicates = false else if (showAlbumVideos) showAlbumVideos = false else if (showAlbumAllPhotos) showAlbumAllPhotos = false else if (mediaFilter != "Home") mediaFilter = "Home" else openAlbumKey = null; search = ""; searchOpen = false } },
                    onSettings = { goTo(Tab.Settings) },
                    onCloseSettings = { tab = lastTab },
                    onAlbumActions = { actionsFor = openAlbum?.key },
                    sort = if (hasAccess && tab != Tab.Settings && !showBin && (tab == Tab.Photos || openAlbum != null || showAlbumVideos || showAlbumAllPhotos)) gridSort else null,
                    onSortChange = { GridSortSetting.set(context, it) }
                )
                }
            }

            if (hasAccess && partialAccess && !selecting && tab == Tab.Photos) Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text("Lumora sees only the photos you picked.", color = LumoraColors.TextSecondary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                TextButton(onClick = { permissionLauncher.launch(permissions) }) { Text("Choose more") }
            }

            val screen = when {
                !hasAccess -> "access"
                tab == Tab.Settings -> "settings"
                tab == Tab.Photos -> "photos"
                openAlbum != null -> "album:${openAlbum.key}"
                showBin -> "deleted"
                showDuplicates -> "duplicates"
                showAlbumAllPhotos -> "all"
                showAlbumVideos -> "videos"
                else -> "albums"
            }
            // Each screen is drawn from its own key, so the one leaving keeps its content while it animates out.
            Box(Modifier.fillMaxSize().pullToRefresh(isRefreshing = pullRefreshing, state = pullRefreshState,
                enabled = hasAccess && screen != "access" && screen != "settings", onRefresh = { pullRefresh() })) {
            AnimatedContent(targetState = screen, modifier = Modifier.fillMaxSize()
                .graphicsLayer { val scale = 1f - 0.1f * backProgress; scaleX = scale; scaleY = scale },
                transitionSpec = { if (motion.screens && !albumZoom.active) screenTransition(initialState, targetState) else EnterTransition.None togetherWith ExitTransition.None }, label = "screen") { shown ->
            // Keeps each screen's scroll position, so Back returns to where you were.
            screenStates.SaveableStateProvider(shown) {
            when {
                shown == "access" -> PermissionPrompt(blocked = accessBlocked) {
                    if (accessBlocked) context.startActivity(android.content.Intent(
                        android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${context.packageName}")))
                    else permissionLauncher.launch(permissions)
                }
                loadFailed && photos.isEmpty() && shown != "settings" -> EmptyState(false, "Couldn't load your photos.",
                    actionLabel = "Try again") { scope.launch { refresh() } }
                shown == "settings" -> SettingsScreen(
                    albums = visibleDeviceAlbums,
                    homeAlbumMode = homeAlbumMode,
                    homeAlbumId = homeAlbumId,
                    photoDismissDirection = photoDismissDirection,
                    onPhotoDismissDirectionChange = { photoDismissDirection = it; settings.edit().putString("photo_dismiss_direction", it).apply() },
                    secureScreenshots = secureScreenshots,
                    binKeepDays = binKeepDays,
                    onBinKeepDaysChange = { days ->
                        binKeepDays = days
                        RecentlyDeleted.setKeepDays(context, days)
                        scope.launch { refresh() }
                    },
                    motion = motion,
                    onMotionChange = {
                        motion = it
                        settings.edit().putBoolean("motion_photos", it.photos).putBoolean("motion_screens", it.screens)
                            .putBoolean("motion_pull", it.pull).apply()
                    },
                    onSecureScreenshotsChange = {
                        secureScreenshots = it
                        settings.edit().putBoolean("secure_screenshots", it).apply()
                    },
                    lumoraOnly = lib.lumoraOnly,
                    onUnhideAll = {
                        val folders = lib.lumoraOnly
                        scope.launch {
                            val failed = withContext(Dispatchers.IO) { folders.filterNot { LumoraOnlyFolders.disable(context, it) } }
                            updateLibrary { current -> current.copy(lumoraOnly = current.lumoraOnly.filter { it in failed }) }
                            toast(if (failed.isEmpty()) "All ${folders.size} albums are unhidden." else
                                "${folders.size - failed.size} albums unhidden. ${failed.size} couldn't be reached and stay hidden.")
                            refresh()
                        }
                    },
                    onRepair = {
                        if (!LumoraOnlyFolders.hasAllFilesAccess()) {
                            toast("Turn on All files access for Lumora, then tap Repair again.")
                            if (Build.VERSION.SDK_INT >= 30) runCatching {
                                context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                                    Uri.parse("package:${context.packageName}")))
                            }
                        } else scope.launch {
                            toast("Checking hidden and unhidden albums…")
                            val hiddenFolders = library?.lumoraOnly.orEmpty()
                            val (hidden, listed, merged) = withContext(Dispatchers.IO) {
                                Triple(LumoraOnlyFolders.repairHidden(context, hiddenFolders), LumoraOnlyFolders.repairUnlisted(context),
                                    LumoraOnlyFolders.mergeSplitRestores(context))
                            }
                            val albumsNow = allAlbums
                            duplicateMatches = withContext(Dispatchers.IO) { runCatching { DuplicateAlbums.find(context, albumsNow) }.getOrDefault(emptyList()) }
                            toast(when {
                                hidden == 0 && listed == 0 && merged == 0 -> "Nothing needed repairing."
                                else -> listOfNotNull(
                                    if (hidden > 0) "Hid $hidden items other galleries still showed." else null,
                                    if (listed > 0) "Listed $listed photos and videos again." else null,
                                    if (merged > 0) "Put $merged videos back with their photos, so split albums are one album again." else null
                                ).joinToString(" ")
                            })
                            refresh()
                        }
                    },
                    onModeChange = { homeAlbumMode = it; settings.edit().putString("home_album_mode", it).apply() },
                    onAlbumChange = { homeAlbumId = it; settings.edit().putString("home_album_id", it).apply() },
                    onShowEverywhere = { folder ->
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { LumoraOnlyFolders.disable(context, folder) }
                            if (ok) {
                                updateLibrary { it.copy(lumoraOnly = it.lumoraOnly - folder) }
                                toast("${folder.name} is unhidden and shows in every gallery again.")
                                refresh()
                            } else toast("Lumora couldn't reach that folder. Check it still exists.")
                        }
                    }
                )
                shown == "photos" -> {
                    PhotoGrid(filteredHomePhotos, selected, loading, grouped = search.isBlank(),
                        emptyText = if (search.isNotBlank()) "No media match \"$search\"" else "No media found",
                        emptyAction = if (search.isNotBlank()) "Clear search" else "Look again",
                        onEmptyAction = { if (search.isNotBlank()) search = "" else pullRefresh() },
                        onOpen = { openPhoto(filteredHomePhotos, it) }, onLongPress = ::toggle, locator = thumbnailLocator,
                        sort = gridSort, showAlbumNames = homeAlbumMode == "all")
                }
                shown.startsWith("album:") -> {
                    val album = allAlbums.firstOrNull { "album:${it.key}" == shown }
                    val albumSorted = remember(album, gridRank) { inGridOrder(album?.photos.orEmpty()) }
                    val albumItems = albumSorted.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
                    PhotoGrid(albumItems, selected, loading, grouped = search.isBlank(),
                        emptyText = if (search.isNotBlank()) "Nothing here matches \"$search\""
                            else if (album?.kind == AlbumSummary.Kind.Lumora) "Select photos in Photos, then tap Add to album" else "This album is empty",
                        emptyAction = if (search.isNotBlank()) "Clear search" else if (album?.kind == AlbumSummary.Kind.Lumora) "Go to Photos" else null,
                        onEmptyAction = { if (search.isNotBlank()) search = "" else goTo(Tab.Photos) },
                        onOpen = { openPhoto(albumItems, it) }, onLongPress = ::toggle, locator = thumbnailLocator,
                        sort = gridSort, showAlbumNames = album?.kind == AlbumSummary.Kind.Lumora)
                }
                shown == "deleted" -> RecentlyDeletedScreen(
                    items = binItems, selected = selected, loading = loading, keepDays = binKeepDays,
                    waitingCount = binNeedsApproval.size,
                    onOpen = { item -> if (selecting) { if (item.key in selected) selected.remove(item.key) else selected.add(item.key) } else binViewerKey = item.key },
                    onLongPress = { item -> if (item.key in selected) selected.remove(item.key) else selected.add(item.key) },
                    onRestoreAll = { runBin(binAction(BinAction.Kind.Restore, binItems)) },
                    onDeleteAll = { runBin(binAction(BinAction.Kind.DeleteForever, binItems)) },
                    onDeleteWaiting = { runBin(BinAction(BinAction.Kind.Purge, media = binNeedsApproval)) },
                    onChangeKeep = { goTo(Tab.Settings) }
                )
                shown == "all" -> PhotoGrid(shownAllPhotos,
                    selected, loading, grouped = search.isBlank(),
                    emptyText = if (search.isNotBlank()) "No photos match \"$search\"" else "No photos found on this device.",
                    emptyAction = if (search.isNotBlank()) "Clear search" else "Look again",
                    onEmptyAction = { if (search.isNotBlank()) search = "" else pullRefresh() },
                    onOpen = { openPhoto(shownAllPhotos, it) }, onLongPress = ::toggle, locator = thumbnailLocator, sort = gridSort)
                shown == "videos" -> {
                    Column(Modifier.fillMaxSize()) {
                        if (!videoAccess) {
                            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Text("Video access is limited. Allow access to show all videos.",
                                    color = LumoraColors.TextSecondary, fontSize = 12.sp, modifier = Modifier.weight(1f))
                                TextButton(onClick = {
                                    if (Build.VERSION.SDK_INT >= 33) videoPermissionLauncher.launch(Manifest.permission.READ_MEDIA_VIDEO)
                                    else permissionLauncher.launch(permissions)
                                }) { Text("Allow") }
                            }
                        }
                        PhotoGrid(shownVideos, selected, loading, grouped = search.isBlank(),
                            emptyText = if (search.isNotBlank()) "No videos match \"$search\"" else if (!videoAccess) "Allow video access to see your videos." else "No videos found on this device.",
                            onOpen = { openPhoto(shownVideos, it) }, onLongPress = ::toggle, locator = thumbnailLocator, sort = gridSort)
                    }
                }
                shown == "duplicates" -> DuplicatesScreen(
                    scan = duplicateScan,
                    groups = duplicateScan.current(photoByKey),
                    albumsOf = { key -> lib.albums.filter { key in it.items }.map { it.name } },
                    onScan = { duplicateScan.start(scope, context, photos) },
                    onView = { copies, photo -> viewer = copies to photo.key },
                    onKeepOne = { toast("Keep at least one copy of each.") },
                    onDelete = { copies, standIns -> deleteFromGallery(copies, standIns) }
                )
                else -> AlbumsScreen(
                    photos = timeline,
                    videoAccess = videoAccess,
                    pinnedAlbums = (visibleLumoraAlbums + visibleDeviceAlbums).filter { it.key in pinned },
                    onOpenAll = { freshScreen("all"); showAlbumAllPhotos = true; showAlbumVideos = false; selected.clear(); search = ""; searchOpen = false },
                    onOpenVideos = { freshScreen("videos"); showAlbumVideos = true; showAlbumAllPhotos = false; selected.clear(); search = ""; searchOpen = false },
                    duplicatesLabel = duplicateScan.label(duplicateScan.current(photoByKey)?.sumOf { it.items.size - 1 }),
                    onOpenDuplicates = { freshScreen("duplicates"); showDuplicates = true; selected.clear(); search = ""; searchOpen = false },
                    binCount = binItems.size,
                    binVideoCount = binItems.count { it.isVideo },
                    onOpenBin = { freshScreen("deleted"); showBin = true; showAlbumVideos = false; showAlbumAllPhotos = false; selected.clear(); search = ""; searchOpen = false },
                    onRequestVideoAccess = {
                        if (Build.VERSION.SDK_INT >= 33) videoPermissionLauncher.launch(Manifest.permission.READ_MEDIA_VIDEO)
                        else permissionLauncher.launch(permissions)
                    },
                    lumoraAlbums = visibleLumoraAlbums,
                    deviceAlbums = visibleDeviceAlbums,
                    pinned = pinned,
                    albumSort = albumSort,
                    loading = loading,
                    onSort = { albumSort = it; preferences.edit().putString("album_sort", it).apply() },
                    onOpen = { freshScreen("album:${it.key}"); openAlbumKey = it.key },
                    onOpenMemories = { viewer = it to it.first().key },
                    onCreate = { createAlbum = true },
                    onTogglePin = ::togglePin,
                    onActions = { actionsFor = it.key },
                    reveal = reveal
                )
            }
            }
            }
                PullToRefreshDefaults.Indicator(state = pullRefreshState, isRefreshing = pullRefreshing,
                    modifier = Modifier.align(Alignment.TopCenter))
            }
        }
        }
        }
    }

    // Private Space waits behind the page that slides away (Water), or grows over it from the lock
    // tile (Fill); the two screens never fade through each other. When Lumora leaves the screen it
    // closes at once, so no frame of it is left to show when the app comes back.
    val pulling by remember { derivedStateOf { reveal.pull.value > 0.001f } }
    val behindPage = reveal.style == PrivatePullStyle.Water
    if (!privateMounted && pulling && behindPage && motion.pull) Box(Modifier.zIndex(-1f)) { PrivatePullBackdrop(reveal) }
    if (privateMounted) {
        // Block touches from reaching the gallery underneath.
        Box(Modifier.zIndex(if (behindPage) -1f else 0f).fillMaxSize().privateMorph(reveal)
            .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
            PrivateSpaceScreen(
                onRestoreToLumora = { privateAlbum, restoredUris ->
                    scope.launch {
                        refresh()
                        val restoredKeys = photos.filter { it.uri in restoredUris }.map { it.key }
                        if (privateAlbum.sourceLumoraAlbumId == null) {
                            // A phone folder went back to where it came from; there is no Lumora album to rebuild.
                        } else if (restoredKeys.size == restoredUris.size) {
                            val landedIn = photos.filter { it.uri in restoredUris }.map { it.relativePath.trim('/') }.distinct().singleOrNull()
                            updateLibrary { current ->
                                val sourceId = privateAlbum.sourceLumoraAlbumId
                                val existing = current.albums.firstOrNull { it.id == sourceId || it.name.equals(privateAlbum.name, ignoreCase = true) }
                                val next = if (existing != null) current.addTo(existing.id, restoredKeys)
                                    else current.createAlbum(privateAlbum.name, restoredKeys).first
                                val album = next.albums.firstOrNull { it.id == existing?.id } ?: next.albums.lastOrNull()
                                if (album != null && album.folder == null && landedIn != null &&
                                    landedIn.startsWith(PhoneAlbums.LUMORA_ALBUMS_FOLDER + "/", ignoreCase = true) &&
                                    next.albums.none { it.folder.equals(landedIn, ignoreCase = true) }) next.withFolder(album.id, landedIn)
                                else next
                            }
                            toast("${restoredKeys.size} items restored to Lumora in ${privateAlbum.name}.")
                        } else {
                            toast("Files were moved back, but Lumora couldn't rebuild the ${privateAlbum.name} album. The files are in your galleries.")
                        }
                    }
                },
                onClose = {
                    privateInstantClose = false; privateOpen = false
                    privateIncoming = emptyList()
                    addToPrivateEnabled = PrivateSpaceSettings.addPhotosEnabled(context)
                    if (privateIncomingFromShare) onShareDone()
                },
                galleryPhotos = photos,
                incoming = privateIncoming,
                incomingFromShare = privateIncomingFromShare,
                onIncomingHandled = { privateIncoming = emptyList() },
                onOriginalsChanged = {
                    addToPrivateEnabled = PrivateSpaceSettings.addPhotosEnabled(context)
                    scope.launch { refresh() }
                },
                reveal = reveal,
                ready = privateReady
            )
        }
    }

    actionsFor?.let { albumKey ->
        val album = allAlbums.firstOrNull { it.key == albumKey }
        if (album == null) LaunchedEffect(albumKey) { actionsFor = null }
        else ActionSheet(album.name, onDismiss = { actionsFor = null }) {
            fun row(action: () -> Unit): () -> Unit = { actionsFor = null; action() }
            val isPinned = album.key in pinned
            SheetRow(Icons.Rounded.PushPin, if (isPinned) "Unpin album" else "Pin album", onClick = row { togglePin(album) })
            if (album.photos.isNotEmpty()) SheetRow(Icons.Rounded.Wallpaper, "Change cover", onClick = row { coverPickerKey = album.key })
            when (album.kind) {
                // "Picked" is only Lumora's list of photos picked in an older version, not a folder.
                AlbumSummary.Kind.Device -> if (album.key == "picked")
                    SheetRow(Icons.Rounded.DeleteOutline, "Remove album", LumoraColors.Danger, onClick = row { removePickedAlbum = true })
                else SheetRow(Icons.Rounded.VisibilityOff, "Hide album", onClick = row {
                    if (Build.VERSION.SDK_INT < 29 || album.folderPath.isBlank()) toast("This album's folder can't be hidden on this phone.")
                    else if (LumoraOnlyFolders.hasAllFilesAccess()) hideAlbum(album) { LumoraOnlyFolders.enableDirect(context, album) }
                    else lumoraOnlyCandidate = album
                })
                AlbumSummary.Kind.LumoraOnly -> SheetRow(Icons.Rounded.Visibility, "Unhide album", onClick = row {
                    val folder = lib.lumoraOnly.firstOrNull { it.key == album.key }
                    if (folder == null) toast("Lumora couldn't find that folder's setting.")
                    else scope.launch {
                        val ok = withContext(Dispatchers.IO) { LumoraOnlyFolders.disable(context, folder) }
                        if (ok) {
                            updateLibrary { it.copy(lumoraOnly = it.lumoraOnly - folder) }
                            toast("${folder.name} is unhidden and shows in every gallery again.")
                            refresh()
                        } else toast("Lumora couldn't reach that folder. Check it still exists.")
                    }
                })
                AlbumSummary.Kind.Lumora -> Unit
            }
            SheetRow(Icons.Rounded.Lock, "Move to Private Space", onClick = row { encryptAlbumCandidate = album })
            if (album.kind == AlbumSummary.Kind.Lumora) {
                SheetRow(Icons.Rounded.Edit, "Rename album", onClick = row { renameAlbum = lib.albums.firstOrNull { it.key == album.key } })
                SheetRow(Icons.Rounded.DeleteOutline, "Remove album", LumoraColors.Danger, onClick = row { deleteAlbum = lib.albums.firstOrNull { it.key == album.key } })
            }
        }
    }

    viewer?.let { (list, key) ->
        // Opened from an album: any of its items can become the album's cover.
        val coverAlbum = openAlbum?.takeIf { tab == Tab.Albums }
        val coverAlbumKeys = remember(coverAlbum) { coverAlbum?.photos?.map { it.key }?.toSet().orEmpty() }
        PhotoViewer(list, key, dragToCloseDirection = photoDismissDirection, locator = thumbnailLocator, animate = motion.photos,
            dated = true, messages = snackbarHost,
            onDelete = { photo -> deleteFromGallery(listOf(photo)) },
            onSetCover = if (coverAlbum == null) null else ({ photo ->
                setAlbumCover(coverAlbum.key, photo.key)
                toast("Album cover set for ${coverAlbum.name}.")
            }),
            canSetCover = { it.key in coverAlbumKeys },
            onClose = { viewer = null })
    }
    coverPickerKey?.let { albumKey ->
        val album = allAlbums.firstOrNull { it.key == albumKey }
        if (album == null) LaunchedEffect(albumKey) { coverPickerKey = null }
        else {
            val items = remember(album, gridRank) { inGridOrder(album.photos) }
            CoverPickerScreen(album.name, items, keyOf = { it.key }, nameOf = { it.name },
                currentKey = album.cover?.key, chosen = album.hasChosenCover,
                onPick = { photo -> setAlbumCover(album.key, photo.key); coverPickerKey = null; toast("Album cover set for ${album.name}.") },
                onUseDefault = { setAlbumCover(album.key, null); coverPickerKey = null; toast("${album.name} uses its usual cover again.") },
                onClose = { coverPickerKey = null }) { photo ->
                Box(Modifier.fillMaxSize()) {
                    AsyncImage(photo.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                    if (photo.isVideo) VideoDurationBadge(rememberVideoDuration(photo), Modifier.align(Alignment.BottomEnd).padding(6.dp))
                }
            }
        }
    }
    binViewerKey?.takeIf { binItems.isNotEmpty() }?.let { key ->
        PhotoViewer(binItems.map { it.asPhoto() }, key, dragToCloseDirection = photoDismissDirection, animate = motion.photos,
            messages = snackbarHost,
            canShare = false,
            onRestore = { photo -> binItems.firstOrNull { it.key == photo.key }?.let { runBin(binAction(BinAction.Kind.Restore, listOf(it))) } },
            onDelete = { photo -> binItems.firstOrNull { it.key == photo.key }?.let { runBin(binAction(BinAction.Kind.DeleteForever, listOf(it))) } },
            deleteForever = true, onClose = { binViewerKey = null })
    }
    if (duplicateMatches.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { if (duplicateProgress == null) duplicateMatches = emptyList() },
            title = { Text(if (duplicateMatches.size == 1) "An album is a copy of another" else "${duplicateMatches.size} albums are copies of others") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text("Every photo and video in these albums is also in the other album, with the same name and size. " +
                        "Lumora checks each file byte for byte before anything moves, and only the copies go to Recently deleted.",
                        color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    duplicateMatches.forEach { match ->
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(LumoraColors.Surface).padding(12.dp)) {
                            Text("${match.extra.name}: ${itemsText(match.pairs.size)}", color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
                            Text("Copy of ${match.kept.name}. Copies are in ${match.extra.relativePath.ifBlank { match.extra.folderPath }.trim('/')}; " +
                                "${match.kept.name} stays as it is.", color = LumoraColors.TextMuted, fontSize = 12.sp)
                            TextButton(enabled = duplicateProgress == null, contentPadding = PaddingValues(0.dp), onClick = {
                                scope.launch {
                                    duplicateProgress = "Checking ${match.extra.name}…"
                                    val same = withContext(Dispatchers.IO) {
                                        DuplicateAlbums.verified(context, match) { done, total -> duplicateProgress = "Checking ${done + 1} of $total" }
                                    }
                                    duplicateProgress = null
                                    duplicateMatches = emptyList()
                                    val differ = match.pairs.size - same.size
                                    if (same.isEmpty()) {
                                        resultNotice = ResultNotice("Nothing moved", "None of the files in ${match.extra.name} matched ${match.kept.name} byte for byte, so Lumora left both albums alone.")
                                    } else {
                                        if (differ > 0) toast("${itemsText(differ)} in ${match.extra.name} weren't exact copies and stay where they are.")
                                        // Lumora or Android asks before anything goes to Recently deleted.
                                        deleteFromGallery(same)
                                    }
                                }
                            }) { Text("Move copies to Recently deleted") }
                        }
                    }
                    duplicateProgress?.let { Text(it, color = LumoraColors.TextSecondary, fontSize = 12.sp) }
                }
            },
            confirmButton = { TextButton(enabled = duplicateProgress == null, onClick = { duplicateMatches = emptyList() }) { Text("Not now") } }
        )
    }

    resultNotice?.let { notice ->
        AlertDialog(
            onDismissRequest = { resultNotice = null },
            title = { Text(notice.title) },
            text = { Text(notice.text) },
            confirmButton = { TextButton(onClick = { resultNotice = null }) { Text("Done") } }
        )
    }

    confirmBin?.let { action ->
        val n = action.total
        val permanent = action.kind == BinAction.Kind.DeleteForever || action.kind == BinAction.Kind.Purge ||
            (action.kind == BinAction.Kind.Trash && !RecentlyDeleted.androidBin && action.media.isNotEmpty())
        val onlyPicked = action.kind == BinAction.Kind.Trash && action.picked.size == n
        AlertDialog(
            onDismissRequest = { confirmBin = null },
            title = { Text(when {
                onlyPicked -> "Remove ${itemsText(n)} from Lumora?"
                permanent -> "Delete ${itemsText(n)} for good?"
                else -> "Move ${itemsText(n)} to Recently deleted?"
            }) },
            text = { Text(when {
                onlyPicked -> "You picked these with Android's photo picker, so Lumora only shows them. The originals stay where they are."
                action.kind == BinAction.Kind.Trash && permanent -> "Android 10 and older has no Recently deleted, so phone photos and videos can't be restored. Hidden albums' items still go to Recently deleted."
                permanent -> "They can't be restored."
                else -> "You can restore them from Albums > Recently deleted for ${dayText(binKeepDays)}." +
                    if (action.picked.isEmpty()) "" else
                        " The ${itemsText(action.picked.size)} you picked with Android's photo picker only leave Lumora."
            }) },
            confirmButton = {
                TextButton(onClick = { confirmBin = null; runBin(action, confirmed = true) }) {
                    Text(if (onlyPicked) "Remove ${itemsText(n)}" else if (permanent) "Delete ${itemsText(n)} for good" else "Delete ${itemsText(n)}", color = LumoraColors.Danger)
                }
            },
            dismissButton = { TextButton(onClick = { confirmBin = null }) { Text("Cancel") } }
        )
    }

    // Add to album opens full screen. Pinned albums come first, then Lumora's albums, then the
    // phone's albums, hidden ones included (as the Albums tab shows them). Private Space albums
    // are never listed here.
    AnimatedVisibility(
        visible = showAddToAlbum,
        enter = if (!motion.screens) EnterTransition.None else slideInVertically(tween(300, easing = FastOutSlowInEasing)) { it / 8 } + fadeIn(tween(220)),
        exit = if (!motion.screens) ExitTransition.None else fadeOut(tween(180))
    ) {
        AddToAlbumScreen(
            count = addToAlbumCount,
            pinnedAlbums = (visibleLumoraAlbums + visibleDeviceAlbums).filter { it.key in pinned && pickerCanAdd(it, lib) },
            lumoraAlbums = visibleLumoraAlbums.filter { it.key !in pinned },
            phoneAlbums = visibleDeviceAlbums.filter { it.key !in pinned && pickerCanAdd(it, lib) },
            canMove = PhoneAlbums.canMove,
            move = phoneAlbumMove && PhoneAlbums.canMove,
            onMoveChange = { phoneAlbumMove = it },
            onClose = { showAddToAlbum = false },
            onNewLumoraAlbum = { showAddToAlbum = false; newAlbumFromSelection = true },
            onNewPhoneAlbum = { newPhoneAlbumFromSelection = true },
            onPickLumora = { album -> startLumoraAlbumTransfer(album.key.removePrefix("lumora:")) },
            onPickPhone = { album ->
                startPhoneTransfer(PhoneAlbums.target(album, lib.lumoraOnly.firstOrNull { it.key == album.key }?.treeUri))
            }
        )
    }

    encryptAlbumCandidate?.let { album ->
        AlertDialog(
            onDismissRequest = { if (encryptProgress == null) encryptAlbumCandidate = null },
            icon = { Icon(Icons.Rounded.EnhancedEncryption, null, tint = LumoraColors.Accent) },
            title = { Text("Move ${album.name} to Private Space") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Lumora encrypts and checks all ${album.photos.size} photos and videos, then asks Android to remove the originals.",
                        color = LumoraColors.TextSecondary)
                    encryptProgress?.let { ProgressWithTile(it, encryptProgressFraction) }
                }
            },
            confirmButton = {
                TextButton(enabled = encryptProgress == null, onClick = {
                    val activity = context as? FragmentActivity
                    if (activity == null) { toast("Secure authentication isn't available here."); return@TextButton }
                    if (PrivateSpaceLock.availability(context) != PrivateSpaceLock.Availability.Ready) {
                        toast("Set up a phone screen lock before using Private Space."); return@TextButton
                    }
                    PrivateSpaceLock.authenticate(activity, onSuccess = {
                        scope.launch {
                            encryptProgress = "Encrypting and verifying…"
                            encryptProgressFraction = 0f
                            try {
                                val store = PrivateSpaceStore(context)
                                val result = withContext(Dispatchers.IO) {
                                    store.importGalleryAlbum(album.name, album.photos,
                                        sourceLumoraAlbumId = album.key.removePrefix("lumora:").takeIf { album.kind == AlbumSummary.Kind.Lumora }) { done, total, phase ->
                                        encryptProgress = "$phase ${minOf(done + 1, total)} of $total"
                                        encryptProgressFraction = done / total.coerceAtLeast(1).toFloat()
                                    }
                                }
                                encryptProgress = "Checking originals before removal…"
                                val safeMediaUris = withContext(Dispatchers.IO) { store.verifiedMediaStoreSources(result).distinct() }
                                val outcome = withContext(Dispatchers.IO) {
                                    store.deleteVerifiedGallerySources(result, onProgress = { done, total ->
                                        encryptProgress = "Removing originals ${done + 1} of $total"
                                        encryptProgressFraction = done / total.coerceAtLeast(1).toFloat()
                                    }, skipUris = safeMediaUris.toSet())
                                }
                                val allSources = album.photos.map { it.uri }.distinct()
                                val allMediaUris = allSources.filter { it.authority == "media" && it.scheme == "content" }
                                if (Build.VERSION.SDK_INT >= 30 && safeMediaUris.isNotEmpty()) {
                                    val request = withContext(Dispatchers.IO) {
                                        android.provider.MediaStore.createDeleteRequest(context.contentResolver, safeMediaUris)
                                    }
                                    pendingEncryptedMove = PendingEncryptedMove(
                                        album, safeMediaUris, allMediaUris, allSources.size, outcome.deleted, outcome.kept, outcome.keptNames
                                    )
                                    encryptAlbumCandidate = null
                                    encryptedDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                } else {
                                    val complete = outcome.kept == 0 && outcome.deleted == allSources.size
                                    if (complete) finishEncryptedMove(album)
                                    val keptCount = allSources.size - outcome.deleted
                                    resultNotice = if (complete) ResultNotice("Moved to Private Space",
                                        "${result.album.itemCount} items are encrypted and every original was removed.")
                                    else ResultNotice("Some originals are still in your gallery",
                                        "${album.name} is safely encrypted in Private Space, but $keptCount of ${allSources.size} originals " +
                                            "couldn't be removed, so the album still shows in your gallery." +
                                            (if (outcome.keptNames.isNotEmpty()) " Still there: ${namesText(outcome.keptNames, keptCount)}." else "") +
                                            (if (album.kind == AlbumSummary.Kind.LumoraOnly && !LumoraOnlyFolders.hasAllFilesAccess())
                                                " Hidden albums need All files access for Lumora to remove them." else "") +
                                            " You can delete them yourself; the encrypted copies are already checked.")
                                    encryptAlbumCandidate = null
                                    refresh()
                                }
                            } catch (error: Throwable) {
                                resultNotice = ResultNotice("Couldn't move to Private Space",
                                    (error.message ?: "Encryption failed.") + " Your originals weren't changed.")
                                encryptAlbumCandidate = null
                            } finally { encryptProgress = null }
                        }
                    }, onError = { message -> if (message != null) toast(message) })
                }) { Text("Move as encrypted") }
            },
            dismissButton = {
                TextButton(enabled = encryptProgress == null, onClick = { encryptAlbumCandidate = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    lumoraOnlyCandidate?.let { album ->
        AlertDialog(
            onDismissRequest = { lumoraOnlyCandidate = null },
            icon = { Icon(Icons.Rounded.VisibilityOff, null) },
            title = { Text("Hide ${album.name}?") },
            text = {
                Text("Other gallery apps, WhatsApp and other media pickers will stop showing this album. Lumora keeps showing it, " +
                    "and nothing is moved or deleted. " +
                    if (Build.VERSION.SDK_INT >= 30) "Next, turn on All files access for Lumora once. After that, hiding an album is one tap."
                    else "Next, Android asks you to allow the \"${album.folderPath.trim('/')}\" folder.")
            },
            confirmButton = {
                TextButton(onClick = {
                    val settings = android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:${context.packageName}"))
                    if (Build.VERSION.SDK_INT < 30 || runCatching { allFilesAccessLauncher.launch(settings) }.isFailure) {
                        lumoraOnlyPicker.launch(LumoraOnlyFolders.initialUri(album.folderPath))
                    }
                }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { lumoraOnlyCandidate = null }) { Text("Cancel") } }
        )
    }

    if (createAlbum || newAlbumFromSelection) {
        NameDialog("New album", "", "Create", onDismiss = { createAlbum = false; newAlbumFromSelection = false }) { name ->
            var newId: String? = null
            updateLibrary { current -> current.createAlbum(name).let { (next, album) -> newId = album.id; next } }
            val fromSelection = newAlbumFromSelection
            createAlbum = false; newAlbumFromSelection = false
            if (fromSelection) newId?.let { startLumoraAlbumTransfer(it) }
        }
    }

    if (newPhoneAlbumFromSelection) {
        NameDialog("New phone album", "", "Create", onDismiss = { newPhoneAlbumFromSelection = false }) { name ->
            newPhoneAlbumFromSelection = false
            val target = PhoneAlbums.newAlbumTarget(name)
            if (target == null) toast("That name can't be used for a folder. Try letters or numbers.") else startPhoneTransfer(target)
        }
    }

    transferProgress?.let { text ->
        AlertDialog(
            onDismissRequest = {},
            icon = { Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.Accent) },
            title = { Text("Adding to album") },
            text = {
                Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    FillTile(transferFraction, Modifier.size(112.dp))
                    Text("$text · ${(transferFraction * 100).toInt()}%", color = LumoraColors.TextSecondary,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                }
            },
            // Stops after the file in hand; what's done stays done.
            confirmButton = { TextButton(onClick = { stopTransfer.set(true) }) { Text("Cancel") } }
        )
    }

    allFilesNeededFor?.let { name ->
        AlertDialog(
            onDismissRequest = { allFilesNeededFor = null },
            icon = { Icon(Icons.Rounded.FolderOpen, null) },
            title = { Text("Allow Lumora to save into $name?") },
            text = {
                Text("Android lets apps save into folders like Camera and Pictures, but other folders, such as WhatsApp's, " +
                    "need All files access. Turn it on for Lumora, then tap Add to album again. The photos that weren't added are still selected.")
            },
            confirmButton = {
                TextButton(onClick = {
                    allFilesNeededFor = null
                    if (Build.VERSION.SDK_INT >= 30) runCatching {
                        context.startActivity(android.content.Intent(android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:${context.packageName}")))
                    }
                }) { Text("Open settings") }
            },
            dismissButton = { TextButton(onClick = { allFilesNeededFor = null }) { Text("Not now") } }
        )
    }

    renameAlbum?.let { album ->
        NameDialog("Rename album", album.name, "Rename", onDismiss = { renameAlbum = null }) { name ->
            updateLibrary { it.renameAlbum(album.id, name) }
            renameAlbum = null
        }
    }

    deleteAlbum?.let { album ->
        AlertDialog(
            onDismissRequest = { deleteAlbum = null },
            title = { Text("Delete \"${album.name}\"?") },
            text = {
                Text(if (album.folder != null) "Only the album is removed. Its ${album.items.size} photos stay on your phone, " +
                        "in ${album.folder.trim('/')}, and in Photos."
                    else "Only the album is removed. Its ${album.items.size} photos stay on your phone and in Photos.")
            },
            confirmButton = {
                TextButton(onClick = {
                    updateLibrary { it.deleteAlbum(album.id) }
                    pinned.remove(album.key); preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
                    if (openAlbumKey == album.key) openAlbumKey = null
                    deleteAlbum = null
                }) { Text("Delete album", color = LumoraColors.Danger) }
            },
            dismissButton = { TextButton(onClick = { deleteAlbum = null }) { Text("Cancel") } }
        )
    }
    if (removePickedAlbum) {
        AlertDialog(
            onDismissRequest = { removePickedAlbum = false },
            title = { Text("Remove \"Picked\"?") },
            text = { Text("Only the album is removed from Lumora. No photo or video is deleted from your phone.") },
            confirmButton = {
                TextButton(onClick = {
                    removePickedAlbum = false
                    updateLibrary { it.copy(pickedMedia = emptyList()) }
                    pinned.remove("picked"); preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
                    setAlbumCover("picked", null)
                    if (openAlbumKey == "picked") openAlbumKey = null
                    scope.launch { refresh() }
                }) { Text("Remove album", color = LumoraColors.Danger) }
            },
            dismissButton = { TextButton(onClick = { removePickedAlbum = false }) { Text("Cancel") } }
        )
    }
}

// ---- Header and selection ------------------------------------------------------------------------

@Composable
private fun Header(
    tab: Tab,
    album: AlbumSummary?,
    photoCount: Int,
    loading: Boolean,
    photoFilter: String,
    videoCount: Int,
    searchOpen: Boolean,
    search: String,
    canSearch: Boolean,
    onSearchToggle: () -> Unit,
    onSearchChange: (String) -> Unit,
    onBack: () -> Unit,
    onSettings: () -> Unit,
    onCloseSettings: () -> Unit,
    sort: GridSort? = null,
    onSortChange: (GridSort) -> Unit = {},
    onAlbumActions: () -> Unit = {}
) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 6.dp)) {
        if (searchOpen && canSearch) {
            SearchTopBar(search, onSearchChange, "Search by file name", onClose = onSearchToggle)
        } else Row(verticalAlignment = Alignment.CenterVertically) {
            if ((album != null && tab == Tab.Albums) || (tab == Tab.Photos && photoFilter != "Home") || (tab == Tab.Albums && photoFilter in listOf("Videos", "All", "Deleted", "Duplicates"))) {
                IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
            } else Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    when {
                        tab == Tab.Settings -> "Settings"
                        album != null -> album.name
                        tab == Tab.Albums && photoFilter == "Videos" -> "Videos"
                        tab == Tab.Albums && photoFilter == "All" -> "All photos"
                        tab == Tab.Albums && photoFilter == "Deleted" -> "Recently deleted"
                        tab == Tab.Albums && photoFilter == "Duplicates" -> "Duplicates"
                        tab == Tab.Albums -> "Albums"
                        tab == Tab.Photos && photoFilter == "All" -> "All photos"
                        tab == Tab.Photos && photoFilter == "Videos" -> "Videos"
                        else -> "Photos"
                    },
                    color = LumoraColors.TextPrimary, fontSize = if (album != null) 24.sp else 32.sp, fontFamily = TitleFont,
                    fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    when {
                        tab == Tab.Settings -> "Make Lumora yours"
                        album != null -> album.photos.size.let { "$it item${if (it == 1) "" else "s"}" } +
                            if (album.kind == AlbumSummary.Kind.LumoraOnly) " · hidden" else ""
                        (tab == Tab.Photos || tab == Tab.Albums) && photoFilter == "Videos" -> "$videoCount videos"
                        tab == Tab.Albums && photoFilter == "All" -> "$photoCount photos"
                        tab == Tab.Albums && photoFilter == "Deleted" -> itemsText(photoCount)
                        tab == Tab.Albums && photoFilter == "Duplicates" -> "Exact copies"
                        tab == Tab.Photos && photoFilter == "All" -> "$photoCount items"
                        loading && photoCount == 0 -> "Finding your photos…"
                        else -> "$photoCount items"
                    },
                    color = LumoraColors.TextSecondary, fontSize = 13.sp
                )
            }
            if (sort != null) GridSortButton(sort, onSortChange)
            if (canSearch) {
                IconButton(onClick = onSearchToggle) { Icon(Icons.Rounded.Search, "Search photos", tint = LumoraColors.TextPrimary) }
            }
            if (tab == Tab.Settings) {
                IconButton(onClick = onCloseSettings) { Icon(Icons.Rounded.Close, "Close settings", tint = LumoraColors.TextPrimary) }
            } else if (album == null) {
                IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, "Settings", tint = LumoraColors.TextPrimary) }
            } else {
                IconButton(onClick = onAlbumActions) { Icon(Icons.Rounded.MoreVert, "Options for ${album.name}", tint = LumoraColors.TextPrimary) }
            }
        }
    }
}

@Composable
private fun SelectionBar(minHeight: androidx.compose.ui.unit.Dp, count: Int, onClear: () -> Unit, onSelectAll: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = minHeight).background(LumoraColors.Surface).padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClear) { Icon(Icons.Rounded.Close, "Cancel selection", tint = LumoraColors.TextPrimary) }
        Text("$count selected", color = LumoraColors.TextPrimary, fontSize = 18.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        TextButton(onClick = onSelectAll) { Text("Select all") }
    }
}

@Composable
private fun SelectionActions(
    inLumoraAlbum: Boolean,
    inBin: Boolean,
    onDelete: () -> Unit,
    onRestore: () -> Unit,
    onMoveToPrivate: (() -> Unit)?,
    onShare: () -> Unit,
    onAddToAlbum: () -> Unit,
    onRemoveFromAlbum: () -> Unit
) {
    Surface(color = LumoraColors.NavBar) {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 4.dp, vertical = 6.dp)) {
            if (inBin) {
                BarAction(Icons.Rounded.RestoreFromTrash, "Restore", onClick = onRestore)
                BarAction(Icons.Rounded.DeleteForever, "Delete", LumoraColors.Danger, onClick = onDelete)
            } else {
                BarAction(Icons.Rounded.Share, "Share", onClick = onShare)
                BarAction(Icons.Rounded.LibraryAdd, "Add to album", onClick = onAddToAlbum)
                if (onMoveToPrivate != null) BarAction(Icons.Rounded.EnhancedEncryption, "Private", onClick = onMoveToPrivate)
                BarAction(Icons.Rounded.DeleteOutline, "Delete", LumoraColors.Danger, onClick = onDelete)
                if (inLumoraAlbum) BarAction(Icons.Rounded.RemoveCircleOutline, "Remove from album", onClick = onRemoveFromAlbum)
            }
        }
    }
}

/**
 * Shares gallery photos and videos through Android's share menu. Only gallery items reach here: Private Space has its own
 * screen. Lumora's own "MemoryBook album" is put first for photos, since Android leaves it out when Lumora opens the menu.
 */
private fun shareGalleryItems(context: android.content.Context, items: List<GalleryPhoto>) {
    val uris = ArrayList(items.map { it.uri })
    val type = when {
        items.size == 1 -> items.first().mimeType.ifBlank { "*/*" }
        items.all { it.mimeType.startsWith("image/") } -> "image/*"
        items.all { it.mimeType.startsWith("video/") } -> "video/*"
        else -> "*/*"
    }
    val share = (if (uris.size == 1) android.content.Intent(android.content.Intent.ACTION_SEND)
        .putExtra(android.content.Intent.EXTRA_STREAM, uris.first())
    else android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE)
        .putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)).apply {
        setType(type)
        // Lets the receiving app read every item, not just the first.
        clipData = android.content.ClipData.newRawUri(null, uris.first()).also { clip ->
            uris.drop(1).forEach { clip.addItem(android.content.ClipData.Item(it)) }
        }
        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    val chooser = android.content.Intent.createChooser(share, if (items.size == 1) "Share" else "Share ${items.size} items")
    if (items.all { it.mimeType.startsWith("image/") && it.uri.scheme != "file" }) {
        chooser.putExtra(android.content.Intent.EXTRA_INITIAL_INTENTS, arrayOf(android.content.Intent(share)
            .setClassName(context, "com.aman.lumora.memorybook.MemoryBookShareActivity")))
    }
    runCatching { context.startActivity(chooser) }
        .onFailure { android.widget.Toast.makeText(context, "No app can share these.", android.widget.Toast.LENGTH_SHORT).show() }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddToAlbumScreen(
    count: Int,
    pinnedAlbums: List<AlbumSummary>,
    lumoraAlbums: List<AlbumSummary>,
    phoneAlbums: List<AlbumSummary>,
    canMove: Boolean,
    move: Boolean,
    onMoveChange: (Boolean) -> Unit,
    onClose: () -> Unit,
    onNewLumoraAlbum: () -> Unit,
    onNewPhoneAlbum: () -> Unit,
    onPickLumora: (AlbumSummary) -> Unit,
    onPickPhone: (AlbumSummary) -> Unit
) {
    BackHandler(onBack = onClose)
    var searchOpen by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    // Back leaves the search before it leaves the screen.
    BackHandler(enabled = searchOpen) { searchOpen = false; search = "" }
    val shownPinned = pinnedAlbums.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val shownLumora = lumoraAlbums.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val shownPhone = phoneAlbums.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    // Blocks touches from reaching the gallery underneath.
    Box(Modifier.fillMaxSize().background(LumoraColors.Background)
        .pointerInput(Unit) { awaitPointerEventScope { while (true) awaitPointerEvent() } }) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            if (searchOpen) {
                SearchTopBar(search, { search = it }, "Search albums", onClose = { searchOpen = false; search = "" },
                    modifier = Modifier.padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 4.dp))
            } else Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
                Column(Modifier.weight(1f)) {
                    Text("Add $count to album", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont,
                        fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Text("Pick a Lumora album or a phone album", color = LumoraColors.TextSecondary, fontSize = 13.sp)
                }
                IconButton(onClick = { searchOpen = true }) { Icon(Icons.Rounded.Search, "Search albums", tint = LumoraColors.TextPrimary) }
            }
            if (canMove) {
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 2.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Copy or move:", color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    PillChip("Copy", selected = !move, leading = if (!move) Icons.Rounded.Check else null) { onMoveChange(false) }
                    PillChip("Move", selected = move, leading = if (move) Icons.Rounded.Check else null) { onMoveChange(true) }
                }
            }
            val albumGrid = rememberLazyGridState()
            Box(Modifier.fillMaxSize().navigationBarsPadding()) {
            LazyVerticalGrid(
                columns = GridCells.Adaptive(minSize = 104.dp),
                state = albumGrid,
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (shownPinned.isNotEmpty()) {
                    item(key = "pinned-header", span = { GridItemSpan(maxLineSpan) }) {
                        PickerSectionHeader("Pinned", "Your pinned albums, in the same order as the Albums tab.")
                    }
                    items(shownPinned, key = { "pinned:" + it.key }) { album ->
                        PickerAlbumTile(album, pinned = true) {
                            if (album.kind == AlbumSummary.Kind.Lumora) onPickLumora(album) else onPickPhone(album)
                        }
                    }
                }
                item(key = "lumora-header", span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.padding(top = if (shownPinned.isNotEmpty()) 10.dp else 0.dp)) {
                        PickerSectionHeader("Lumora albums",
                            if (move) "Moves the files into the album's own folder in Pictures/Lumora."
                            else "Saves a copy in the album's own folder in Pictures/Lumora. The originals stay where they are.")
                    }
                }
                if (search.isBlank()) item(key = "new-lumora") { PickerNewTile("New album", "In Pictures/Lumora", Icons.Rounded.Add, onNewLumoraAlbum) }
                items(shownLumora, key = { it.key }) { album -> PickerAlbumTile(album) { onPickLumora(album) } }
                item(key = "phone-header", span = { GridItemSpan(maxLineSpan) }) {
                    Box(Modifier.padding(top = 10.dp)) {
                        PickerSectionHeader("Phone albums",
                            if (move) "Moves the files into that folder on your phone. Hidden albums stay hidden from other apps."
                            else "Saves a copy in that folder on your phone. The originals stay where they are.")
                    }
                }
                if (search.isBlank()) item(key = "new-phone") { PickerNewTile("New phone album", "In Pictures", Icons.Rounded.CreateNewFolder, onNewPhoneAlbum) }
                items(shownPhone, key = { it.key }) { album -> PickerAlbumTile(album) { onPickPhone(album) } }
                if (search.isNotBlank() && shownPinned.isEmpty() && shownLumora.isEmpty() && shownPhone.isEmpty()) {
                    item(key = "no-match", span = { GridItemSpan(maxLineSpan) }) {
                        Text("No albums match \"$search\"", color = LumoraColors.TextSecondary, modifier = Modifier.padding(vertical = 24.dp))
                    }
                }
            }
            TimelineScroller(rememberGridSource(albumGrid))
            }
        }
    }
}

/** Lumora albums, phone albums with a real folder, and hidden albums Lumora still has access to. */
private fun pickerCanAdd(album: AlbumSummary, lib: Library): Boolean = when (album.kind) {
    AlbumSummary.Kind.Lumora -> true
    AlbumSummary.Kind.Device -> album.key.startsWith("device:") && album.relativePath.isNotBlank()
    AlbumSummary.Kind.LumoraOnly -> lib.lumoraOnly.any { it.key == album.key }
}

@Composable
internal fun PickerSectionHeader(title: String, subtitle: String) {
    Column(Modifier.fillMaxWidth().padding(horizontal = 4.dp)) {
        Text(title, color = LumoraColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
    }
}

@Composable
private fun PickerAlbumTile(album: AlbumSummary, pinned: Boolean = false, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).clickable(onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            val cover = album.cover
            if (cover != null) AsyncImage(cover.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(32.dp))
        }
        Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(album.name, color = LumoraColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false))
                if (pinned) Icon(Icons.Rounded.PushPin, "Pinned", tint = LumoraColors.Accent, modifier = Modifier.padding(start = 3.dp).size(12.dp))
            }
            Text(buildString {
                append(album.photos.size.let { "$it item${if (it == 1) "" else "s"}" })
                if (album.kind == AlbumSummary.Kind.LumoraOnly) append(" · hidden")
                if (album.kind == AlbumSummary.Kind.Device && pinned) append(" · phone")
            }, color = LumoraColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
internal fun PickerNewTile(label: String, subtitle: String, icon: ImageVector, onClick: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).border(1.dp, LumoraColors.Outline, RoundedCornerShape(16.dp))
        .clickable(onClick = onClick)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1f), contentAlignment = Alignment.Center) {
            Box(Modifier.size(48.dp).clip(CircleShape).background(LumoraColors.Accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = LumoraColors.Accent)
            }
        }
        Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
            Text(label, color = LumoraColors.Accent, fontSize = 13.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
    }
}

// ---- Photos grid ----------------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeShortcutCard(
    title: String, countText: String, icon: androidx.compose.ui.graphics.vector.ImageVector,
    cover: Uri?, actionLabel: String?, onClick: () -> Unit, zoomId: String? = null
) {
    val press = remember { MutableInteractionSource() }
    val zoom = LocalAlbumZoom.current
    Surface(color = LumoraColors.Surface, shape = RoundedCornerShape(16.dp),
        modifier = Modifier.pressShrink(press).fillMaxWidth().heightIn(min = 104.dp)
            .then(if (zoomId != null) Modifier.albumZoomOrigin(zoomId) else Modifier)
            .clickable(interactionSource = press, indication = LocalIndication.current,
                onClick = { if (zoomId != null) zoom.openFrom(zoomId, onClick) else onClick() })) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(76.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh),
                contentAlignment = Alignment.Center) {
                if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(icon, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(30.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                // Two lines, so a longer name like "Recently deleted" shows whole instead of being cut.
                Text(title, color = LumoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 17.sp)
                Text(actionLabel ?: countText, color = LumoraColors.TextSecondary, fontSize = 12.sp,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, lineHeight = 15.sp)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun HomeAlbumCard(album: AlbumSummary, onOpen: () -> Unit, onTogglePin: () -> Unit, onActions: () -> Unit) {
    val press = remember { MutableInteractionSource() }
    val zoom = LocalAlbumZoom.current
    val zoomId = "pinned:${album.key}"
    Column(Modifier.pressShrink(press).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .combinedClickable(interactionSource = press, indication = LocalIndication.current,
            onClick = { zoom.openFrom(zoomId, onOpen) }, onLongClick = onActions)) {
        Box(Modifier.albumZoomOrigin(zoomId).fillMaxWidth().aspectRatio(1.08f).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            val cover = album.cover
            if (cover != null) AsyncImage(cover.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(36.dp))
            IconButton(onClick = onTogglePin, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(Icons.Rounded.PushPin, "Pin or unpin ${album.name}", tint = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(4.dp).size(16.dp))
            }
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(album.name, color = LumoraColors.TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(mediaCountText(album.photos), color = LumoraColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun PhotoGrid(
    photos: List<GalleryPhoto>,
    selected: MutableList<String>,
    loading: Boolean,
    grouped: Boolean,
    emptyText: String,
    onOpen: (GalleryPhoto) -> Unit,
    onLongPress: (GalleryPhoto) -> Unit,
    locator: ThumbnailLocator? = null,
    cornerLabel: ((GalleryPhoto) -> String?)? = null,
    sort: GridSort? = null,
    showAlbumNames: Boolean = true,
    emptyAction: String? = null,
    onEmptyAction: () -> Unit = {}
) {
    if (photos.isEmpty()) { EmptyState(loading, emptyText, actionLabel = emptyAction, onAction = onEmptyAction); return }
    // Date sorts show a header for each day, as Today, Yesterday or the date, with the place beside it.
    val days = remember(photos, grouped, sort) {
        if (!grouped || sort == null || !sort.field.isDate) null
        else DayGroups.group(photos, { sort.dayOf(it, GridSort.gallery) ?: 0L })
    }
    val gridState = rememberLazyGridState()
    // Grid position of each photo, so the viewer can scroll back to the one it closes on.
    val indexByKey = remember(photos, days) {
        val map = HashMap<String, Int>(photos.size * 2)
        var index = 0
        if (days == null) photos.forEach { map[it.key] = index++ }
        else days.forEach { day -> index++; day.items.forEach { map[it.key] = index++ } }
        map
    }
    val keys = remember(photos) { photos.map { it.key } }
    val gridContext = LocalContext.current
    val timeline = rememberPhotoGridSource(gridState,
        remember(photos, days) { days?.map { it.items.size }?.toIntArray() ?: intArrayOf(photos.size) },
        headers = days != null, labels = rememberTimelineLabels(photos, sort, GridSort.gallery))
    Box(Modifier.fillMaxSize()) {
    LazyVerticalGrid(GridCells.Adaptive(GridTileSize.current(gridContext).dp), state = gridState,
        modifier = Modifier.fillMaxSize().pinchToResizeGrid().thumbnailSource(locator, gridState) { indexByKey[it] }
            .dragToSelect(gridState, keys, selected, startPadding = 3.dp),
        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        if (days == null) photoTiles(photos, selected, onOpen, onLongPress, locator, cornerLabel)
        else days.forEachIndexed { i, day ->
            item(span = { GridItemSpan(maxLineSpan) }, key = "day:$i:${day.epochDay}", contentType = "day") {
                GalleryDayHeader(day.title, day.items, showAlbumNames)
            }
            photoTiles(day.items, selected, onOpen, onLongPress, locator, cornerLabel)
        }
    }
    TimelineScroller(timeline)
    }
}

internal fun LazyGridScope.photoTiles(
    items: List<GalleryPhoto>,
    selected: List<String>,
    onOpen: (GalleryPhoto) -> Unit,
    onLongPress: (GalleryPhoto) -> Unit,
    locator: ThumbnailLocator?,
    cornerLabel: ((GalleryPhoto) -> String?)?
) {
    items(items, key = { it.key }, contentType = { "photo" }) { photo ->
        val isSelected = photo.key in selected
        // Long press is handled by the grid (press and slide to select more); screen readers still get it here.
        val press = remember { MutableInteractionSource() }
        Box(Modifier.animateItem().pressShrink(press).fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(4.dp))
            .clickable(interactionSource = press, indication = LocalIndication.current, role = Role.Image) { onOpen(photo) }
            .semantics {
                contentDescription = photo.name; this.selected = isSelected
                onLongClick(if (isSelected) "Unselect" else "Select") { onLongPress(photo); true }
            }) {
            // Selection eases the tile in rather than snapping.
            val inset by animateDpAsState(if (isSelected) 8.dp else 0.dp, spring(stiffness = Spring.StiffnessMediumLow), label = "tileInset")
            AsyncImage(photo.uri, null, Modifier.fillMaxSize().padding(inset)
                .clip(RoundedCornerShape(4.dp + inset / 2)).background(LumoraColors.SurfaceHigh), contentScale = ContentScale.Crop,
                onSuccess = { state -> locator?.rememberThumbnail(photo.key, state.result.memoryCacheKey) })
            if (photo.isVideo) {
                VideoDurationBadge(rememberVideoDuration(photo), Modifier.align(Alignment.BottomEnd).padding(6.dp))
            }
            cornerLabel?.invoke(photo)?.let { label ->
                Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                    modifier = Modifier.align(Alignment.BottomStart).padding(6.dp).clip(RoundedCornerShape(8.dp))
                        .background(Color.Black.copy(alpha = 0.55f)).padding(horizontal = 6.dp, vertical = 2.dp))
            }
            if (selected.isNotEmpty()) SelectionCheck(isSelected, Modifier.align(Alignment.TopStart))
        }
    }
}

// ---- Recently deleted -------------------------------------------------------------------------------

@Composable
private fun RecentlyDeletedScreen(
    items: List<RecentlyDeleted.Item>,
    selected: MutableList<String>,
    loading: Boolean,
    keepDays: Int,
    waitingCount: Int,
    onOpen: (RecentlyDeleted.Item) -> Unit,
    onLongPress: (RecentlyDeleted.Item) -> Unit,
    onRestoreAll: () -> Unit,
    onDeleteAll: () -> Unit,
    onDeleteWaiting: () -> Unit,
    onChangeKeep: () -> Unit
) {
    val now = remember(items) { System.currentTimeMillis() / 1000 }
    val photos = remember(items) { items.map { it.asPhoto() } }
    val byKey = remember(items) { items.associateBy { it.key } }
    Column(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp)) {
            Text("Deleted photos and videos stay here for ${dayText(keepDays)}, then they're deleted for good." +
                if (!RecentlyDeleted.androidBin) " On this Android version only hidden albums use Recently deleted." else "",
                color = LumoraColors.TextSecondary, fontSize = 13.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onChangeKeep, contentPadding = PaddingValues(horizontal = 0.dp)) { Text("Change how long") }
                Spacer(Modifier.weight(1f))
                if (items.isNotEmpty() && selected.isEmpty()) {
                    TextButton(onClick = onRestoreAll) { Text("Restore all") }
                    TextButton(onClick = onDeleteAll) { Text("Delete all", color = LumoraColors.Danger) }
                }
            }
            if (waitingCount > 0) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.Surface)
                    .padding(start = 14.dp, end = 4.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("${itemsText(waitingCount)} are past ${dayText(keepDays)}. Android needs your OK to delete them.",
                        color = LumoraColors.TextPrimary, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    TextButton(onClick = onDeleteWaiting) { Text("Delete now") }
                }
            }
        }
        PhotoGrid(photos, selected, loading, grouped = false, emptyText = "Nothing in Recently deleted",
            onOpen = { photo -> byKey[photo.key]?.let(onOpen) }, onLongPress = { photo -> byKey[photo.key]?.let(onLongPress) },
            cornerLabel = { photo -> byKey[photo.key]?.let { BinRules.daysLeftLabel(BinRules.daysLeft(it.deletedAtSeconds, keepDays, now)) } })
    }
}

// ---- Albums -----------------------------------------------------------------------------------------

@Composable
private fun AlbumsScreen(
    photos: List<GalleryPhoto>,
    videoAccess: Boolean,
    pinnedAlbums: List<AlbumSummary>,
    onOpenAll: () -> Unit,
    onOpenVideos: () -> Unit,
    duplicatesLabel: String,
    onOpenDuplicates: () -> Unit,
    binCount: Int,
    binVideoCount: Int,
    onOpenBin: () -> Unit,
    onRequestVideoAccess: () -> Unit,
    lumoraAlbums: List<AlbumSummary>,
    deviceAlbums: List<AlbumSummary>,
    pinned: List<String>,
    albumSort: String,
    loading: Boolean,
    onSort: (String) -> Unit,
    onOpen: (AlbumSummary) -> Unit,
    onOpenMemories: (List<GalleryPhoto>) -> Unit,
    onCreate: () -> Unit,
    onTogglePin: (AlbumSummary) -> Unit,
    onActions: (AlbumSummary) -> Unit,
    reveal: PrivateReveal
) {
    val memories = remember(photos) {
        val day = SimpleDateFormat("MM-dd", Locale.getDefault())
        val year = SimpleDateFormat("yyyy", Locale.getDefault())
        val now = Date()
        photos.filter { photo ->
            val date = Date(photo.dateSeconds * 1000)
            day.format(date) == day.format(now) && year.format(date) != year.format(now)
        }
    }
    val listState = rememberLazyGridState()
    val thumbArea = remember { TimelineThumbArea() }
    // The pull-down into Private Space is picked up by the page around this tab, which moves.
    DisposableEffect(reveal, listState) {
        reveal.listAtTop = { listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0 }
        // A touch on the scroll dot drags the dot, never the pull.
        reveal.blocked = { thumbArea.bounds?.contains(it) == true }
        onDispose { reveal.listAtTop = { false }; reveal.blocked = { false }; reveal.albums = null }
    }
    Box(Modifier.fillMaxSize().onGloballyPositioned { reveal.albums = it }) {
        LazyVerticalGrid(columns = GridCells.Fixed(2), state = listState,
            modifier = Modifier.fillMaxSize().graphicsLayer { translationY = reveal.listOffset(this) },
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            if (memories.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Surface(onClick = { onOpenMemories(memories) }, color = LumoraColors.Surface, shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.heightIn(min = 124.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            Text("On this day", color = LumoraColors.TextPrimary, fontSize = 17.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text(if (memories.size == 1) "1 memory from a previous year" else "${memories.size} memories from previous years",
                                color = LumoraColors.TextSecondary, fontSize = 13.sp)
                        }
                        AsyncImage(memories.first().uri, null,
                            Modifier.size(width = 112.dp, height = 88.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pinned", color = LumoraColors.TextPrimary, fontSize = 20.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text("${pinnedAlbums.size + 4}", color = LumoraColors.TextSecondary, fontSize = 12.sp)
                }
            }
            item { HomeShortcutCard("All photos", mediaCountText(photos), Icons.Rounded.PhotoLibrary, photos.firstOrNull()?.uri, null, onOpenAll, zoomId = "shortcut:all") }
            item {
                val videos = remember(photos) { photos.filter { it.isVideo } }
                HomeShortcutCard("Videos", mediaCountText(0, videos.size), Icons.Rounded.Videocam, videos.firstOrNull()?.uri,
                    if (videoAccess) null else "Allow access", if (videoAccess) onOpenVideos else onRequestVideoAccess,
                    zoomId = if (videoAccess) "shortcut:videos" else null)
            }
            // No cover picture: deleted photos shouldn't greet you on the Albums tab.
            item { HomeShortcutCard("Recently deleted", mediaCountText(binCount - binVideoCount, binVideoCount), Icons.Rounded.DeleteOutline, null, null, onOpenBin, zoomId = "shortcut:deleted") }
            item { HomeShortcutCard("Duplicates", duplicatesLabel, Icons.Rounded.ContentCopy, null, null, onOpenDuplicates, zoomId = "shortcut:duplicates") }
            items(pinnedAlbums, key = { "album-shortcut:${it.key}" }) { album ->
                HomeAlbumCard(album, onOpen = { onOpen(album) }, onTogglePin = { onTogglePin(album) }, onActions = { onActions(album) })
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                SectionLabel("Your albums") {
                    TextButton(onClick = onCreate) { Icon(Icons.Rounded.Add, null, Modifier.size(18.dp)); Spacer(Modifier.width(4.dp)); Text("New album") }
                }
            }
            if (lumoraAlbums.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).border(1.dp, LumoraColors.Outline, RoundedCornerShape(16.dp))
                    .clickable(onClick = onCreate).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.AddPhotoAlternate, null, tint = LumoraColors.Accent)
                    Spacer(Modifier.width(14.dp))
                    Text("Make an album, then long-press photos in Photos to add them. Your files aren't moved.",
                        color = LumoraColors.TextSecondary, fontSize = 13.sp)
                }
            }
            items(lumoraAlbums, key = { it.key }) { album ->
                Box(Modifier.animateItem()) { AlbumRow(album, album.key in pinned, onOpen, onActions) }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                SectionLabel("On this device", Modifier.padding(top = 8.dp)) { SortButton(albumSort, onSort) }
            }
            if (deviceAlbums.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                EmptyState(loading, "No albums found", Modifier.height(220.dp))
            }
            items(deviceAlbums, key = { it.key }) { album ->
                Box(Modifier.animateItem()) { AlbumRow(album, album.key in pinned, onOpen, onActions) }
            }
        }
        TimelineScroller(rememberGridSource(listState), thumbArea)
        // Fill's tile. With pull-down motion off it is also how Water shows the pull.
        val showing by remember(reveal) { derivedStateOf { reveal.pull.value > 0.01f && reveal.open.value == 0f } }
        if (showing && (reveal.style == PrivatePullStyle.Fill || !reveal.follow)) {
            PullLockTile(reveal, Modifier.align(Alignment.TopCenter).graphicsLayer {
                translationY = reveal.tileCenter(this) - 36.dp.toPx()
            })
        }
    }
}

private fun screenDepth(screen: String) = when {
    screen == "settings" -> 2
    screen.startsWith("album:") || screen == "all" || screen == "videos" || screen == "deleted" || screen == "duplicates" -> 1
    else -> 0
}

/** Going deeper slides in from the right, going back slides in from the left, switching tabs cross-fades. */
private fun screenTransition(from: String, to: String): ContentTransform {
    // Opening a screen slides in a quarter width and fades; Back reverses it; tabs only fade.
    val slide = tween<IntOffset>(350, easing = CubicBezierEasing(0.05f, 0.7f, 0.1f, 1f))
    val forward = screenDepth(to) > screenDepth(from)
    val back = screenDepth(to) < screenDepth(from)
    return when {
        forward -> (slideInHorizontally(slide) { it / 4 } + fadeIn(tween(250))) togetherWith fadeOut(tween(150))
        back -> (slideInHorizontally(slide) { -it / 4 } + fadeIn(tween(250))) togetherWith
            (slideOutHorizontally(slide) { it / 4 } + fadeOut(tween(150)))
        else -> fadeIn(tween(250, delayMillis = 100)) togetherWith fadeOut(tween(100))
    }
}

private fun View.thresholdHaptic(reached: Boolean) {
    performHapticFeedback(when {
        Build.VERSION.SDK_INT >= 34 -> if (reached) HapticFeedbackConstants.GESTURE_THRESHOLD_ACTIVATE else HapticFeedbackConstants.GESTURE_THRESHOLD_DEACTIVATE
        reached -> HapticFeedbackConstants.LONG_PRESS
        else -> HapticFeedbackConstants.CLOCK_TICK
    })
}

private fun View.confirmHaptic() {
    performHapticFeedback(if (Build.VERSION.SDK_INT >= 30) HapticFeedbackConstants.CONFIRM else HapticFeedbackConstants.VIRTUAL_KEY)
}

@Composable
private fun SortButton(current: String, onSort: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    TextButton(onClick = { open = true }) {
        Icon(Icons.Rounded.Sort, null, Modifier.size(17.dp)); Spacer(Modifier.width(5.dp)); Text(current, fontSize = 12.sp)
    }
    if (open) ActionSheet("Sort albums by", onDismiss = { open = false }, fullHeight = true) {
        listOf("Name A–Z", "Most photos", "Recently updated").forEach { option ->
            SheetChoice(option, current == option) { onSort(option); open = false }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumRow(
    album: AlbumSummary,
    isPinned: Boolean,
    onOpen: (AlbumSummary) -> Unit,
    onActions: (AlbumSummary) -> Unit
) {
    val press = remember { MutableInteractionSource() }
    val zoom = LocalAlbumZoom.current
    val zoomId = "row:${album.key}"
    Column(Modifier.pressShrink(press).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .combinedClickable(interactionSource = press, indication = LocalIndication.current,
            onClick = { zoom.openFrom(zoomId) { onOpen(album) } }, onLongClick = { onActions(album) })) {
        Box(Modifier.albumZoomOrigin(zoomId).fillMaxWidth().aspectRatio(1.15f)
            .clip(RoundedCornerShape(topStart = 16.dp, topEnd = 16.dp))
            .background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            val cover = album.cover
            if (cover != null) AsyncImage(cover.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(42.dp))
            // A dark disc keeps the dots visible on a bright cover.
            IconButton(onClick = { onActions(album) }, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(Icons.Rounded.MoreVert, "Options for ${album.name}", tint = Color.White,
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape).padding(4.dp))
            }
        }
        Column(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(album.name, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium, fontSize = 14.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (isPinned) {
                    Spacer(Modifier.width(4.dp))
                    Icon(Icons.Rounded.PushPin, "Pinned", tint = LumoraColors.Accent, modifier = Modifier.size(13.dp))
                }
            }
            Text(buildString {
                append(mediaCountText(album.photos))
                if (album.kind == AlbumSummary.Kind.LumoraOnly) append(" · hidden")
            }, color = LumoraColors.TextSecondary, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

// ---- Settings -----------------------------------------------------------------------------------------

@Composable
private fun SettingsScreen(
    albums: List<AlbumSummary>,
    homeAlbumMode: String,
    homeAlbumId: String,
    photoDismissDirection: String,
    onPhotoDismissDirectionChange: (String) -> Unit,
    secureScreenshots: Boolean,
    onSecureScreenshotsChange: (Boolean) -> Unit,
    binKeepDays: Int,
    onBinKeepDaysChange: (Int) -> Unit,
    motion: MotionSettings,
    onMotionChange: (MotionSettings) -> Unit,
    lumoraOnly: List<Library.LumoraOnlyFolder>,
    onModeChange: (String) -> Unit,
    onAlbumChange: (String) -> Unit,
    onShowEverywhere: (Library.LumoraOnlyFolder) -> Unit,
    onUnhideAll: () -> Unit,
    onRepair: () -> Unit
) {
    var sheet by remember { mutableStateOf<String?>(null) }
    val selectedAlbum = albums.firstOrNull { it.key.removePrefix("device:") == homeAlbumId }
    val swipeChoices = listOf(Triple("down", "Swipe down", "Drag the photo downward to close"),
        Triple("up", "Swipe up", "Drag the photo upward to close"),
        Triple("both", "Swipe either way", "Drag up or down to close"),
        Triple("off", "Off", "Vertical dragging won't close the photo"))
    val homeChoices = listOf(Triple("all", "All photos", "Every photo on this phone"),
        Triple("camera", "Camera only", "Photos from the Camera album"),
        Triple("album", "One album", "Pick the album"))
    val settingsList = rememberLazyListState()
    val settingsContext = LocalContext.current
    Box(Modifier.fillMaxSize()) {
    LazyColumn(Modifier.fillMaxSize(), state = settingsList, contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { SectionLabel("Photos tab") }
        item { SettingsValue("Shows", homeChoices.firstOrNull { it.first == homeAlbumMode }?.second ?: "All photos") { sheet = "home" } }
        if (homeAlbumMode == "album") item { SettingsValue("Album", selectedAlbum?.name ?: "None chosen") { sheet = "album" } }
        item { SectionLabel("Photo viewer", Modifier.padding(top = 8.dp)) }
        item { SettingsValue("Swipe to close", swipeChoices.firstOrNull { it.first == photoDismissDirection }?.second ?: "Swipe down") { sheet = "swipe" } }
        item { SectionLabel("Scrolling", Modifier.padding(top = 12.dp)) }
        item { SettingsValue("Scroll dot moves by", ScrollStepSetting.current(settingsContext).label) { sheet = "step" } }
        item { SectionLabel("Motion", Modifier.padding(top = 12.dp)) }
        item {
            SettingsSwitch("Photo open and close animation", "Photos grow out of their thumbnail and shrink back into it.",
                motion.photos) { onMotionChange(motion.copy(photos = it)) }
        }
        item {
            SettingsSwitch("Screen transitions", "Albums grow out of their card, and screens slide and fade as you move around Lumora.",
                motion.screens) { onMotionChange(motion.copy(screens = it)) }
        }
        item {
            SettingsSwitch("Pull-down motion and vibration", "The albums follow your finger and the phone vibrates when the pull is long enough.",
                motion.pull) { onMotionChange(motion.copy(pull = it)) }
        }
        item { SectionLabel("Video", Modifier.padding(top = 12.dp)) }
        item {
            val context = LocalContext.current
            var videoGestures by remember { mutableStateOf(videoGesturesEnabled(context)) }
            SettingsSwitch("Video gestures", "Double tap the sides to skip 10 seconds, slide to seek, slide up or down for brightness and volume, hold for 2x. Also in Private Space.",
                videoGestures) {
                videoGestures = it
                context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE).edit().putBoolean("video_gestures", it).apply()
            }
        }
        item { SectionLabel("Recently deleted", Modifier.padding(top = 12.dp)) }
        item { SettingsValue("Keep deleted items for", dayText(binKeepDays)) { sheet = "keep" } }
        item {
            Text("Lumora clears older items when you open it. Without All files access, Android asks you first. Android empties its own bin after 30 days whatever this says.",
                color = LumoraColors.TextMuted, fontSize = 12.sp)
        }
        item { SectionLabel("Privacy", Modifier.padding(top = 12.dp)) }
        item {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
                    .toggleable(value = secureScreenshots, role = Role.Switch, onValueChange = onSecureScreenshotsChange)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Block screenshots", color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    Text(
                        if (secureScreenshots) "Enabled across Lumora, including Private Space and photo viewers."
                        else "Screenshots and screen recording are allowed across Lumora, including Private Space.",
                        color = LumoraColors.TextSecondary, fontSize = 12.sp
                    )
                }
                Switch(checked = secureScreenshots, onCheckedChange = null)
            }
        }
        agentSettingsItems { SectionLabel(it, Modifier.padding(top = 12.dp)) }
        memoryBookSettingsItems { SectionLabel(it, Modifier.padding(top = 12.dp)) }
        item { SectionLabel("Hidden albums", Modifier.padding(top = 12.dp)) }
        if (lumoraOnly.isEmpty()) {
            item {
                Text("Choose \"Hide album\" on an album to keep it out of other gallery apps and media pickers. Nothing is moved.",
                    color = LumoraColors.TextSecondary, fontSize = 13.sp)
            }
        }
        items(lumoraOnly, key = { it.treeUri }) { folder ->
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(folder.name, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
                    Text(folder.folderPath, color = LumoraColors.TextMuted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
                TextButton(onClick = { onShowEverywhere(folder) }) { Text("Unhide") }
            }
        }
        if (lumoraOnly.size > 1) {
            item {
                TextButton(onClick = onUnhideAll, modifier = Modifier.fillMaxWidth()) { Text("Unhide all ${lumoraOnly.size} albums") }
            }
        }
        item {
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).padding(start = 14.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Album empty, split in two, doubled, or hidden album still showing?", color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
                    Text("Fixes how Android lists your albums, so hidden ones drop out of other galleries, unhidden ones come back, and albums moved out of Private Space in two parts become one. It also finds albums that are copies of another; their copies go to Recently deleted only if you tap to move them.",
                        color = LumoraColors.TextMuted, fontSize = 12.sp)
                }
                TextButton(onClick = onRepair) { Text("Repair") }
            }
        }
    }
    TimelineScroller(rememberListSource(settingsList))
    }
    sheet?.let { open ->
        fun done() { sheet = null }
        ActionSheet(when (open) { "home" -> "Photos tab shows"; "album" -> "Album"; "swipe" -> "Swipe to close"; "step" -> "Scroll dot moves by"; else -> "Keep deleted items for" }, ::done) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                when (open) {
                    "home" -> homeChoices.forEach { (value, title, detail) ->
                        SettingsChoice(title, detail, homeAlbumMode == value) { onModeChange(value); if (value == "album") sheet = "album" else done() }
                    }
                    "album" -> albums.filter { it.kind == AlbumSummary.Kind.Device }.forEach { album ->
                        val id = album.key.removePrefix("device:")
                        SettingsChoice(album.name, "${album.photos.size} photos", homeAlbumId == id) { onAlbumChange(id); done() }
                    }
                    "swipe" -> swipeChoices.forEach { (value, title, detail) ->
                        SettingsChoice(title, detail, photoDismissDirection == value) { onPhotoDismissDirectionChange(value); done() }
                    }
                    "step" -> ScrollStep.entries.forEach { step ->
                        SettingsChoice(step.label, step.detail, ScrollStepSetting.current(settingsContext) == step) {
                            ScrollStepSetting.set(settingsContext, step); done()
                        }
                    }
                    else -> BinRules.KEEP_CHOICES.forEach { days ->
                        SettingsChoice(dayText(days), when (days) {
                            1 -> "Deleted for good the next day"
                            7 -> "One week"
                            15 -> "About two weeks"
                            else -> "The longest Android allows"
                        }, binKeepDays == days) { onBinKeepDaysChange(days); done() }
                    }
                }
            }
        }
    }
}

/** A setting shown with its current value; tapping it opens the choices. */
@Composable
private fun SettingsValue(title: String, value: String, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
        .clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, color = LumoraColors.TextPrimary, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Spacer(Modifier.width(12.dp))
        Text(value, color = LumoraColors.TextSecondary, fontSize = 14.sp)
    }
}

@Composable
private fun SettingsSwitch(title: String, subtitle: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
            .toggleable(value = checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
private fun SettingsChoice(title: String, subtitle: String, selected: Boolean, inset: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = if (inset) 16.dp else 0.dp).clip(RoundedCornerShape(16.dp))
        .background(LumoraColors.Surface).selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
        RadioButton(selected = selected, onClick = null)
    }
}

// ---- Shared states ---------------------------------------------------------------------------------------

@Composable
private fun PermissionPrompt(blocked: Boolean, onGrant: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.Accent, modifier = Modifier.size(64.dp))
            Spacer(Modifier.height(18.dp))
            Text("Your gallery, reimagined", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text(if (blocked) "To show your photos, allow Photos and videos for Lumora in Settings. They never leave this phone."
                else "Allow photo access so Lumora can show your photos. They never leave this phone.", color = LumoraColors.TextSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(22.dp))
            Button(onClick = onGrant, modifier = Modifier.heightIn(min = 48.dp)) { Text(if (blocked) "Open settings" else "Allow photo access") }
        }
    }
}

@Composable
private fun EmptyState(loading: Boolean, text: String, modifier: Modifier = Modifier.fillMaxSize(),
                       actionLabel: String? = null, onAction: () -> Unit = {}) {
    if (loading) { SkeletonGrid(modifier.fillMaxWidth()); return }
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(text, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            if (actionLabel != null) {
                Spacer(Modifier.height(16.dp))
                FilledTonalButton(onClick = onAction) { Text(actionLabel) }
            }
        }
    }
}
