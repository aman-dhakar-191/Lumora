package com.aman.lumora

import androidx.fragment.app.FragmentActivity
import android.view.WindowManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val privateAccent = Color(0xFFC5A6FF)
private val privatePanel = Color(0xFF191C26)

@Composable
fun PrivateSpaceScreen() {
    val context = LocalContext.current
    val activity = context as? FragmentActivity
    val scope = rememberCoroutineScope()
    val store = remember { PrivateSpaceStore(context) }
    val security = remember { PrivateSpaceSecurity(context) }
    var unlocked by remember { mutableStateOf(false) }
    var pin by remember { mutableStateOf("") }
    var confirmPin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var albums by remember { mutableStateOf(store.albums()) }
    var selectedAlbum by remember { mutableStateOf<PrivateSpaceStore.Album?>(null) }
    var selectedIndex by remember { mutableIntStateOf(-1) }
    var files by remember { mutableStateOf<Map<String, File>>(emptyMap()) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf<String?>(null) }

    val authenticators = BiometricManager.Authenticators.BIOMETRIC_STRONG or BiometricManager.Authenticators.DEVICE_CREDENTIAL
    val canAuthenticate = remember { BiometricManager.from(context).canAuthenticate(authenticators) == BiometricManager.BIOMETRIC_SUCCESS }

    fun lock() {
        unlocked = false
        selectedAlbum = null
        selectedIndex = -1
        files.values.forEach { it.delete() }
        files = emptyMap()
        store.clearViewingCache()
    }

    fun authenticateBiometric() {
        val host = activity ?: return
        val prompt = BiometricPrompt(host, ContextCompat.getMainExecutor(context),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    unlocked = true
                    error = null
                }
                override fun onAuthenticationError(code: Int, message: CharSequence) { error = message.toString() }
            })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Private Space")
            .setSubtitle("Authenticate to access encrypted albums")
            .setAllowedAuthenticators(authenticators)
            .build())
    }

    SideEffect {
        if (unlocked) activity?.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        else activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
    DisposableEffect(activity) {
        onDispose { activity?.window?.clearFlags(WindowManager.LayoutParams.FLAG_SECURE) }
    }

    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) scope.launch {
            busy = true
            try {
                context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                val imported = withContext(Dispatchers.IO) { store.importAlbum(uri) }
                albums = store.albums()
                message = "Imported ${imported.name} · ${imported.photoCount} encrypted items"
            } catch (e: Exception) { message = e.message ?: "Import failed" }
            finally { busy = false }
        }
    }

    val photos = remember(selectedAlbum, albums) { selectedAlbum?.let { store.photos(it.id) }.orEmpty() }
    LaunchedEffect(unlocked, selectedAlbum?.id) {
        if (unlocked && selectedAlbum != null) {
            files = withContext(Dispatchers.IO) {
                photos.associate { it.id to store.openForViewing(it) }
            }
        } else {
            files.values.forEach { it.delete() }
            files = emptyMap()
        }
    }

    if (!unlocked) {
        Column(Modifier.fillMaxSize().padding(26.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
            Icon(Icons.Rounded.Lock, null, tint = privateAccent, modifier = Modifier.size(54.dp))
            Spacer(Modifier.height(16.dp))
            Text(if (security.hasPin) "Unlock Private Space" else "Create Private Space PIN", color = Color.White, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
            Text("Your albums are encrypted and protected", color = Color(0xFF9297A8), fontSize = 13.sp)
            Spacer(Modifier.height(22.dp))
            OutlinedTextField(pin, { if (it.length <= 12 && it.all(Char::isDigit)) pin = it },
                label = { Text(if (security.hasPin) "PIN" else "New PIN") },
                visualTransformation = PasswordVisualTransformation(),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true)
            if (!security.hasPin) {
                Spacer(Modifier.height(10.dp))
                OutlinedTextField(confirmPin, { if (it.length <= 12 && it.all(Char::isDigit)) confirmPin = it },
                    label = { Text("Confirm PIN") }, visualTransformation = PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword), singleLine = true)
            }
            if (error != null) { Spacer(Modifier.height(8.dp)); Text(error!!, color = Color(0xFFFF8A8A), fontSize = 12.sp) }
            Spacer(Modifier.height(16.dp))
            Button(onClick = {
                if (!security.hasPin) {
                    if (pin.length !in 4..12) error = "PIN must contain 4–12 digits"
                    else if (pin != confirmPin) error = "PINs do not match"
                    else if (security.setPin(pin)) { unlocked = true; pin = ""; confirmPin = ""; error = null }
                } else if (security.verifyPin(pin)) { unlocked = true; pin = ""; error = null }
                else { pin = ""; error = "Incorrect PIN" }
            }, modifier = Modifier.fillMaxWidth(), colors = ButtonDefaults.buttonColors(containerColor = privateAccent, contentColor = Color(0xFF171421))) {
                Text(if (security.hasPin) "Unlock with PIN" else "Set PIN and unlock")
            }
            if (security.hasPin && canAuthenticate) {
                TextButton(onClick = ::authenticateBiometric) {
                    Icon(Icons.Rounded.Fingerprint, null); Spacer(Modifier.width(8.dp)); Text("Use biometrics / device lock")
                }
            }
        }
        return
    }

    if (selectedIndex >= 0 && selectedIndex < photos.size) {
        val photo = photos[selectedIndex]
        Column(Modifier.fillMaxSize().background(Color.Black)) {
            Row(Modifier.fillMaxWidth().statusBarsPadding(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { selectedIndex = -1 }) { Icon(Icons.Rounded.ArrowBack, "Back", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(photo.name, color = Color.White, maxLines = 1)
                    Text("${selectedIndex + 1} of ${photos.size}", color = Color.LightGray, fontSize = 12.sp)
                }
                IconButton(onClick = ::lock) { Icon(Icons.Rounded.Lock, "Lock", tint = Color.White) }
            }
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                files[photo.id]?.let { AsyncImage(it, photo.name, Modifier.fillMaxSize()) }
                    ?: CircularProgressIndicator(color = privateAccent)
            }
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(12.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                TextButton(onClick = { selectedIndex-- }, enabled = selectedIndex > 0) { Text("Previous") }
                TextButton(onClick = { selectedIndex++ }, enabled = selectedIndex < photos.lastIndex) { Text("Next") }
            }
        }
        return
    }

    if (selectedAlbum != null) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { selectedAlbum = null }) { Icon(Icons.Rounded.ArrowBack, "Back", tint = Color.White) }
                Column(Modifier.weight(1f)) {
                    Text(selectedAlbum!!.name, color = Color.White, fontWeight = FontWeight.SemiBold)
                    Text("${photos.size} encrypted items", color = Color(0xFF9297A8), fontSize = 12.sp)
                }
                IconButton(onClick = ::lock) { Icon(Icons.Rounded.Lock, "Lock", tint = privateAccent) }
            }
            LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(3.dp), horizontalArrangement = Arrangement.spacedBy(3.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                photos.groupBy { it.relativePath }.toSortedMap().forEach { (folder, group) ->
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Text(if (folder.isBlank()) selectedAlbum!!.name else folder, color = privateAccent,
                            fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.fillMaxWidth().padding(6.dp))
                    }
                    items(group, key = { it.id }) { photo ->
                        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(5.dp))
                            .background(privatePanel).clickable { selectedIndex = photos.indexOfFirst { it.id == photo.id } }) {
                            files[photo.id]?.let { AsyncImage(it, photo.name, Modifier.fillMaxSize()) }
                                ?: CircularProgressIndicator(Modifier.align(Alignment.Center).size(18.dp), strokeWidth = 2.dp, color = privateAccent)
                        }
                    }
                }
            }
        }
        return
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Private Space", color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Text("Encrypted albums · originals remain untouched", color = Color(0xFF9297A8), fontSize = 12.sp)
            }
            IconButton(onClick = ::lock) { Icon(Icons.Rounded.Lock, "Lock", tint = privateAccent) }
        }
        Spacer(Modifier.height(12.dp))
        Button(onClick = { folderPicker.launch(null) }, enabled = !busy, modifier = Modifier.fillMaxWidth(),
            colors = ButtonDefaults.buttonColors(containerColor = privateAccent, contentColor = Color(0xFF171421))) {
            if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) else Icon(Icons.Rounded.CreateNewFolder, null)
            Spacer(Modifier.width(8.dp)); Text(if (busy) "Encrypting folder…" else "Import entire folder")
        }
        message?.let { Text(it, color = Color(0xFF9DD9CF), fontSize = 12.sp, modifier = Modifier.padding(vertical = 8.dp)) }
        Spacer(Modifier.height(12.dp))
        if (albums.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text("No private albums yet", color = Color(0xFF9297A8)) }
        } else {
            albums.forEach { album ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(15.dp)).background(privatePanel)
                    .clickable { selectedAlbum = album }.padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Rounded.Folder, null, tint = privateAccent, modifier = Modifier.size(28.dp))
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(album.name, color = Color.White, fontWeight = FontWeight.Medium)
                        Text("${album.photoCount} encrypted items", color = Color(0xFF9297A8), fontSize = 12.sp)
                    }
                    Icon(Icons.Rounded.ChevronRight, null, tint = Color(0xFF858B9D))
                }
                Spacer(Modifier.height(9.dp))
            }
        }
    }
}
