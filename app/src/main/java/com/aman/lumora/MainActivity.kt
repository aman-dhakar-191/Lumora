package com.aman.lumora

import android.Manifest
import android.content.ContentUris
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import androidx.fragment.app.FragmentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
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
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class GalleryPhoto(val id: Long, val uri: Uri, val name: String, val date: Long, val albumId: String, val albumName: String)

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.statusBarColor = android.graphics.Color.rgb(15, 17, 24)
        window.navigationBarColor = android.graphics.Color.rgb(15, 17, 24)
        window.decorView.systemUiVisibility = 0
        setContent { LumoraApp() }
    }
}

@OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun LumoraApp() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var photos by remember { mutableStateOf<List<GalleryPhoto>>(emptyList()) }
    var hasAccess by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(context,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED)
    }
    var selectedTab by remember { mutableStateOf("Photos") }
    var search by remember { mutableStateOf("") }
    var loading by remember { mutableStateOf(false) }
    var selectedPhoto by remember { mutableStateOf<GalleryPhoto?>(null) }
    var selectedAlbumId by remember { mutableStateOf<String?>(null) }
    val settings = remember { context.getSharedPreferences("lumora_settings", android.content.Context.MODE_PRIVATE) }
    var homeAlbumMode by remember { mutableStateOf(settings.getString("home_album_mode", "all") ?: "all") }
    var homeAlbumId by remember { mutableStateOf(settings.getString("home_album_id", "") ?: "") }
    val preferences = remember { context.getSharedPreferences("lumora_album_preferences", android.content.Context.MODE_PRIVATE) }
    val pinnedAlbumIds = remember {
        mutableStateListOf<String>().apply {
            addAll(preferences.getStringSet("pinned_album_ids", emptySet()).orEmpty())
        }
    }
    var albumSort by remember { mutableStateOf(preferences.getString("album_sort", "Name A–Z") ?: "Name A–Z") }
    var showSortMenu by remember { mutableStateOf(false) }
    var privateGestureArmed by remember { mutableStateOf(false) }

    val permissions = remember {
        if (Build.VERSION.SDK_INT >= 34) arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
        else if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
        else arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
    }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { grants ->
        hasAccess = grants.values.any { it } || ContextCompat.checkSelfPermission(context,
            if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED
    }

    suspend fun refreshPhotos() {
        if (!hasAccess) {
            permissionLauncher.launch(permissions)
            return
        }
        loading = true
        photos = withContext(Dispatchers.IO) { loadPhotos(context) }
        loading = false
    }
    LaunchedEffect(hasAccess) { if (hasAccess) refreshPhotos() }

    val homePhotos = when (homeAlbumMode) {
        "camera" -> photos.filter { it.albumName.equals("Camera", ignoreCase = true) }
        "album" -> photos.filter { it.albumId == homeAlbumId }
        else -> photos
    }
    val visiblePhotos = homePhotos.filter { it.name.contains(search, ignoreCase = true) }
    val albumEntries = photos.groupBy { it.albumId }.entries.sortedWith(
        compareByDescending<Map.Entry<String, List<GalleryPhoto>>> { it.key in pinnedAlbumIds }
            .thenBy {
                when (albumSort) {
                    "Most photos" -> ""
                    "Recently updated" -> ""
                    else -> it.value.firstOrNull()?.albumName?.lowercase().orEmpty()
                }
            }
            .thenByDescending { if (albumSort == "Most photos") it.value.size else 0 }
            .thenByDescending { if (albumSort == "Recently updated") it.value.maxOfOrNull { photo -> photo.date } ?: 0L else 0L }
    )
    val selectedAlbum = albumEntries.firstOrNull { it.key == selectedAlbumId }
    val albumPhotos = selectedAlbum?.value.orEmpty().filter { it.name.contains(search, ignoreCase = true) }

    MaterialTheme(colorScheme = darkColorScheme(
        background = Color(0xFF0F1118), surface = Color(0xFF191C26), primary = Color(0xFFC5A6FF),
        secondary = Color(0xFF9DD9CF), onBackground = Color(0xFFF4F1FA), onSurface = Color(0xFFF4F1FA)
    )) {
        Scaffold(
            containerColor = Color(0xFF0F1118),
            bottomBar = {
                NavigationBar(containerColor = Color(0xFF151821), contentColor = Color.White) {
                    listOf("Photos" to Icons.Rounded.GridView, "Albums" to Icons.Rounded.FolderOpen, "Private" to Icons.Rounded.Lock).forEach { (label, icon) ->
                        NavigationBarItem(
                            selected = selectedTab == label,
                            onClick = { selectedTab = label; selectedAlbumId = null; search = "" },
                            icon = { Icon(icon, contentDescription = label) }, label = { Text(label) },
                            colors = NavigationBarItemDefaults.colors(
                                selectedIconColor = Color(0xFF151821), selectedTextColor = Color(0xFFC5A6FF),
                                indicatorColor = Color(0xFFC5A6FF), unselectedIconColor = Color(0xFF8C91A2),
                                unselectedTextColor = Color(0xFF8C91A2)
                            )
                        )
                    }
                }
            }
        ) { padding ->
            Column(
                Modifier.fillMaxSize().padding(padding).pointerInput(selectedTab, selectedAlbumId) {
                    if (selectedTab == "Albums" && selectedAlbumId == null) {
                        val thresholdPx = 132.dp.toPx()
                        awaitEachGesture {
                            val down = awaitFirstDown(requireUnconsumed = false)
                            val startY = down.position.y
                            var maxPull = 0f
                            var released = false
                            do {
                                val event = awaitPointerEvent(PointerEventPass.Final)
                                val change = event.changes.firstOrNull { it.id == down.id } ?: break
                                maxPull = maxOf(maxPull, change.position.y - startY)
                                privateGestureArmed = maxPull >= thresholdPx
                                if (!change.pressed) { released = true; break }
                            } while (true)
                            if (released && maxPull >= thresholdPx) {
                                privateGestureArmed = false
                                selectedAlbumId = null
                                search = ""
                                selectedTab = "Private"
                            } else { privateGestureArmed = false }
                        }
                    }
                }
            ) {
                if (privateGestureArmed) {
                    Surface(Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp),
                        color = Color(0xFF242735), shape = RoundedCornerShape(24.dp)) {
                        Row(Modifier.padding(horizontal = 18.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color(0xFFC5A6FF))
                            Spacer(Modifier.width(10.dp))
                            Text("Release to open private folder", color = Color.White, fontSize = 13.sp)
                        }
                    }
                }
                Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 18.dp, top = 20.dp, bottom = 18.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("LUMORA", color = Color(0xFFC5A6FF), fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                        Text(when {
                            selectedTab == "Settings" -> "Settings."
                            selectedTab == "Albums" && selectedAlbum != null -> selectedAlbum.value.first().albumName
                            selectedTab == "Private" -> "Private Space."
                            selectedTab == "Albums" -> "Collections."
                            else -> "Your moments."
                        }, color = Color.White, fontSize = 29.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        Text(when {
                            selectedTab == "Settings" -> "Make Lumora yours"
                            selectedTab == "Albums" && selectedAlbum != null -> "${albumPhotos.size} photos"
                            else -> "${photos.size} memories and counting"
                        }, color = Color(0xFF9297A8), fontSize = 13.sp)
                    }
                    if (selectedTab != "Settings") {
                        Surface(shape = CircleShape, color = Color(0xFF242735), modifier = Modifier.size(46.dp)) {
                            IconButton(onClick = { selectedTab = "Settings"; selectedAlbumId = null; search = "" }) {
                                Icon(Icons.Rounded.Settings, contentDescription = "Settings", tint = Color(0xFFC5A6FF))
                            }
                        }
                    } else {
                        IconButton(onClick = { selectedTab = "Photos" }) {
                            Icon(Icons.Rounded.Close, contentDescription = "Close settings", tint = Color.White)
                        }
                    }
                }

                if (hasAccess) {
                    OutlinedTextField(
                        value = search, onValueChange = { search = it },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 4.dp),
                        placeholder = { Text("Search your photos", color = Color(0xFF777D90)) },
                        leadingIcon = { Icon(Icons.Rounded.Search, null, tint = Color(0xFF9A9FB0)) },
                        trailingIcon = { if (search.isNotEmpty()) IconButton(onClick = { search = "" }) { Icon(Icons.Rounded.Close, null) } },
                        singleLine = true, shape = RoundedCornerShape(18.dp),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = Color(0xFFC5A6FF), unfocusedBorderColor = Color(0xFF303443),
                            focusedContainerColor = Color(0xFF191C26), unfocusedContainerColor = Color(0xFF191C26)
                        )
                    )
                }

                if (!hasAccess) {
                    Box(Modifier.fillMaxSize().padding(28.dp), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(Icons.Rounded.PhotoLibrary, null, tint = Color(0xFFC5A6FF), modifier = Modifier.size(64.dp))
                            Spacer(Modifier.height(18.dp))
                            Text("Your gallery, reimagined", color = Color.White, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
                            Spacer(Modifier.height(8.dp))
                            Text("Allow photo access so Lumora can build your private, on-device gallery.", color = Color(0xFF9A9FB0))
                            Spacer(Modifier.height(22.dp))
                            Button(onClick = { permissionLauncher.launch(permissions) }) { Text("Grant access") }
                        }
                    }
                } else if (selectedTab == "Private") {
                    PrivateSpaceScreen()
                } else if (selectedTab == "Settings") {
                    SettingsScreen(
                        photos = photos,
                        homeAlbumMode = homeAlbumMode,
                        homeAlbumId = homeAlbumId,
                        onModeChange = { mode ->
                            homeAlbumMode = mode
                            settings.edit().putString("home_album_mode", mode).apply()
                        },
                        onAlbumChange = { albumId ->
                            homeAlbumId = albumId
                            settings.edit().putString("home_album_id", albumId).apply()
                        }
                    )
                } else if (selectedTab == "Photos") {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("All photos", color = Color.White, fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                        Spacer(Modifier.weight(1f))
                        Text(if (loading) "Loading…" else "Newest first", color = Color(0xFF8F95A7), fontSize = 12.sp)
                    }
                    if (visiblePhotos.isEmpty()) EmptyGallery(loading)
                    else LazyVerticalGrid(GridCells.Fixed(3), modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(visiblePhotos, key = { it.id }) { photo ->
                            AsyncImage(photo.uri, photo.name, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(5.dp))
                                .clickable { selectedPhoto = photo }, contentScale = ContentScale.Crop)
                        }
                    }
                } else if (selectedAlbum != null) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        IconButton(onClick = { selectedAlbumId = null; search = "" }) {
                            Icon(Icons.Rounded.ArrowBack, contentDescription = "Back to albums", tint = Color.White)
                        }
                        Text("Back to albums", color = Color(0xFF9A9FB0), fontSize = 14.sp)
                    }
                    if (albumPhotos.isEmpty()) EmptyGallery(loading)
                    else LazyVerticalGrid(GridCells.Fixed(3), modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 3.dp, end = 3.dp, bottom = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        items(albumPhotos, key = { it.id }) { photo ->
                            AsyncImage(photo.uri, photo.name, Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(5.dp))
                                .clickable { selectedPhoto = photo }, contentScale = ContentScale.Crop)
                        }
                    }
                } else {
                    Row(
                        Modifier.fillMaxWidth().padding(start = 20.dp, end = 18.dp, top = 14.dp, bottom = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Albums on this device", color = Color(0xFF9A9FB0), fontSize = 13.sp)
                        Spacer(Modifier.weight(1f))
                        Box {
                            TextButton(onClick = { showSortMenu = true }) {
                                Icon(Icons.Rounded.Sort, contentDescription = null, tint = Color(0xFFC5A6FF), modifier = Modifier.size(17.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(albumSort, color = Color(0xFFC5A6FF), fontSize = 12.sp)
                            }
                            DropdownMenu(expanded = showSortMenu, onDismissRequest = { showSortMenu = false }) {
                                listOf("Name A–Z", "Most photos", "Recently updated").forEach { option ->
                                    DropdownMenuItem(
                                        text = { Text(option) },
                                        onClick = {
                                            albumSort = option
                                            preferences.edit().putString("album_sort", option).apply()
                                            showSortMenu = false
                                        },
                                        leadingIcon = {
                                            if (albumSort == option) Icon(Icons.Rounded.Check, contentDescription = null)
                                        }
                                    )
                                }
                            }
                        }
                    }
                    if (albumEntries.isEmpty()) EmptyGallery(loading)
                    else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(start = 18.dp, end = 18.dp, bottom = 18.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        items(albumEntries, key = { it.key }) { entry ->
                            val albumItems = entry.value
                            val albumName = albumItems.firstOrNull()?.albumName?.ifBlank { "Other" } ?: "Other"
                            var showAlbumMenu by remember(entry.key) { mutableStateOf(false) }
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Color(0xFF191C26))
                                    .combinedClickable(
                                        onClick = { selectedAlbumId = entry.key; search = "" },
                                        onLongClick = { showAlbumMenu = true }
                                    ).padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                AsyncImage(albumItems.first().uri, "Preview of $albumName",
                                    Modifier.size(76.dp).clip(RoundedCornerShape(12.dp)), contentScale = ContentScale.Crop)
                                Column(Modifier.weight(1f).padding(start = 14.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(albumName, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 16.sp, maxLines = 1)
                                        if (entry.key in pinnedAlbumIds) {
                                            Spacer(Modifier.width(6.dp))
                                            Icon(Icons.Rounded.PushPin, contentDescription = "Pinned album",
                                                tint = Color(0xFFC5A6FF), modifier = Modifier.size(14.dp))
                                        }
                                    }
                                    Text("${albumItems.size} photos", color = Color(0xFF9297A8), fontSize = 12.sp)
                                }
                                Icon(Icons.Rounded.ChevronRight, null, tint = Color(0xFF858B9D))
                                DropdownMenu(expanded = showAlbumMenu, onDismissRequest = { showAlbumMenu = false }) {
                                    DropdownMenuItem(
                                        text = { Text(if (entry.key in pinnedAlbumIds) "Unpin album" else "Pin album") },
                                        leadingIcon = { Icon(Icons.Rounded.PushPin, contentDescription = null) },
                                        onClick = {
                                            if (entry.key in pinnedAlbumIds) pinnedAlbumIds.remove(entry.key)
                                            else pinnedAlbumIds.add(entry.key)
                                            preferences.edit().putStringSet("pinned_album_ids", pinnedAlbumIds.toSet()).apply()
                                            showAlbumMenu = false
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    selectedPhoto?.let { photo ->
        PhotoViewer(photos = if (selectedTab == "Albums" && selectedAlbum != null) albumPhotos else visiblePhotos,
            initialPhotoId = photo.id, onClose = { selectedPhoto = null })
    }
}

@Composable
private fun SettingsScreen(
    photos: List<GalleryPhoto>,
    homeAlbumMode: String,
    homeAlbumId: String,
    onModeChange: (String) -> Unit,
    onAlbumChange: (String) -> Unit
) {
    val albums = photos.groupBy { it.albumId }.entries
        .sortedBy { it.value.firstOrNull()?.albumName?.lowercase().orEmpty() }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 20.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Text("HOME SCREEN", color = Color(0xFFC5A6FF), fontSize = 11.sp, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
            Spacer(Modifier.height(6.dp))
            Text("Show photos from", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
            Text("Choose what appears in the Photos tab", color = Color(0xFF9297A8), fontSize = 13.sp)
        }
        item { SettingsChoice("All photos", "Show every photo on this device", homeAlbumMode == "all") { onModeChange("all") } }
        item { SettingsChoice("Camera only", "Show photos from the Camera album", homeAlbumMode == "camera") { onModeChange("camera") } }
        item { SettingsChoice("A specific album", "Choose one album to show on the Photos tab", homeAlbumMode == "album") { onModeChange("album") } }
        if (homeAlbumMode == "album") {
            if (albums.isEmpty()) {
                item { Text("No albums available yet", color = Color(0xFF9297A8), modifier = Modifier.padding(vertical = 12.dp)) }
            } else {
                items(albums, key = { it.key }) { entry ->
                    val albumName = entry.value.firstOrNull()?.albumName?.ifBlank { "Other" } ?: "Other"
                    Row(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
                            .background(Color(0xFF191C26)).clickable { onAlbumChange(entry.key) }
                            .padding(horizontal = 14.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(albumName, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                            Text("${entry.value.size} photos", color = Color(0xFF9297A8), fontSize = 12.sp)
                        }
                        RadioButton(selected = homeAlbumId == entry.key, onClick = { onAlbumChange(entry.key) },
                            colors = RadioButtonDefaults.colors(selectedColor = Color(0xFFC5A6FF)))
                    }
                }
            }
        }
    }
}

@Composable
private fun SettingsChoice(title: String, subtitle: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF191C26)).clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.Medium)
            Text(subtitle, color = Color(0xFF9297A8), fontSize = 12.sp)
        }
        RadioButton(selected = selected, onClick = onClick,
            colors = RadioButtonDefaults.colors(selectedColor = Color(0xFFC5A6FF)))
    }
}

@Composable
private fun EmptyGallery(loading: Boolean) {
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(Icons.Rounded.PhotoLibrary, null, tint = Color(0xFF777D90), modifier = Modifier.size(52.dp))
            Spacer(Modifier.height(12.dp))
            Text(if (loading) "Finding your moments…" else "No photos found", color = Color.White, fontWeight = FontWeight.Medium)
            Text("Your memories will appear here", color = Color(0xFF8F95A7), fontSize = 13.sp)
        }
    }
}

private fun loadPhotos(context: android.content.Context): List<GalleryPhoto> {
    val collection = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
    val projection = arrayOf(MediaStore.Images.Media._ID, MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.DATE_ADDED, MediaStore.Images.Media.BUCKET_ID, MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
    val result = mutableListOf<GalleryPhoto>()
    context.contentResolver.query(collection, projection, null, null, "${MediaStore.Images.Media.DATE_ADDED} DESC")?.use { cursor ->
        val idColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
        val nameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DISPLAY_NAME)
        val dateColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.DATE_ADDED)
        val bucketIdColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_ID)
        val bucketNameColumn = cursor.getColumnIndexOrThrow(MediaStore.Images.Media.BUCKET_DISPLAY_NAME)
        while (cursor.moveToNext()) {
            val id = cursor.getLong(idColumn)
            result += GalleryPhoto(id, ContentUris.withAppendedId(collection, id),
                cursor.getString(nameColumn) ?: "Photo", cursor.getLong(dateColumn),
                cursor.getString(bucketIdColumn) ?: "unknown", cursor.getString(bucketNameColumn) ?: "Other")
        }
    }
    return result
}
