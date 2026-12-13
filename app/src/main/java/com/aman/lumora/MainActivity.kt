package com.aman.lumora

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs

private data class PendingEncryptedMove(
    val album: AlbumSummary,
    val requestedUris: List<Uri>,
    val allMediaStoreUris: List<Uri>,
    val totalSourceCount: Int,
    val directDeleted: Int,
    val directKept: Int
)

private data class PendingSharedAlbumPublish(
    val album: AlbumSummary,
    val originalUris: List<Uri>,
    val originalCount: Int
)

private data class PendingHiddenMove(
    val album: AlbumSummary,
    val requestedUris: List<Uri>,
    val allMediaStoreUris: List<Uri>,
    val totalSourceCount: Int
)

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(15, 17, 24)
        window.navigationBarColor = android.graphics.Color.rgb(15, 17, 24)
        val secureScreenshots = getSharedPreferences("lumora_settings", MODE_PRIVATE)
            .getBoolean("secure_screenshots", true)
        if (secureScreenshots) window.addFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        else window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_SECURE)
        PrivateSpaceStore.wipeLegacyPreviews(this)
        PrivateSpaceLock.forgetLegacyPin(this)
        setContent { LumoraTheme { LumoraApp() } }
    }
}

private enum class Tab { Photos, Albums, Settings }

/** What the selection bar acts on: the Photos tab, or one album's grid. */
private data class SelectionScope(val lumoraAlbumId: String? = null)

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun LumoraApp() {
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
    var hasAccess by remember { mutableStateOf(hasMediaAccess()) }
    var videoAccess by remember { mutableStateOf(hasVideoAccess()) }
    var photos by remember { mutableStateOf<List<GalleryPhoto>>(emptyList()) }
    var library by remember { mutableStateOf<Library?>(null) }
    var loading by remember { mutableStateOf(false) }
    var tab by remember { mutableStateOf(Tab.Photos) }
    var lastTab by remember { mutableStateOf(Tab.Photos) }
    var searchOpen by remember { mutableStateOf(false) }
    var search by remember { mutableStateOf("") }
    var mediaFilter by remember { mutableStateOf("Home") }
    var showAlbumVideos by remember { mutableStateOf(false) }
    var showAlbumAllPhotos by remember { mutableStateOf(false) }
    var openAlbumKey by remember { mutableStateOf<String?>(null) }
    var viewer by remember { mutableStateOf<Pair<List<GalleryPhoto>, String>?>(null) }
    var privateOpen by remember { mutableStateOf(false) }
    val selected = remember { mutableStateListOf<String>() }
    var showAddToAlbum by remember { mutableStateOf(false) }
    var newAlbumFromSelection by remember { mutableStateOf(false) }
    var createAlbum by remember { mutableStateOf(false) }
    var renameAlbum by remember { mutableStateOf<Library.LumoraAlbum?>(null) }
    var deleteAlbum by remember { mutableStateOf<Library.LumoraAlbum?>(null) }
    var lumoraOnlyCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var encryptAlbumCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var privateSpaceChoiceCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var visibilityAlbumCandidate by remember { mutableStateOf<AlbumSummary?>(null) }
    var pendingHiddenMove by remember { mutableStateOf<PendingHiddenMove?>(null) }
    var pendingSharedAlbumPublish by remember { mutableStateOf<PendingSharedAlbumPublish?>(null) }
    var sharedAlbumBusy by remember { mutableStateOf(false) }
    var pendingEncryptedMove by remember { mutableStateOf<PendingEncryptedMove?>(null) }
    var encryptProgress by remember { mutableStateOf<String?>(null) }
    var encryptProgressFraction by remember { mutableFloatStateOf(0f) }
    var snackbar by remember { mutableStateOf<String?>(null) }
    val snackbarHost = remember { SnackbarHostState() }

    val settings = remember { context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE) }
    var homeAlbumMode by remember { mutableStateOf(settings.getString("home_album_mode", "all") ?: "all") }
    var homeAlbumId by remember { mutableStateOf(settings.getString("home_album_id", "") ?: "") }
    var photoDismissDirection by remember { mutableStateOf(settings.getString("photo_dismiss_direction", "down") ?: "down") }
    var secureScreenshots by remember { mutableStateOf(settings.getBoolean("secure_screenshots", true)) }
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

    val permissions = remember {
        when {
            Build.VERSION.SDK_INT >= 34 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
            Build.VERSION.SDK_INT >= 33 -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO)
            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        hasAccess = hasMediaAccess()
        videoAccess = hasVideoAccess()
    }
    val videoPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        hasAccess = hasMediaAccess()
        videoAccess = hasVideoAccess()
    }

    suspend fun refresh() {
        loading = true
        val loaded = library ?: withContext(Dispatchers.IO) { libraryStore.load() }.also { library = it }
        photos = withContext(Dispatchers.IO) { loadPhotos(context, loaded.lumoraOnly, loaded.pickedMedia) }
        loading = false
    }
    LaunchedEffect(hasAccess, videoAccess) { if (hasAccess) refresh() }

    fun updateLibrary(change: (Library) -> Library) {
        val next = change(library ?: Library())
        library = next
        scope.launch(Dispatchers.IO) { libraryStore.save(next) }
    }
    fun toast(message: String) { snackbar = message }
    val sharedAlbumDeleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = pendingSharedAlbumPublish
        pendingSharedAlbumPublish = null
        if (pending == null) return@rememberLauncherForActivityResult
        scope.launch {
            val deleted = if (result.resultCode == Activity.RESULT_OK) withContext(Dispatchers.IO) {
                pending.originalUris.count { uri ->
                    runCatching {
                        context.contentResolver.query(uri, arrayOf("_id"), null, null, null)?.use { it.moveToFirst() } ?: true
                    }.getOrDefault(true).not()
                }
            } else 0
            val remaining = pending.originalCount - deleted
            toast(if (remaining == 0 && deleted > 0) {
                "${pending.album.name} is now a shared folder. Originals moved successfully."
            } else {
                "${pending.album.name} is available in other apps. $remaining original ${if (remaining == 1) "file was" else "files were"} kept."
            })
            refresh()
        }
    }

    val hiddenDeleteLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        val pending = pendingHiddenMove
        pendingHiddenMove = null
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
                pending.allMediaStoreUris.size == pending.totalSourceCount
            if (complete && pending.album.kind == AlbumSummary.Kind.Lumora) {
                val sourceId = pending.album.key.removePrefix("lumora:")
                updateLibrary { it.deleteAlbum(sourceId) }
                pinned.remove(pending.album.key)
                preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
            }
            when {
                complete -> toast("${pending.album.name} moved to Hidden Space. All originals were removed.")
                approved && deleted > 0 -> toast("${pending.album.name} is in Hidden Space. $deleted originals were removed; the rest were kept.")
                approved -> toast("A verified copy is in Hidden Space, but the originals were kept because they could not all be verified or deleted.")
                else -> toast("A verified copy is in Hidden Space, but the originals were kept because deletion wasn't approved.")
            }
            refresh()
        }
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
            if (complete && pending.album.kind == AlbumSummary.Kind.Lumora) {
                val sourceId = pending.album.key.removePrefix("lumora:")
                updateLibrary { it.deleteAlbum(sourceId) }
                pinned.remove(pending.album.key)
                preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
            }
            when {
                complete -> toast("${pending.album.name} encrypted and moved. All originals were removed.")
                approved -> toast("${pending.album.name} is encrypted. ${pending.directDeleted + deleted} originals were removed; ${pending.totalSourceCount - pending.directDeleted - deleted} were kept.")
                else -> toast("${pending.album.name} is encrypted, but Android deletion wasn't approved. The originals remain.")
            }
            refresh()
        }
    }
    LaunchedEffect(snackbar) { snackbar?.let { snackbarHost.showSnackbar(it); snackbar = null } }

    // Private Space locks and closes whenever Lumora leaves the screen, except while it is showing
    // its own system screen (unlock prompt, folder picker) or finishing an import.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && !PrivateSpaceGuard.systemScreenOpen && !PrivateSpaceGuard.busy) privateOpen = false
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }

    // ---- Derived album data -------------------------------------------------------------------
    val lib = library ?: Library()
    val photoByKey = remember(photos) { photos.associateBy { it.key } }
    val deviceAlbums = remember(photos, lib.lumoraOnly, lib.albums) {
        val lumoraOnlyKeys = lib.lumoraOnly.map { it.key }.toSet()
        val managedSharedPaths = lib.albums.mapNotNull { it.sharedFolderPath?.trim('/')?.lowercase() }.toSet()
        photos.filterNot { it.folderPath.trim('/').lowercase() in managedSharedPaths }
            .groupBy { it.albumKey }.map { (key, items) ->
                AlbumSummary(key, items.first().albumName, items,
                    if (key in lumoraOnlyKeys) AlbumSummary.Kind.LumoraOnly else AlbumSummary.Kind.Device, items.first().folderPath)
            }
    }
    val lumoraAlbums = remember(photoByKey, lib.albums) {
        lib.albums.map { album -> AlbumSummary(album.key, album.name, album.items.mapNotNull { photoByKey[it] },
            AlbumSummary.Kind.Lumora, album.sharedFolderPath.orEmpty()) }
    }
    val allAlbums = deviceAlbums + lumoraAlbums
    val hiddenKeys = lib.hidden
    val hiddenPhotoKeys = remember(allAlbums, hiddenKeys) {
        allAlbums.filter { it.key in hiddenKeys }.flatMap { album -> album.photos.map { it.key } }.toSet()
    }
    val hiddenAlbums = allAlbums.filter { it.key in hiddenKeys }
    val visibleDeviceAlbums = deviceAlbums.filter { it.key !in hiddenKeys }.sortedWith(
        compareByDescending<AlbumSummary> { it.key in pinned }.then(
            when (albumSort) {
                "Most photos" -> compareByDescending { it.photos.size }
                "Recently updated" -> compareByDescending { it.lastUpdated }
                else -> compareBy { it.name.lowercase() }
            }
        )
    )
    val visibleLumoraAlbums = lumoraAlbums.filter { it.key !in hiddenKeys }
        .sortedWith(compareByDescending<AlbumSummary> { it.key in pinned }.thenBy { it.name.lowercase() })
    val timeline = photos.filter { it.key !in hiddenPhotoKeys }
    val homePhotos = when (homeAlbumMode) {
        "camera" -> timeline.filter { it.albumName.equals("Camera", ignoreCase = true) }
        "album" -> timeline.filter { it.albumKey == "device:$homeAlbumId" || it.albumKey == homeAlbumId }
        else -> timeline
    }.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    // Photos tab follows the user's Settings source (All photos, Camera, or one album).
    // Video browsing is intentionally available only from the Albums tab.
    val filteredHomePhotos = homePhotos
    val albumPhotos = timeline.filterNot { it.isVideo }
    val albumVideos = timeline.filter { it.isVideo }
    val videoCount = homePhotos.count { it.isVideo }
    val imageCount = homePhotos.size - videoCount
    val openAlbum = allAlbums.firstOrNull { it.key == openAlbumKey && it.key !in hiddenKeys }
    val openAlbumPhotos = openAlbum?.photos.orEmpty().filter { search.isBlank() || it.name.contains(search, ignoreCase = true) }
    val selecting = selected.isNotEmpty()
    val selectionScope = SelectionScope(lumoraAlbumId = openAlbum?.takeIf { it.kind == AlbumSummary.Kind.Lumora }?.key?.removePrefix("lumora:"))

    fun toggle(photo: GalleryPhoto) { if (photo.key in selected) selected.remove(photo.key) else selected.add(photo.key) }
    fun openPhoto(list: List<GalleryPhoto>, photo: GalleryPhoto) { if (selecting) toggle(photo) else viewer = list to photo.key }
    fun goTo(next: Tab) { selected.clear(); openAlbumKey = null; showAlbumVideos = false; showAlbumAllPhotos = false; search = ""; searchOpen = false; if (tab != Tab.Settings) lastTab = tab; tab = next; mediaFilter = "Home" }

    val lumoraOnlyPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        val album = lumoraOnlyCandidate ?: return@rememberLauncherForActivityResult
        lumoraOnlyCandidate = null
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            when (val outcome = withContext(Dispatchers.IO) { LumoraOnlyFolders.enable(context, uri, album) }) {
                is LumoraOnlyFolders.Outcome.Done -> {
                    updateLibrary { it.copy(lumoraOnly = it.lumoraOnly.filterNot { f -> f.treeUri == outcome.folder.treeUri } + outcome.folder) }
                    toast("${album.name} is now Lumora-only. Other gallery apps update when Android rescans it.")
                    refresh()
                }
                is LumoraOnlyFolders.Outcome.Failed -> toast(outcome.message)
            }
        }
    }

    BackHandler(enabled = !privateOpen && (selecting || openAlbumKey != null || showAlbumVideos || showAlbumAllPhotos || searchOpen || tab != Tab.Photos)) {
        when {
            selecting -> selected.clear()
            searchOpen -> { searchOpen = false; search = "" }
            openAlbumKey != null -> openAlbumKey = null
            showAlbumVideos -> showAlbumVideos = false
            showAlbumAllPhotos -> showAlbumAllPhotos = false
            tab == Tab.Settings -> tab = lastTab
            mediaFilter != "Home" -> mediaFilter = "Home"
            else -> goTo(Tab.Photos)
        }
    }

    if (privateOpen) {
        PrivateSpaceScreen(
            hiddenAlbums = hiddenAlbums,
            onUnhide = { key -> updateLibrary { it.unhide(key) } },
            onRestoreToLumora = { privateAlbum, restoredUris ->
                scope.launch {
                    refresh()
                    val restoredKeys = photos.filter { it.uri in restoredUris }.map { it.key }
                    if (restoredKeys.size == restoredUris.size) {
                        updateLibrary { current ->
                            val sourceId = privateAlbum.sourceLumoraAlbumId
                            val existing = current.albums.firstOrNull { it.id == sourceId || it.name.equals(privateAlbum.name, ignoreCase = true) }
                            if (existing != null) current.addTo(existing.id, restoredKeys)
                            else current.createAlbum(privateAlbum.name, restoredKeys).first
                        }
                        toast("${restoredKeys.size} items restored to Lumora in ${privateAlbum.name}.")
                    } else {
                        toast("Files were restored, but Lumora couldn't match every item. The files remain in Pictures/Lumora or Movies/Lumora.")
                    }
                }
            },
            onClose = { privateOpen = false }
        )
        return
    }

    Scaffold(
        containerColor = LumoraColors.Background,
        snackbarHost = { SnackbarHost(snackbarHost) },
        bottomBar = {
            if (tab != Tab.Settings && !selecting) {
                NavigationBar(containerColor = LumoraColors.NavBar) {
                    listOf(Tab.Photos to Icons.Rounded.GridView, Tab.Albums to Icons.Rounded.PhotoAlbum).forEach { (item, icon) ->
                        NavigationBarItem(
                            selected = tab == item, onClick = { goTo(item) },
                            icon = { Icon(icon, contentDescription = null) }, label = { Text(item.name) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = LumoraColors.OnAccent, selectedTextColor = LumoraColors.Accent,
                                indicatorColor = LumoraColors.Accent, unselectedIconColor = LumoraColors.TextMuted,
                                unselectedTextColor = LumoraColors.TextMuted)
                        )
                    }
                }
            } else if (selecting) {
                SelectionActions(
                    inLumoraAlbum = selectionScope.lumoraAlbumId != null,
                    onAddToAlbum = { showAddToAlbum = true },
                    onRemoveFromAlbum = {
                        val id = selectionScope.lumoraAlbumId ?: return@SelectionActions
                        val count = selected.size
                        updateLibrary { it.removeFrom(id, selected.toList()) }
                        selected.clear()
                        toast("Removed $count from album. The photos are still on your phone.")
                    }
                )
            }
        }
    ) { padding ->
        Column(Modifier.fillMaxSize().padding(padding)) {
            if (selecting) {
                SelectionBar(
                    count = selected.size,
                    onClear = { selected.clear() },
                    onSelectAll = {
                        val collection = when { openAlbum != null -> openAlbumPhotos; showAlbumVideos -> albumVideos; showAlbumAllPhotos -> albumPhotos; else -> filteredHomePhotos }
                        val all = collection.map { it.key }
                        selected.clear(); selected.addAll(all)
                    }
                )
            } else {
                Header(
                    tab = tab,
                    album = openAlbum,
                    photoCount = if (showAlbumAllPhotos) albumPhotos.size else timeline.size,
                    loading = loading,
                    photoFilter = when { showAlbumVideos -> "Videos"; showAlbumAllPhotos -> "All"; else -> "Home" },
                    videoCount = if (showAlbumVideos) albumVideos.size else videoCount,
                    searchOpen = searchOpen,
                    search = search,
                    canSearch = hasAccess && tab != Tab.Settings && (tab == Tab.Photos || openAlbum != null || showAlbumVideos || showAlbumAllPhotos),
                    onSearchToggle = { searchOpen = !searchOpen; if (!searchOpen) search = "" },
                    onSearchChange = { search = it },
                    onBack = { if (showAlbumVideos) showAlbumVideos = false else if (showAlbumAllPhotos) showAlbumAllPhotos = false else if (mediaFilter != "Home") mediaFilter = "Home" else openAlbumKey = null; search = ""; searchOpen = false },
                    onSettings = { goTo(Tab.Settings) },
                    onCloseSettings = { tab = lastTab }
                )
            }

            when {
                !hasAccess -> PermissionPrompt { permissionLauncher.launch(permissions) }
                tab == Tab.Settings -> SettingsScreen(
                    albums = visibleDeviceAlbums,
                    homeAlbumMode = homeAlbumMode,
                    homeAlbumId = homeAlbumId,
                    photoDismissDirection = photoDismissDirection,
                    onPhotoDismissDirectionChange = { photoDismissDirection = it; settings.edit().putString("photo_dismiss_direction", it).apply() },
                    secureScreenshots = secureScreenshots,
                    onSecureScreenshotsChange = {
                        secureScreenshots = it
                        settings.edit().putBoolean("secure_screenshots", it).apply()
                    },
                    lumoraOnly = lib.lumoraOnly,
                    onModeChange = { homeAlbumMode = it; settings.edit().putString("home_album_mode", it).apply() },
                    onAlbumChange = { homeAlbumId = it; settings.edit().putString("home_album_id", it).apply() },
                    onShowEverywhere = { folder ->
                        scope.launch {
                            val ok = withContext(Dispatchers.IO) { LumoraOnlyFolders.disable(context, folder) }
                            if (ok) {
                                updateLibrary { it.copy(lumoraOnly = it.lumoraOnly - folder) }
                                toast("${folder.name} shows in every gallery again.")
                                refresh()
                            } else toast("Lumora couldn't reach that folder. Check it still exists.")
                        }
                    }
                )
                tab == Tab.Photos -> {
                    PhotoGrid(filteredHomePhotos, selected, loading, grouped = search.isBlank(),
                        emptyText = if (search.isNotBlank()) "No media match \"$search\"" else "No media found",
                        onOpen = { openPhoto(filteredHomePhotos, it) }, onLongPress = ::toggle)
                }
                openAlbum != null -> PhotoGrid(openAlbumPhotos, selected, loading, grouped = false,
                    emptyText = if (openAlbum.kind == AlbumSummary.Kind.Lumora) "Select photos in Photos, then tap Add to album" else "This album is empty",
                    onOpen = { openPhoto(openAlbumPhotos, it) }, onLongPress = ::toggle)
                showAlbumAllPhotos -> PhotoGrid(albumPhotos.filter { search.isBlank() || it.name.contains(search, ignoreCase = true) },
                    selected, loading, grouped = search.isBlank(), emptyText = "No photos found on this device.",
                    onOpen = { openPhoto(albumPhotos, it) }, onLongPress = ::toggle)
                showAlbumVideos -> {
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
                        PhotoGrid(albumVideos, selected, loading, grouped = search.isBlank(),
                            emptyText = if (!videoAccess) "Allow video access to see your videos." else "No videos found on this device.",
                            onOpen = { openPhoto(albumVideos, it) }, onLongPress = ::toggle)
                    }
                }
                else -> AlbumsScreen(
                    photos = timeline,
                    videoAccess = videoAccess,
                    pinnedAlbums = (visibleLumoraAlbums + visibleDeviceAlbums).filter { it.key in pinned },
                    onOpenAll = { showAlbumAllPhotos = true; showAlbumVideos = false; selected.clear(); search = ""; searchOpen = false },
                    onOpenVideos = { showAlbumVideos = true; showAlbumAllPhotos = false; selected.clear(); search = ""; searchOpen = false },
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
                    onOpen = { openAlbumKey = it.key },
                    onCreate = { createAlbum = true },
                    onTogglePin = { album ->
                        if (album.key in pinned) pinned.remove(album.key) else pinned.add(album.key)
                        preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
                    },
                    onRename = { album -> renameAlbum = lib.albums.firstOrNull { it.key == album.key } },
                    onDelete = { album -> deleteAlbum = lib.albums.firstOrNull { it.key == album.key } },
                    onEncrypt = { album -> privateSpaceChoiceCandidate = album },
                    onVisibility = { album -> visibilityAlbumCandidate = album },
                    onLumoraOnly = { album ->
                        if (Build.VERSION.SDK_INT < 29 || album.folderPath.isBlank()) toast("This album's folder can't be made Lumora-only on this phone.")
                        else lumoraOnlyCandidate = album
                    },
                    onShowEverywhere = { album ->
                        val folder = lib.lumoraOnly.firstOrNull { it.key == album.key }
                        if (folder == null) toast("Lumora couldn't find that folder's setting.")
                        else scope.launch {
                            val ok = withContext(Dispatchers.IO) { LumoraOnlyFolders.disable(context, folder) }
                            if (ok) {
                                updateLibrary { it.copy(lumoraOnly = it.lumoraOnly - folder) }
                                toast("${folder.name} shows in every gallery again.")
                                refresh()
                            } else toast("Lumora couldn't reach that folder. Check it still exists.")
                        }
                    },
                    onSecretGesture = { privateOpen = true }
                )
            }
        }
    }

    viewer?.let { (list, key) -> PhotoViewer(list, key, dragToCloseDirection = photoDismissDirection, onClose = { viewer = null }) }

    privateSpaceChoiceCandidate?.let { album ->
        AlertDialog(
            onDismissRequest = { privateSpaceChoiceCandidate = null },
            icon = { Icon(Icons.Rounded.Lock, null, tint = LumoraColors.Accent) },
            title = { Text("How should Lumora protect this album?") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Column {
                        Text("Encrypted (recommended)", color = LumoraColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Encrypt every photo and video, verify the encrypted copies, then ask Android to delete the originals. The files are protected at rest.",
                            color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    }
                    Divider(color = LumoraColors.Outline)
                    Column {
                        Text("Hidden, not encrypted", color = LumoraColors.TextPrimary, fontWeight = FontWeight.SemiBold)
                        Text("Move verified copies into Lumora's app-private Hidden Space. The files are not encrypted. Android may ask permission to remove the originals.",
                            color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    }
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = {
                        privateSpaceChoiceCandidate = null
                        encryptAlbumCandidate = album
                    }) { Text("Encrypted") }
                    TextButton(onClick = {
                        privateSpaceChoiceCandidate = null
                        scope.launch {
                            var hiddenCopySaved = false
                            try {
                                toast("Copying and verifying unencrypted files…")
                                val hiddenStore = HiddenSpaceStore(context)
                                val imported = withContext(Dispatchers.IO) {
                                    hiddenStore.importGalleryAlbum(album.name, album.photos)
                                }
                                hiddenCopySaved = true
                                val allSources = album.photos.map { it.uri }.distinct()
                                val allMediaUris = allSources.filter { it.authority == "media" && it.scheme == "content" }
                                val safeMediaUris = withContext(Dispatchers.IO) {
                                    hiddenStore.verifiedMediaStoreSources(imported.id)
                                }
                                if (Build.VERSION.SDK_INT >= 30 && safeMediaUris.isNotEmpty()) {
                                    val request = withContext(Dispatchers.IO) {
                                        android.provider.MediaStore.createDeleteRequest(context.contentResolver, safeMediaUris)
                                    }
                                    pendingHiddenMove = PendingHiddenMove(album, safeMediaUris, allMediaUris, allSources.size)
                                    hiddenDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                } else {
                                    toast("Verified files are in Hidden Space, but originals were kept because Android couldn't safely approve deletion for these source files.")
                                }
                            } catch (error: Throwable) {
                                toast(if (hiddenCopySaved) "Verified files are in Hidden Space, but the originals were kept. ${error.message ?: "Android couldn't remove them."}"
                                    else error.message ?: "Moving to Hidden Space failed. Originals were not changed.")
                            }
                        }
                    }) { Text("Hidden, not encrypted") }
                }
            },
            dismissButton = { TextButton(onClick = { privateSpaceChoiceCandidate = null }) { Text("Cancel") } }
        )
    }

    visibilityAlbumCandidate?.let { album ->
        val showInLumora = album.key !in lib.hidden
        val canControlOtherGallery = album.kind != AlbumSummary.Kind.Lumora || album.folderPath.isNotBlank()
        val showInOtherGalleries = when (album.kind) {
            AlbumSummary.Kind.Device -> true
            AlbumSummary.Kind.LumoraOnly -> false
            AlbumSummary.Kind.Lumora -> album.folderPath.isNotBlank() && !SharedAlbumFolders.isHiddenFromOtherApps(context, album.folderPath)
        }
        AlertDialog(
            onDismissRequest = { visibilityAlbumCandidate = null },
            title = { Text("Visibility · ${album.name}") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Show in Lumora", color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
                            Text("Show this album in Lumora's normal Photos and Albums screens.", color = LumoraColors.TextSecondary, fontSize = 12.sp)
                        }
                        Switch(checked = showInLumora, onCheckedChange = { show ->
                            updateLibrary { if (show) it.unhide(album.key) else it.hide(album.key) }
                        })
                    }
                    Divider(color = LumoraColors.Outline)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Show in other gallery apps", color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium)
                            Text(
                                if (album.kind == AlbumSummary.Kind.Lumora && album.folderPath.isBlank())
                                    "Creates a shared Pictures/Lumora folder and moves verified media there so other apps and WhatsApp can pick it."
                                else "Controls whether this shared folder is visible to other gallery apps. Media stays in this folder.",
                                color = LumoraColors.TextSecondary, fontSize = 12.sp
                            )
                        }
                        Switch(
                            checked = showInOtherGalleries,
                            enabled = !sharedAlbumBusy,
                            onCheckedChange = { show ->
                                visibilityAlbumCandidate = null
                                when (album.kind) {
                                    AlbumSummary.Kind.Lumora -> {
                                        if (album.folderPath.isBlank() && show) {
                                            scope.launch {
                                                sharedAlbumBusy = true
                                                try {
                                                    toast("Creating shared folder and verifying media…")
                                                    val result = withContext(Dispatchers.IO) { SharedAlbumFolders.publish(context, album) }
                                                    updateLibrary { current ->
                                                        current.copy(albums = current.albums.map { item ->
                                                            if (item.id == album.key.removePrefix("lumora:"))
                                                                item.copy(items = result.photos.map { it.key }, sharedFolderPath = result.relativePath)
                                                            else item
                                                        })
                                                    }
                                                    refresh()
                                                    if (Build.VERSION.SDK_INT >= 30 && result.deletableSources.isNotEmpty()) {
                                                        val request = withContext(Dispatchers.IO) {
                                                            MediaStore.createDeleteRequest(context.contentResolver, result.deletableSources)
                                                        }
                                                        pendingSharedAlbumPublish = PendingSharedAlbumPublish(album, result.deletableSources, result.originalCount)
                                                        sharedAlbumDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                                    } else {
                                                        toast("${album.name} is now available to other apps. Originals were kept because Android doesn't support approved removal for these files on this version.")
                                                    }
                                                } catch (error: Throwable) {
                                                    toast(error.message ?: "Couldn't create the shared album folder. Original files were not changed.")
                                                } finally { sharedAlbumBusy = false }
                                            }
                                        } else if (album.folderPath.isNotBlank()) {
                                            scope.launch {
                                                sharedAlbumBusy = true
                                                val ok = withContext(Dispatchers.IO) {
                                                    SharedAlbumFolders.setVisibleToOtherApps(context, album.folderPath, show)
                                                }
                                                toast(if (ok) {
                                                    if (show) "Album is visible in other gallery apps." else "Album is hidden from other gallery apps."
                                                } else "Lumora couldn't update this folder's visibility.")
                                                sharedAlbumBusy = false
                                            }
                                        }
                                    }
                                    AlbumSummary.Kind.Device -> {
                                        if (!show) {
                                            if (Build.VERSION.SDK_INT < 29 || album.folderPath.isBlank()) toast("This folder can't be hidden on this Android version.")
                                            else lumoraOnlyCandidate = album
                                        }
                                    }
                                    AlbumSummary.Kind.LumoraOnly -> {
                                        if (show) {
                                            val folder = lib.lumoraOnly.firstOrNull { it.key == album.key }
                                            if (folder == null) toast("Lumora couldn't find that folder's visibility setting.")
                                            else scope.launch {
                                                val ok = withContext(Dispatchers.IO) { LumoraOnlyFolders.disable(context, folder) }
                                                if (ok) {
                                                    updateLibrary { it.copy(lumoraOnly = it.lumoraOnly - folder) }
                                                    toast("${folder.name} is visible in other gallery apps again.")
                                                    refresh()
                                                } else toast("Lumora couldn't reach that folder. Check it still exists.")
                                            }
                                        }
                                    }
                                }
                            }
                        )
                    }
                }
            },
            confirmButton = { TextButton(onClick = { visibilityAlbumCandidate = null }) { Text("Done") } }
        )
    }

    encryptAlbumCandidate?.let { album ->
        AlertDialog(
            onDismissRequest = { if (encryptProgress == null) encryptAlbumCandidate = null },
            icon = { Icon(Icons.Rounded.EnhancedEncryption, null, tint = LumoraColors.Teal) },
            title = { Text("Move ${album.name} to Private Space") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Lumora will encrypt and verify all ${album.photos.size} photos and videos before offering to remove any originals.")
                    if (encryptProgress != null) {
                        Text(encryptProgress!!, color = LumoraColors.TextSecondary, fontSize = 12.sp)
                        LinearProgressIndicator(progress = { encryptProgressFraction }, modifier = Modifier.fillMaxWidth())
                    } else {
                        Text("Lumora encrypts and verifies every item, then asks Android to remove the originals.", color = LumoraColors.TextSecondary)
                    }
                }
            },
            confirmButton = {
                Column(horizontalAlignment = Alignment.End) {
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
                                            album, safeMediaUris, allMediaUris, allSources.size, outcome.deleted, outcome.kept
                                        )
                                        encryptAlbumCandidate = null
                                        encryptedDeleteLauncher.launch(IntentSenderRequest.Builder(request.intentSender).build())
                                    } else {
                                        val complete = outcome.kept == 0 && outcome.deleted == allSources.size
                                        if (complete && album.kind == AlbumSummary.Kind.Lumora) {
                                            val sourceId = album.key.removePrefix("lumora:")
                                            updateLibrary { it.deleteAlbum(sourceId) }
                                            pinned.remove(album.key)
                                            preferences.edit().putStringSet("pinned_album_ids", pinned.toSet()).apply()
                                        }
                                        toast(if (complete) "${result.album.itemCount} items encrypted and originals removed."
                                            else "${result.album.itemCount} items encrypted. ${allSources.size - outcome.deleted} originals were kept because Android or the source provider blocked deletion.")
                                        encryptAlbumCandidate = null
                                        refresh()
                                    }
                                } catch (error: Throwable) {
                                    toast(error.message ?: "Encryption failed. Originals were not changed.")
                                    encryptAlbumCandidate = null
                                } finally { encryptProgress = null }
                            }
                        }, onError = { message -> if (message != null) toast(message) })
                    }) {
                        Icon(Icons.Rounded.DriveFileMove, null, tint = LumoraColors.Teal)
                        Spacer(Modifier.width(6.dp))
                        Text("Move as Encrypted")
                    }
                }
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
            title = { Text("Show ${album.name} only in Lumora?") },
            text = {
                Text("Other gallery apps will stop showing this album. Lumora keeps showing it, and nothing is moved or deleted. " +
                    "Next, Android asks you to allow the \"${album.folderPath.trim('/')}\" folder.")
            },
            confirmButton = {
                TextButton(onClick = { lumoraOnlyPicker.launch(LumoraOnlyFolders.initialUri(album.folderPath)) }) { Text("Continue") }
            },
            dismissButton = { TextButton(onClick = { lumoraOnlyCandidate = null }) { Text("Cancel") } }
        )
    }

    if (createAlbum || newAlbumFromSelection) {
        NameDialog("New album", "", "Create", onDismiss = { createAlbum = false; newAlbumFromSelection = false }) { name ->
            val items = if (newAlbumFromSelection) selected.toList() else emptyList()
            updateLibrary { it.createAlbum(name, items).first }
            if (newAlbumFromSelection) { toast("Added ${items.size} to $name"); selected.clear() }
            createAlbum = false; newAlbumFromSelection = false
        }
    }

    if (showAddToAlbum) {
        AddToAlbumDialog(
            albums = lib.albums,
            count = selected.size,
            onDismiss = { showAddToAlbum = false },
            onNew = { showAddToAlbum = false; newAlbumFromSelection = true },
            onPick = { album ->
                val count = selected.size
                updateLibrary { it.addTo(album.id, selected.toList()) }
                showAddToAlbum = false
                selected.clear()
                toast("Added $count to ${album.name}")
            }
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
            text = { Text("Only the album is removed. Its ${album.items.size} photos stay on your phone and in Photos.") },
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
    onCloseSettings: () -> Unit
) {
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if ((album != null && tab == Tab.Albums) || (tab == Tab.Photos && photoFilter != "Home") || (tab == Tab.Albums && photoFilter in listOf("Videos", "All"))) {
                IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "Back", tint = LumoraColors.TextPrimary) }
            } else Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f)) {
                if (album == null) Text("LUMORA", color = LumoraColors.Accent, fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Text(
                    when {
                        tab == Tab.Settings -> "Settings"
                        album != null -> album.name
                        tab == Tab.Albums && photoFilter == "Videos" -> "Videos"
                        tab == Tab.Albums && photoFilter == "All" -> "All photos"
                        tab == Tab.Albums -> "Albums"
                        tab == Tab.Photos && photoFilter == "All" -> "All photos"
                        tab == Tab.Photos && photoFilter == "Videos" -> "Videos"
                        else -> "Your moments"
                    },
                    color = LumoraColors.TextPrimary, fontSize = if (album != null) 22.sp else 26.sp,
                    fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis
                )
                Text(
                    when {
                        tab == Tab.Settings -> "Make Lumora yours"
                        album != null -> album.photos.size.let { "$it item${if (it == 1) "" else "s"}" } +
                            if (album.kind == AlbumSummary.Kind.LumoraOnly) " · Lumora-only" else ""
                        (tab == Tab.Photos || tab == Tab.Albums) && photoFilter == "Videos" -> "$videoCount videos"
                        tab == Tab.Albums && photoFilter == "All" -> "$photoCount photos"
                        tab == Tab.Photos && photoFilter == "All" -> "$photoCount items"
                        loading && photoCount == 0 -> "Finding your photos…"
                        else -> "$photoCount items"
                    },
                    color = LumoraColors.TextSecondary, fontSize = 13.sp
                )
            }
            if (canSearch) {
                IconButton(onClick = onSearchToggle) {
                    Icon(if (searchOpen) Icons.Rounded.SearchOff else Icons.Rounded.Search,
                        if (searchOpen) "Close search" else "Search photos", tint = LumoraColors.TextPrimary)
                }
            }
            if (tab == Tab.Settings) {
                IconButton(onClick = onCloseSettings) { Icon(Icons.Rounded.Close, "Close settings", tint = LumoraColors.TextPrimary) }
            } else if (album == null) {
                IconButton(onClick = onSettings) { Icon(Icons.Rounded.Settings, "Settings", tint = LumoraColors.TextPrimary) }
            }
        }
        if (searchOpen && canSearch) {
            OutlinedTextField(
                value = search, onValueChange = onSearchChange,
                modifier = Modifier.fillMaxWidth().padding(start = 6.dp, end = 6.dp, top = 8.dp),
                placeholder = { Text("Search by file name", color = LumoraColors.TextMuted) },
                leadingIcon = { Icon(Icons.Rounded.Search, null, tint = LumoraColors.TextSecondary) },
                trailingIcon = { if (search.isNotEmpty()) IconButton(onClick = { onSearchChange("") }) { Icon(Icons.Rounded.Close, "Clear search") } },
                singleLine = true, shape = RoundedCornerShape(16.dp),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = LumoraColors.Accent, unfocusedBorderColor = LumoraColors.Outline,
                    focusedContainerColor = LumoraColors.Surface, unfocusedContainerColor = LumoraColors.Surface)
            )
        }
    }
}

@Composable
private fun SelectionBar(count: Int, onClear: () -> Unit, onSelectAll: () -> Unit) {
    Row(Modifier.fillMaxWidth().background(LumoraColors.Surface).padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconButton(onClick = onClear) { Icon(Icons.Rounded.Close, "Cancel selection", tint = LumoraColors.TextPrimary) }
        Text("$count selected", color = LumoraColors.TextPrimary, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
        TextButton(onClick = onSelectAll) { Text("Select all") }
    }
}

@Composable
private fun SelectionActions(inLumoraAlbum: Boolean, onAddToAlbum: () -> Unit, onRemoveFromAlbum: () -> Unit) {
    Surface(color = LumoraColors.NavBar) {
        Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (inLumoraAlbum) {
                OutlinedButton(onClick = onRemoveFromAlbum, modifier = Modifier.weight(1f).height(48.dp)) {
                    Icon(Icons.Rounded.RemoveCircleOutline, null); Spacer(Modifier.width(8.dp)); Text("Remove")
                }
            }
            Button(onClick = onAddToAlbum, modifier = Modifier.weight(1f).height(48.dp)) {
                Icon(Icons.Rounded.LibraryAdd, null); Spacer(Modifier.width(8.dp)); Text("Add to album")
            }
        }
    }
}

@Composable
private fun AddToAlbumDialog(
    albums: List<Library.LumoraAlbum>,
    count: Int,
    onDismiss: () -> Unit,
    onNew: () -> Unit,
    onPick: (Library.LumoraAlbum) -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add $count to album") },
        text = {
            LazyColumn(Modifier.heightIn(max = 360.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                item {
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onNew).padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.Add, null, tint = LumoraColors.Accent)
                        Spacer(Modifier.width(12.dp))
                        Text("New album", color = LumoraColors.Accent, fontWeight = FontWeight.Medium)
                    }
                }
                items(albums.sortedBy { it.name.lowercase() }, key = { it.id }) { album ->
                    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onPick(album) }.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextSecondary)
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(album.name, color = LumoraColors.TextPrimary)
                            Text("${album.items.size} items", color = LumoraColors.TextMuted, fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        confirmButton = {},
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

// ---- Photos grid ----------------------------------------------------------------------------------

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun GalleryHomeScreen(
    photos: List<GalleryPhoto>,
    pinnedAlbums: List<AlbumSummary>,
    albums: List<AlbumSummary>,
    videoAccess: Boolean,
    onOpenAll: () -> Unit,
    onOpenVideos: () -> Unit,
    onOpenAlbum: (AlbumSummary) -> Unit,
    onTogglePin: (AlbumSummary) -> Unit,
    onRequestVideoAccess: () -> Unit
) {
    val videos = remember(photos) { photos.filter { it.isVideo } }
    val today = remember { SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date()) }
    val memories = remember(photos, today) {
        photos.filter { photo ->
            val date = Date(photo.dateSeconds * 1000)
            SimpleDateFormat("MM-dd", Locale.getDefault()).format(date) == today &&
                SimpleDateFormat("yyyy", Locale.getDefault()).format(date) != SimpleDateFormat("yyyy", Locale.getDefault()).format(Date())
        }
    }
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item(span = { GridItemSpan(maxLineSpan) }) {
            Surface(color = LumoraColors.Surface, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                Row(Modifier.height(124.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                        Text("On this day", color = LumoraColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(8.dp))
                        Text(if (memories.isEmpty()) "No memories on this day. Check out other moments."
                            else "${memories.size} memories from previous years",
                            color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    }
                    val memoryCover = memories.firstOrNull() ?: photos.firstOrNull()
                    if (memoryCover != null) AsyncImage(memoryCover.uri, null,
                        Modifier.size(width = 112.dp, height = 88.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Crop)
                }
            }
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Pinned", color = LumoraColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text("${pinnedAlbums.size + 2}", color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
        }
        item { HomeShortcutCard("All photos", photos.size, Icons.Rounded.PhotoLibrary, photos.firstOrNull()?.uri, null, onOpenAll) }
        item {
            HomeShortcutCard("Videos", videos.size, Icons.Rounded.Videocam, videos.firstOrNull()?.uri,
                if (videoAccess) null else "Allow access", if (videoAccess) onOpenVideos else onRequestVideoAccess)
        }
        items(pinnedAlbums, key = { "pinned:${it.key}" }) { album ->
            HomeAlbumCard(album, onOpen = { onOpenAlbum(album) }, onTogglePin = { onTogglePin(album) })
        }
        item(span = { GridItemSpan(maxLineSpan) }) {
            Row(Modifier.fillMaxWidth().padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Albums", color = LumoraColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.weight(1f))
                Text("${albums.size}", color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
        }
        if (albums.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
            Text("Pin an album to keep it in quick access.", color = LumoraColors.TextSecondary,
                fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp))
        }
        items(albums, key = { "album:${it.key}" }) { album ->
            HomeAlbumCard(album, onOpen = { onOpenAlbum(album) }, onTogglePin = { onTogglePin(album) })
        }
    }
}

@Composable
private fun HomeShortcutCard(
    title: String, count: Int, icon: androidx.compose.ui.graphics.vector.ImageVector,
    cover: Uri?, actionLabel: String?, onClick: () -> Unit
) {
    Surface(color = LumoraColors.Surface, shape = RoundedCornerShape(18.dp),
        modifier = Modifier.fillMaxWidth().height(104.dp).clickable(onClick = onClick)) {
        Row(Modifier.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(76.dp).clip(RoundedCornerShape(14.dp)).background(LumoraColors.SurfaceHigh),
                contentAlignment = Alignment.Center) {
                if (cover != null) AsyncImage(cover, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                else Icon(icon, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(30.dp))
            }
            Spacer(Modifier.width(10.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Text(title, color = LumoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                Text(actionLabel ?: count.toString(), color = LumoraColors.TextSecondary, fontSize = 12.sp)
            }
        }
    }
}

@Composable
private fun HomeAlbumCard(album: AlbumSummary, onOpen: () -> Unit, onTogglePin: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(LumoraColors.Surface).clickable(onClick = onOpen)) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.08f).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            val cover = album.photos.firstOrNull()
            if (cover != null) AsyncImage(cover.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(36.dp))
            IconButton(onClick = onTogglePin, modifier = Modifier.align(Alignment.TopEnd)) {
                Icon(Icons.Rounded.PushPin, "Pin or unpin ${album.name}", tint = LumoraColors.TextPrimary, modifier = Modifier.size(18.dp))
            }
        }
        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
            Text(album.name, color = LumoraColors.TextPrimary, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${album.photos.size} items", color = LumoraColors.TextSecondary, fontSize = 11.sp)
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun PhotoGrid(
    photos: List<GalleryPhoto>,
    selected: List<String>,
    loading: Boolean,
    grouped: Boolean,
    emptyText: String,
    onOpen: (GalleryPhoto) -> Unit,
    onLongPress: (GalleryPhoto) -> Unit
) {
    if (photos.isEmpty()) { EmptyState(loading, emptyText); return }
    val monthFormat = remember { SimpleDateFormat("MMMM yyyy", Locale.getDefault()) }
    val sections = remember(photos, grouped) {
        if (!grouped) listOf("" to photos)
        else photos.groupBy { monthFormat.format(Date(it.dateSeconds * 1000)) }.toList()
    }
    LazyVerticalGrid(GridCells.Adaptive(112.dp), modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 16.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
        sections.forEach { (title, items) ->
            if (title.isNotEmpty()) {
                item(span = { GridItemSpan(maxLineSpan) }, key = "month:$title") {
                    Text(title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(start = 14.dp, top = 16.dp, bottom = 8.dp))
                }
            }
            items(items, key = { it.key }) { photo ->
                val isSelected = photo.key in selected
                Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(6.dp))
                    .combinedClickable(onClick = { onOpen(photo) }, onLongClick = { onLongPress(photo) }, role = Role.Image)
                    .semantics { contentDescription = photo.name; this.selected = isSelected }) {
                    AsyncImage(photo.uri, null, Modifier.fillMaxSize().padding(if (isSelected) 8.dp else 0.dp)
                        .clip(RoundedCornerShape(if (isSelected) 10.dp else 6.dp)), contentScale = ContentScale.Crop)
                    if (photo.isVideo) {
                        Box(Modifier.align(Alignment.BottomEnd).padding(6.dp).size(25.dp).clip(CircleShape)
                            .background(Color.Black.copy(alpha = 0.62f)), contentAlignment = Alignment.Center) {
                            Icon(Icons.Rounded.PlayArrow, "Video", tint = Color.White, modifier = Modifier.size(17.dp))
                        }
                    }
                    if (selected.isNotEmpty()) {
                        Box(Modifier.align(Alignment.TopStart).padding(6.dp).size(22.dp).clip(CircleShape)
                            .background(if (isSelected) LumoraColors.Accent else Color.Black.copy(alpha = 0.35f))
                            .border(2.dp, Color.White, CircleShape), contentAlignment = Alignment.Center) {
                            if (isSelected) Icon(Icons.Rounded.Check, null, tint = LumoraColors.OnAccent, modifier = Modifier.size(15.dp))
                        }
                    }
                }
            }
        }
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
    onRequestVideoAccess: () -> Unit,
    lumoraAlbums: List<AlbumSummary>,
    deviceAlbums: List<AlbumSummary>,
    pinned: List<String>,
    albumSort: String,
    loading: Boolean,
    onSort: (String) -> Unit,
    onOpen: (AlbumSummary) -> Unit,
    onCreate: () -> Unit,
    onTogglePin: (AlbumSummary) -> Unit,
    onRename: (AlbumSummary) -> Unit,
    onDelete: (AlbumSummary) -> Unit,
    onEncrypt: (AlbumSummary) -> Unit,
    onVisibility: (AlbumSummary) -> Unit,
    onLumoraOnly: (AlbumSummary) -> Unit,
    onShowEverywhere: (AlbumSummary) -> Unit,
    onSecretGesture: () -> Unit
) {
    val listState = rememberLazyGridState()
    var pull by remember { mutableFloatStateOf(0f) }
    Box(Modifier.fillMaxSize().secretPullGesture(listState, onProgress = { pull = it }, onTrigger = onSecretGesture)) {
        LazyVerticalGrid(columns = GridCells.Fixed(2), modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(start = 14.dp, end = 14.dp, bottom = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item(span = { GridItemSpan(maxLineSpan) }) {
                val today = remember { SimpleDateFormat("MM-dd", Locale.getDefault()).format(Date()) }
                val memories = remember(photos, today) {
                    photos.filter { photo ->
                        val date = Date(photo.dateSeconds * 1000)
                        SimpleDateFormat("MM-dd", Locale.getDefault()).format(date) == today &&
                            SimpleDateFormat("yyyy", Locale.getDefault()).format(date) != SimpleDateFormat("yyyy", Locale.getDefault()).format(Date())
                    }
                }
                Surface(color = LumoraColors.Surface, shape = RoundedCornerShape(20.dp), modifier = Modifier.fillMaxWidth()) {
                    Row(Modifier.height(124.dp).padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                            Text("On this day", color = LumoraColors.TextPrimary, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text(if (memories.isEmpty()) "No memories on this day. Check out other moments."
                                else "${memories.size} memories from previous years",
                                color = LumoraColors.TextSecondary, fontSize = 13.sp)
                        }
                        val cover = memories.firstOrNull() ?: photos.firstOrNull()
                        if (cover != null) AsyncImage(cover.uri, null,
                            Modifier.size(width = 112.dp, height = 88.dp).clip(RoundedCornerShape(14.dp)), contentScale = ContentScale.Crop)
                    }
                }
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text("Pinned", color = LumoraColors.TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.weight(1f))
                    Text("${pinnedAlbums.size + 2}", color = LumoraColors.TextSecondary, fontSize = 12.sp)
                }
            }
            item { HomeShortcutCard("All photos", photos.size, Icons.Rounded.PhotoLibrary, photos.firstOrNull()?.uri, null, onOpenAll) }
            item {
                val videos = remember(photos) { photos.filter { it.isVideo } }
                HomeShortcutCard("Videos", videos.size, Icons.Rounded.Videocam, videos.firstOrNull()?.uri,
                    if (videoAccess) null else "Allow access", if (videoAccess) onOpenVideos else onRequestVideoAccess)
            }
            items(pinnedAlbums, key = { "album-shortcut:${it.key}" }) { album ->
                HomeAlbumCard(album, onOpen = { onOpen(album) }, onTogglePin = { onTogglePin(album) })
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
                AlbumRow(album, album.key in pinned, onOpen, onTogglePin, onRename, onDelete, onEncrypt, onVisibility, onLumoraOnly, onShowEverywhere)
            }
            item(span = { GridItemSpan(maxLineSpan) }) {
                SectionLabel("On this device", Modifier.padding(top = 8.dp)) { SortButton(albumSort, onSort) }
            }
            if (deviceAlbums.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                EmptyState(loading, "No albums found", Modifier.height(220.dp))
            }
            items(deviceAlbums, key = { it.key }) { album ->
                AlbumRow(album, album.key in pinned, onOpen, onTogglePin, onRename, onDelete, onEncrypt, onVisibility, onLumoraOnly, onShowEverywhere)
            }
        }
        if (pull > 0f) {
            Surface(Modifier.align(Alignment.TopCenter).padding(top = 8.dp), color = LumoraColors.SurfaceHigh, shape = RoundedCornerShape(24.dp)) {
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(progress = { pull.coerceAtMost(1f) }, modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Icon(Icons.Rounded.Lock, null, tint = if (pull >= 1f) LumoraColors.Accent else LumoraColors.TextMuted, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/**
 * The hidden way into Private Space. It only counts when the list is already at the very top,
 * the finger starts in the top band of the screen, and it travels a long way, mostly straight
 * down. An ordinary scroll can't meet those conditions, so it won't open by accident.
 */
private fun Modifier.secretPullGesture(listState: LazyGridState, onProgress: (Float) -> Unit, onTrigger: () -> Unit): Modifier =
    pointerInput(listState) {
        val startBand = 96.dp.toPx()
        val required = 260.dp.toPx()
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
            val atTop = listState.firstVisibleItemIndex == 0 && listState.firstVisibleItemScrollOffset == 0
            if (!atTop || down.position.y > startBand) return@awaitEachGesture
            var progress = 0f
            var straight = true
            while (true) {
                val event = awaitPointerEvent(PointerEventPass.Final)
                if (event.changes.size > 1) { straight = false }
                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                val dy = change.position.y - down.position.y
                val dx = abs(change.position.x - down.position.x)
                if (dy < -24.dp.toPx() || dx > maxOf(48.dp.toPx(), dy * 0.5f)) straight = false
                progress = if (straight) (dy / required).coerceAtLeast(0f) else 0f
                onProgress(progress)
                if (!change.pressed) break
            }
            onProgress(0f)
            if (straight && progress >= 1f) onTrigger()
        }
    }

@Composable
private fun SortButton(current: String, onSort: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Icon(Icons.Rounded.Sort, null, Modifier.size(17.dp)); Spacer(Modifier.width(5.dp)); Text(current, fontSize = 12.sp)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            listOf("Name A–Z", "Most photos", "Recently updated").forEach { option ->
                DropdownMenuItem(text = { Text(option) }, onClick = { onSort(option); open = false },
                    leadingIcon = { if (current == option) Icon(Icons.Rounded.Check, null) })
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AlbumRow(
    album: AlbumSummary,
    isPinned: Boolean,
    onOpen: (AlbumSummary) -> Unit,
    onTogglePin: (AlbumSummary) -> Unit,
    onRename: (AlbumSummary) -> Unit,
    onDelete: (AlbumSummary) -> Unit,
    onEncrypt: (AlbumSummary) -> Unit,
    onVisibility: (AlbumSummary) -> Unit,
    onLumoraOnly: (AlbumSummary) -> Unit,
    onShowEverywhere: (AlbumSummary) -> Unit
) {
    var menu by remember(album.key) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(LumoraColors.Surface)
        .combinedClickable(onClick = { onOpen(album) }, onLongClick = { menu = true })) {
        Box(Modifier.fillMaxWidth().aspectRatio(1.15f)
            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
            .background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
            val cover = album.photos.firstOrNull()
            if (cover != null) AsyncImage(cover.uri, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else Icon(Icons.Rounded.PhotoAlbum, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(42.dp))
            Box(Modifier.align(Alignment.TopEnd).padding(4.dp)) {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Rounded.MoreVert, "Options for ${album.name}", tint = Color.White)
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(if (isPinned) "Unpin album" else "Pin album") },
                        leadingIcon = { Icon(Icons.Rounded.PushPin, null, tint = LumoraColors.Accent) },
                        onClick = { menu = false; onTogglePin(album) })
                    DropdownMenuItem(text = { Text("Visibility") },
                        leadingIcon = { Icon(Icons.Rounded.Visibility, null, tint = LumoraColors.Accent) },
                        onClick = { menu = false; onVisibility(album) })
                    DropdownMenuItem(text = { Text("Move to Private Space", color = LumoraColors.Teal, fontWeight = FontWeight.SemiBold) },
                        leadingIcon = { Icon(Icons.Rounded.Lock, null, tint = LumoraColors.Teal) },
                        onClick = { menu = false; onEncrypt(album) })
                    if (album.kind == AlbumSummary.Kind.Lumora) {
                        DropdownMenuItem(text = { Text("Rename album") }, leadingIcon = { Icon(Icons.Rounded.Edit, null) },
                            onClick = { menu = false; onRename(album) })
                        DropdownMenuItem(text = { Text("Remove album", color = LumoraColors.Danger) },
                            leadingIcon = { Icon(Icons.Rounded.DeleteOutline, null, tint = LumoraColors.Danger) },
                            onClick = { menu = false; onDelete(album) })
                    }
                }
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
            val videos = album.photos.count { it.isVideo }
            val images = album.photos.size - videos
            Text(buildString {
                append(if (videos == 0) "$images photos" else if (images == 0) "$videos videos" else "$images photos · $videos videos")
                if (album.kind == AlbumSummary.Kind.LumoraOnly) append(" · hidden from other galleries")
            }, color = LumoraColors.TextSecondary, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
    lumoraOnly: List<Library.LumoraOnlyFolder>,
    onModeChange: (String) -> Unit,
    onAlbumChange: (String) -> Unit,
    onShowEverywhere: (Library.LumoraOnlyFolder) -> Unit
) {
    var showAlbumPicker by remember { mutableStateOf(false) }
    val selectedAlbum = albums.firstOrNull { it.key.removePrefix("device:") == homeAlbumId }
    LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item { SectionLabel("Photos tab shows") }
        item { SettingsChoice("All photos", "Every photo on this phone", homeAlbumMode == "all") { onModeChange("all") } }
        item { SettingsChoice("Camera only", "Photos from the Camera album", homeAlbumMode == "camera") { onModeChange("camera") } }
        item { SettingsChoice("One album", "Pick an album below", homeAlbumMode == "album") { onModeChange("album") } }
        if (homeAlbumMode == "album") {
            item {
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
                        .clickable { showAlbumPicker = !showAlbumPicker }
                        .padding(horizontal = 14.dp, vertical = 13.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(selectedAlbum?.name ?: "No album selected", color = LumoraColors.TextPrimary,
                            fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        Text(selectedAlbum?.let { "${it.photos.size} photos selected" } ?: "Choose the album shown in Photos",
                            color = LumoraColors.TextSecondary, fontSize = 12.sp)
                    }
                    Text(if (showAlbumPicker) "Hide" else "Change", color = LumoraColors.Accent,
                        fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.width(8.dp))
                    Icon(if (showAlbumPicker) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                        contentDescription = if (showAlbumPicker) "Hide albums" else "Show albums",
                        tint = LumoraColors.TextSecondary)
                }
            }
            if (showAlbumPicker) {
                items(albums.filter { it.kind == AlbumSummary.Kind.Device }, key = { it.key }) { album ->
                    val id = album.key.removePrefix("device:")
                    SettingsChoice(album.name, "${album.photos.size} photos", homeAlbumId == id, inset = true) {
                        onAlbumChange(id)
                        showAlbumPicker = false
                    }
                }
            }
        }
        item { SectionLabel("Photo viewer", Modifier.padding(top = 12.dp)) }
        item { SectionLabel("Swipe vertically to close", Modifier.padding(top = 2.dp)) }
        item { SettingsChoice("Swipe down", "Drag the photo downward to close", photoDismissDirection == "down") { onPhotoDismissDirectionChange("down") } }
        item { SettingsChoice("Swipe up", "Drag the photo upward to close", photoDismissDirection == "up") { onPhotoDismissDirectionChange("up") } }
        item { SettingsChoice("Swipe either way", "Drag up or down to close", photoDismissDirection == "both") { onPhotoDismissDirectionChange("both") } }
        item { SettingsChoice("Disabled", "Vertical dragging won't close the photo", photoDismissDirection == "off") { onPhotoDismissDirectionChange("off") } }
        item { SectionLabel("Privacy", Modifier.padding(top = 12.dp)) }
        item {
            Row(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
                    .clickable { onSecureScreenshotsChange(!secureScreenshots) }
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
                Switch(checked = secureScreenshots, onCheckedChange = onSecureScreenshotsChange)
            }
        }
        item { SectionLabel("Lumora-only folders", Modifier.padding(top = 12.dp)) }
        if (lumoraOnly.isEmpty()) {
            item {
                Text("Choose \"Show only in Lumora\" on an album to keep it out of other gallery apps. Nothing is moved.",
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
                TextButton(onClick = { onShowEverywhere(folder) }) { Text("Show everywhere") }
            }
        }
    }
}

@Composable
private fun SettingsChoice(title: String, subtitle: String, selected: Boolean, inset: Boolean = false, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(start = if (inset) 16.dp else 0.dp).clip(RoundedCornerShape(16.dp))
        .background(LumoraColors.Surface).clickable(role = Role.RadioButton, onClick = onClick)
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
private fun PermissionPrompt(onGrant: () -> Unit) {
    Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.Accent, modifier = Modifier.size(64.dp))
            Spacer(Modifier.height(18.dp))
            Text("Your gallery, reimagined", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(8.dp))
            Text("Allow photo access so Lumora can show your photos. They never leave this phone.", color = LumoraColors.TextSecondary,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            Spacer(Modifier.height(22.dp))
            Button(onClick = onGrant, modifier = Modifier.height(48.dp)) { Text("Allow photo access") }
        }
    }
}

@Composable
private fun EmptyState(loading: Boolean, text: String, modifier: Modifier = Modifier.fillMaxSize()) {
    Box(modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.padding(24.dp)) {
            if (loading) CircularProgressIndicator(Modifier.size(32.dp))
            else Icon(Icons.Rounded.PhotoLibrary, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(if (loading) "Finding your moments…" else text, color = LumoraColors.TextPrimary, fontWeight = FontWeight.Medium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
    }
}
