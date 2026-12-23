package com.aman.lumora.memorybook

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import com.aman.lumora.TimelineScroller
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccountCircle
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.aman.lumora.LibraryStore
import com.aman.lumora.LumoraColors
import com.aman.lumora.TitleFont
import com.aman.lumora.LumoraTheme
import com.aman.lumora.NameDialog
import com.aman.lumora.PickerNewTile
import com.aman.lumora.PickerSectionHeader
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
            busy = "Getting the photos ready…"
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

        LaunchedEffect(email, loadTry) {
            if (email != null && albums == null) {
                try { albums = MemoryBook.albums() } catch (e: Exception) { error = e.message }
            }
        }

        val summary = when {
            uris.isEmpty() && leftOut > 0 -> "Photos from Private Space and hidden albums can't be added."
            uris.isEmpty() -> "Nothing to add."
            leftOut > 0 -> "${uris.size} photos. $leftOut from Private Space or hidden albums are left out."
            else -> if (uris.size == 1) "1 photo, added as a new page" else "${uris.size} photos, added as new pages"
        }

        // Fills the screen behind the status and navigation bars; content keeps clear of them and of the keyboard.
        Box(Modifier.fillMaxSize().background(LumoraColors.Background)) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding()) {
                Row(Modifier.fillMaxWidth().padding(start = 4.dp, end = 8.dp, top = 8.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { finish() }) { Icon(Icons.Rounded.Close, "Close", tint = LumoraColors.TextPrimary) }
                    Column(Modifier.weight(1f)) {
                        Text("Add to MemoryBook", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontFamily = TitleFont,
                            fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(summary, color = LumoraColors.TextSecondary, fontSize = 13.sp)
                    }
                }
                if (email != null && uris.isNotEmpty()) {
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Rounded.AccountCircle, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Signed in as $email", color = LumoraColors.TextMuted, fontSize = 12.sp,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
                error?.let {
                    Text(it, color = LumoraColors.Danger, fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)
                            .clip(RoundedCornerShape(12.dp)).background(LumoraColors.Danger.copy(alpha = 0.12f))
                            .padding(horizontal = 12.dp, vertical = 10.dp))
                }
                when {
                    uris.isEmpty() -> Message(null) {
                        Button(onClick = { finish() }) { Text("Close") }
                    }
                    busy != null -> Message(busy) { CircularProgressIndicator(color = LumoraColors.Accent) }
                    email == null -> Message("Sign in to MemoryBook with the Google account your albums are on.") {
                        Button(onClick = {
                            error = null
                            scope.launch {
                                try { email = MemoryBook.signIn(this@MemoryBookShareActivity) } catch (e: Exception) { error = e.message }
                            }
                        }) { Text("Sign in with Google") }
                    }
                    albums == null && error == null -> Message(null) { CircularProgressIndicator(color = LumoraColors.Accent) }
                    albums == null -> Message(null) {
                        OutlinedButton(onClick = { error = null; loadTry++ }) { Text("Try again") }
                    }
                    else -> Box(Modifier.fillMaxSize()) {
                    val albumGrid = rememberLazyGridState()
                    LazyVerticalGrid(
                        columns = GridCells.Adaptive(minSize = 104.dp),
                        state = albumGrid,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        item(key = "header", span = { GridItemSpan(maxLineSpan) }) {
                            PickerSectionHeader("Your albums", "Tap an album to add the photos to it.")
                        }
                        item(key = "new") {
                            PickerNewTile("New album", "In MemoryBook", Icons.Rounded.Add) { naming = true }
                        }
                        items(albums.orEmpty(), key = { it.id }) { a -> AlbumTile(a) { send(a) } }
                    }
                    TimelineScroller(com.aman.lumora.rememberGridSource(albumGrid))
                    }
                }
            }
        }

        if (naming) {
            NameDialog("New MemoryBook album", "", "Create and add", onDismiss = { naming = false }) { name ->
                naming = false
                error = null
                busy = "Making the album…"
                scope.launch {
                    try { send(MemoryBook.createAlbum(name)) } catch (e: Exception) { error = e.message; busy = null }
                }
            }
        }
    }

    @Composable
    private fun Message(text: String?, action: @Composable () -> Unit) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 32.dp),
            horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
            text?.let { Text(it, color = LumoraColors.TextSecondary, fontSize = 14.sp, textAlign = TextAlign.Center) }
            action()
        }
    }

    @Composable
    private fun AlbumTile(album: MemoryBook.Album, onClick: () -> Unit) {
        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface).clickable(onClick = onClick)) {
            Box(Modifier.fillMaxWidth().aspectRatio(1f).background(LumoraColors.SurfaceHigh), contentAlignment = Alignment.Center) {
                Icon(Icons.Rounded.AutoStories, null, tint = LumoraColors.TextMuted, modifier = Modifier.size(32.dp))
                if (!album.coverUrl.isNullOrBlank()) {
                    AsyncImage(album.coverUrl, null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
                }
            }
            Column(Modifier.padding(horizontal = 8.dp, vertical = 7.dp)) {
                Text(album.title, color = LumoraColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Medium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(album.role.replaceFirstChar { it.uppercase() }, color = LumoraColors.TextSecondary, fontSize = 12.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}
