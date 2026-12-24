package com.aman.lumora.memorybook

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aman.lumora.LibraryStore
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
import com.aman.lumora.NameDialog
import com.aman.lumora.PickerNewTile
import com.aman.lumora.PickerSectionHeader
import com.aman.lumora.PickerTopBar
import com.aman.lumora.TimelineScroller
import com.aman.lumora.pressShrink
import com.aman.lumora.rememberGridSource
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "MemoryBook album" in Android's share menu: pick an album and Lumora adds the shared photos as new pages.
 * Photos from Lumora's Private Space and hidden albums are left out.
 */
class MemoryBookShareActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val (uris, leftOut) = allowedUris(intent)
        setContent { LumoraTheme { Screen(uris, leftOut) } }
    }

    @Suppress("DEPRECATION")
    private fun allowedUris(intent: Intent): Pair<List<Uri>, Int> {
        val all: List<Uri> = when (intent.action) {
            Intent.ACTION_SEND -> listOfNotNull(
                if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri,
            )
            Intent.ACTION_SEND_MULTIPLE ->
                (if (Build.VERSION.SDK_INT >= 33) intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
                else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)).orEmpty()
            else -> emptyList()
        }
        val own = setOf("$packageName.files", "$packageName.documents")
        val hidden = runCatching { LibraryStore(this).load().lumoraOnly.map { it.treeUri } }.getOrDefault(emptyList())
        val ok = all.distinct().filter { u ->
            u.scheme == "content" && u.authority !in own && hidden.none { u.toString().startsWith(it) }
        }
        return ok.take(100) to (all.distinct().size - ok.take(100).size)
    }

    @Composable
    private fun Screen(uris: List<Uri>, leftOut: Int) {
        val scope = rememberCoroutineScope()
        var email by remember { mutableStateOf(MemoryBook.signedInEmail()) }
        var albums by remember { mutableStateOf<List<MemoryBook.Album>?>(null) }
        var loadTry by remember { mutableIntStateOf(0) }
        var busy by remember { mutableStateOf<String?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var naming by remember { mutableStateOf(false) }

        fun send(album: MemoryBook.Album) {
            busy = "Getting the photos ready for ${album.title}…"
            scope.launch {
                try {
                    val prepared = withContext(Dispatchers.IO) {
                        uris.mapNotNull { u -> runCatching { MemoryBook.prepare(this@MemoryBookShareActivity, u) }.getOrNull() }
                    }
                    if (prepared.isEmpty()) throw MemoryBook.Problem("None of these could be read as photos.")
                    MemoryBookUploads.start(this@MemoryBookShareActivity, album, prepared)
                    Toast.makeText(this@MemoryBookShareActivity, "Adding ${prepared.size} to ${album.title}", Toast.LENGTH_SHORT).show()
                    finish()
                } catch (e: Exception) {
                    error = e.message
                    busy = null
                }
            }
        }

        fun signIn() {
            error = null
            scope.launch {
                try { email = MemoryBook.signIn(this@MemoryBookShareActivity) } catch (e: Exception) { error = e.message }
            }
        }

        LaunchedEffect(email, loadTry) {
            if (email != null && albums == null) {
                try { albums = MemoryBook.albums() } catch (e: Exception) { error = e.message }
            }
        }

        val summary = when {
            uris.isEmpty() -> "Nothing to add"
            uris.size == 1 -> "1 photo, added as a new page"
            else -> "${uris.size} photos, added as new pages"
        }

        // Fills the screen behind the status and navigation bars; content keeps clear of them and of the keyboard.
        Column(Modifier.fillMaxSize().background(LumoraColors.Background).systemBarsPadding().imePadding()) {
            PickerTopBar("Add to MemoryBook", summary, Icons.Rounded.Close, "Close", onBack = { finish() })
            when {
                uris.isEmpty() -> StateMessage(Icons.Rounded.HideImage,
                    if (leftOut > 0) "Photos from Private Space and hidden albums can't be added to MemoryBook."
                    else "There are no photos here to add.", "Close") { finish() }
                busy != null -> StateMessage(Icons.Rounded.AutoStories, busy!!, null) {}
                email == null -> StateMessage(Icons.Rounded.AccountCircle,
                    error ?: "Sign in to MemoryBook with the Google account your albums are on.", "Sign in with Google") { signIn() }
                albums == null && error != null -> StateMessage(Icons.Rounded.CloudOff, error!!, "Try again") {
                    error = null; loadTry++
                }
                else -> Box(Modifier.fillMaxSize()) {
                    val albumGrid = rememberLazyGridState()
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 104.dp),
                        state = albumGrid,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item(key = "photos", span = { GridItemSpan(maxLineSpan) }) { PhotoStrip(uris, leftOut) }
                        item(key = "account", span = { GridItemSpan(maxLineSpan) }) { AccountRow(email.orEmpty()) }
                        error?.let { message ->
                            item(key = "error", span = { GridItemSpan(maxLineSpan) }) { ErrorRow(message) { error = null } }
                        }
                        item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                            Box(Modifier.padding(top = 12.dp)) {
                                PickerSectionHeader("Your albums", "Tap an album to add the photos to it.")
                            }
                        }
                        val loaded = albums
                        if (loaded == null) {
                            items(6) { SkeletonTile() }
                        } else {
                            item(key = "new") {
                                PickerNewTile("New album", "In MemoryBook", Icons.Rounded.Add) { naming = true }
                            }
                            items(loaded.size, key = { loaded[it].id }) { i -> AlbumTile(loaded[i]) { send(loaded[i]) } }
                        }
                    }
                    TimelineScroller(rememberGridSource(albumGrid))
                }
            }
        }

        if (naming) {
            NameDialog("New MemoryBook album", "", "Create and add", onDismiss = { naming = false }) { name ->
                naming = false
                error = null
                busy = "Making $name…"
                scope.launch {
                    try { send(MemoryBook.createAlbum(name)) } catch (e: Exception) { error = e.message; busy = null }
                }
            }
        }
    }

    /** The photos being added, so it's clear what goes in. */
    @Composable
    private fun PhotoStrip(uris: List<Uri>, leftOut: Int) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                items(uris.size) { i ->
                    AsyncImage(uris[i], null, Modifier.size(64.dp).clip(RoundedCornerShape(12.dp)).background(LumoraColors.SurfaceHigh),
                        contentScale = ContentScale.Crop)
                }
            }
            if (leftOut > 0) Text("$leftOut from Private Space or hidden albums are left out.",
                color = LumoraColors.TextSecondary, fontSize = 12.sp)
        }
    }

    @Composable
    private fun AccountRow(email: String) {
        Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
            .padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(36.dp).clip(CircleShape).background(LumoraColors.Accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Text(email.firstOrNull()?.uppercase() ?: "?", color = LumoraColors.Accent, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text("MemoryBook account", color = LumoraColors.TextSecondary, fontSize = 12.sp)
                Text(email, color = LumoraColors.TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    private fun ErrorRow(message: String, onDismiss: () -> Unit) {
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Danger.copy(alpha = 0.12f))
            .padding(start = 16.dp, top = 4.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.ErrorOutline, null, tint = LumoraColors.Danger, modifier = Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Text(message, color = LumoraColors.TextPrimary, fontSize = 14.sp, modifier = Modifier.weight(1f))
            IconButton(onClick = onDismiss) { Icon(Icons.Rounded.Close, "Dismiss", tint = LumoraColors.TextSecondary) }
        }
    }

    /** Empty, error and waiting states: an icon, one line and at most one button, as in the rest of Lumora. */
    @Composable
    private fun StateMessage(icon: ImageVector, text: String, action: String?, onAction: () -> Unit) {
        Column(Modifier.fillMaxSize().padding(horizontal = 32.dp), horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            Box(Modifier.size(72.dp).clip(CircleShape).background(LumoraColors.Accent.copy(alpha = 0.16f)), contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = LumoraColors.Accent, modifier = Modifier.size(32.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text(text, color = LumoraColors.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center)
            Spacer(Modifier.height(24.dp))
            if (action != null) Button(onClick = onAction, modifier = Modifier.heightIn(min = 48.dp)) { Text(action) }
            else CircularProgressIndicator(color = LumoraColors.Accent)
        }
    }

    /** Placeholder while albums load; nothing shows for the first 0.3 s so a quick load doesn't flicker. */
    @Composable
    private fun SkeletonTile() {
        var show by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { delay(300); show = true }
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(if (show) LumoraColors.Surface else Color.Transparent)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f).background(if (show) LumoraColors.SurfaceHigh else Color.Transparent))
            Spacer(Modifier.height(44.dp))
        }
    }

    @Composable
    private fun AlbumTile(album: MemoryBook.Album, onClick: () -> Unit) {
        val press = remember { MutableInteractionSource() }
        val paper = remember(album.paper) {
            runCatching { Color(android.graphics.Color.parseColor(album.paper)) }.getOrDefault(LumoraColors.SurfaceHigh)
        }
        Column(Modifier.pressShrink(press).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
            .clickable(interactionSource = press, indication = LocalIndication.current, onClick = onClick)) {
            // An album with no cover shows its own page colour, as on MemoryBook.
            Box(Modifier.fillMaxWidth().aspectRatio(1f).background(paper), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.AutoStories, null, tint = Color(0x66000000), modifier = Modifier.size(32.dp))
                if (!album.coverUrl.isNullOrBlank()) {
                    AsyncImage(album.coverUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                Text(album.title, color = LumoraColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(album.role.replaceFirstChar { it.uppercase() }, color = LumoraColors.TextSecondary, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
