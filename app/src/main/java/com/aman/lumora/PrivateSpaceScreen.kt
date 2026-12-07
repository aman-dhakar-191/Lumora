package com.aman.lumora

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun PrivateSpaceScreen() {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { PrivateSpaceStore(context) }
    var albums by remember { mutableStateOf(store.albums()) }
    var importing by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }
    var deleteTarget by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            scope.launch {
                importing = true
                message = null
                try {
                    context.contentResolver.takePersistableUriPermission(
                        uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                    val imported = withContext(Dispatchers.IO) { store.importAlbum(uri) }
                    albums = store.albums()
                    message = "Imported ${imported.name} · ${imported.photoCount} items encrypted"
                } catch (error: Exception) {
                    message = error.message ?: "Could not import this folder"
                } finally {
                    importing = false
                }
            }
        }
    }

    deleteTarget?.let { album ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete encrypted album?") },
            text = { Text("${album.name} and its encrypted copies will be permanently deleted from Private Space. The original folder is unchanged.") },
            confirmButton = {
                TextButton(onClick = {
                    store.deleteAlbum(album.id)
                    albums = store.albums()
                    deleteTarget = null
                }) { Text("Delete", color = Color(0xFFFF8A8A)) }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("Cancel") } }
        )
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Rounded.Lock, contentDescription = null, tint = Color(0xFFC5A6FF), modifier = Modifier.size(30.dp))
                Spacer(Modifier.width(12.dp))
                Column(Modifier.weight(1f)) {
                    Text("Encrypted album storage", color = Color.White, fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
                    Text("Whole folders are copied into app-private encrypted storage. Originals stay untouched.",
                        color = Color(0xFF9297A8), fontSize = 12.sp)
                }
            }
        }
        item {
            Button(
                onClick = { folderPicker.launch(null) },
                enabled = !importing,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC5A6FF), contentColor = Color(0xFF171421))
            ) {
                if (importing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                else Icon(Icons.Rounded.CreateNewFolder, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(if (importing) "Encrypting folder…" else "Import entire folder")
            }
        }
        if (message != null) {
            item { Text(message!!, color = Color(0xFF9DD9CF), fontSize = 13.sp) }
        }
        item {
            Text("PRIVATE ALBUMS", color = Color(0xFFC5A6FF), fontSize = 11.sp,
                fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
        }
        if (albums.isEmpty()) {
            item {
                Box(Modifier.fillMaxWidth().padding(vertical = 36.dp), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(Icons.Rounded.FolderLock, contentDescription = null, tint = Color(0xFF777D90), modifier = Modifier.size(48.dp))
                        Spacer(Modifier.height(10.dp))
                        Text("No private albums yet", color = Color.White, fontWeight = FontWeight.Medium)
                        Text("Import a folder to keep its album grouping encrypted.", color = Color(0xFF9297A8), fontSize = 12.sp)
                    }
                }
            }
        } else {
            items(albums, key = { it.id }) { album ->
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                        .background(Color(0xFF191C26)).padding(14.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(Icons.Rounded.FolderLock, contentDescription = null, tint = Color(0xFFC5A6FF), modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(album.name, color = Color.White, fontWeight = FontWeight.Medium, fontSize = 15.sp)
                        Text("${album.photoCount} encrypted items", color = Color(0xFF9297A8), fontSize = 12.sp)
                    }
                    IconButton(onClick = { deleteTarget = album }) {
                        Icon(Icons.Rounded.DeleteOutline, contentDescription = "Delete private album", tint = Color(0xFFFF8A8A))
                    }
                }
            }
        }
        item {
            Text("Private Space stores encrypted copies. Your source folder is not deleted or modified.",
                color = Color(0xFF777D90), fontSize = 11.sp)
        }
    }
}
