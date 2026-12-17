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
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aman.lumora.LibraryStore
import com.aman.lumora.LumoraColors
import com.aman.lumora.LumoraTheme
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
        var busy by remember { mutableStateOf(false) }
        var error by remember { mutableStateOf<String?>(null) }
        var newName by remember { mutableStateOf("") }

        fun send(album: MemoryBook.Album) {
            busy = true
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
                    busy = false
                }
            }
        }

        LaunchedEffect(email) {
            if (email != null && albums == null) {
                try { albums = MemoryBook.albums() } catch (e: Exception) { error = e.message }
            }
        }

        Column(
            Modifier.fillMaxSize().background(LumoraColors.Background).padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text("Add to MemoryBook", color = LumoraColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.SemiBold)
            Text(
                when {
                    uris.isEmpty() && leftOut > 0 -> "Photos from Private Space and hidden albums can't be added."
                    uris.isEmpty() -> "Nothing to add."
                    leftOut > 0 -> "${uris.size} photos. $leftOut from Private Space or hidden albums are left out."
                    else -> if (uris.size == 1) "1 photo, added as a new page." else "${uris.size} photos, added as new pages."
                },
                color = LumoraColors.TextSecondary, fontSize = 14.sp,
            )
            error?.let { Text(it, color = LumoraColors.Danger, fontSize = 14.sp) }
            when {
                uris.isEmpty() -> TextButton(onClick = { finish() }) { Text("Close") }
                busy -> Row(verticalAlignment = Alignment.CenterVertically) {
                    CircularProgressIndicator(Modifier.padding(end = 12.dp))
                    Text("Getting the photos ready…", color = LumoraColors.TextSecondary)
                }
                email == null -> Button(onClick = {
                    error = null
                    scope.launch {
                        try { email = MemoryBook.signIn(this@MemoryBookShareActivity) } catch (e: Exception) { error = e.message }
                    }
                }) { Text("Sign in with Google") }
                albums == null && error == null -> CircularProgressIndicator()
                else -> {
                    Text("Signed in as $email", color = LumoraColors.TextMuted, fontSize = 12.sp)
                    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
                        items(albums.orEmpty(), key = { it.id }) { a ->
                            Row(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(LumoraColors.Surface)
                                    .clickable { send(a) }.padding(horizontal = 14.dp, vertical = 14.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(a.title, color = LumoraColors.TextPrimary, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                                    Text(a.role.replaceFirstChar { it.uppercase() }, color = LumoraColors.TextSecondary, fontSize = 12.sp)
                                }
                            }
                        }
                        item {
                            Spacer(Modifier.height(8.dp))
                            OutlinedTextField(newName, { newName = it }, label = { Text("New album") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth())
                            TextButton(enabled = newName.isNotBlank(), onClick = {
                                scope.launch {
                                    try { send(MemoryBook.createAlbum(newName)) } catch (e: Exception) { error = e.message }
                                }
                            }) { Text("Create and add") }
                        }
                    }
                    TextButton(onClick = { finish() }) { Text("Cancel") }
                }
            }
        }
    }
}
