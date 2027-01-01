// Adding Google Drive as a backup location: Google's permission screen, then the passphrase that locks the backup.
package com.aman.lumora.backup

import android.app.Activity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.aman.lumora.LumoraColors
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.Identity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the Google account that was just allowed already holds. */
internal class DriveSetup(val api: DriveApi, val account: String, val folders: List<DriveFolder>)

/**
 * Asks Google to let Lumora use Drive, showing its screen when needed, then hands [allowed] the result.
 * [account] empty means whichever the owner picks.
 */
@Composable
internal fun rememberDrivePermission(onMessage: (String) -> Unit, allowed: (AuthorizationResult) -> Unit): (account: String) -> Unit {
    val activity = LocalContext.current as Activity
    val done by rememberUpdatedState(allowed)
    val say by rememberUpdatedState(onMessage)
    val consent = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { result ->
        try {
            done(Identity.getAuthorizationClient(activity).getAuthorizationResultFromIntent(result.data))
        } catch (e: Exception) {
            say(DriveAuth.explain(e))
        }
    }
    return { account ->
        Identity.getAuthorizationClient(activity).authorize(DriveAuth.request(account))
            .addOnSuccessListener { result ->
                val screen = result.pendingIntent
                if (result.hasResolution() && screen != null) {
                    consent.launch(IntentSenderRequest.Builder(screen.intentSender).build())
                } else done(result)
            }
            .addOnFailureListener { say(DriveAuth.explain(it)) }
    }
}

/** Looks at the account that was just allowed. */
internal suspend fun readDrive(result: AuthorizationResult): DriveSetup = withContext(Dispatchers.IO) {
    val token = DriveAuth.tokenOf(result)
    val api = DriveApi(object : DriveTokens {
        override fun token() = token
        override fun refused(token: String) = Unit
    })
    val account = api.quota().email
    DriveSetup(api, account, DriveVault.find(api))
}

/** Asks for the passphrase and adds the location. */
@Composable
internal fun DrivePassphraseDialog(setup: DriveSetup, onDismiss: () -> Unit, onAdded: (BackupLocation) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var fresh by remember(setup) { mutableStateOf(setup.folders.isEmpty()) }
    var first by remember(setup) { mutableStateOf("") }
    var again by remember(setup) { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var problem by remember(setup) { mutableStateOf<String?>(null) }
    val ready = !working && first.length >= DriveCrypto.MIN_PASSPHRASE && (!fresh || first == again)

    fun confirm() {
        working = true
        problem = null
        scope.launch {
            try {
                val location = withContext(Dispatchers.IO) {
                    val passphrase = first.toCharArray()
                    val made = if (fresh) {
                        val (header, key) = DriveCrypto.createVault(passphrase)
                        Triple(header.getString("id"), DriveVault.create(setup.api, header), key)
                    } else setup.folders.firstNotNullOfOrNull { folder ->
                        DriveCrypto.openVault(folder.header, passphrase)?.let { Triple(folder.header.getString("id"), folder.id, it) }
                    }
                    passphrase.fill(' ')
                    made?.let { (id, folder, key) ->
                        // Drive's room is limited, so nothing goes up by itself until the owner says so.
                        BackupLocation("drive-$id", "Google Drive", "", key, emptyList(), auto = false,
                            kind = BackupLocation.DRIVE, account = setup.account, folderId = folder)
                            .also { BackupStore.put(context, it) }
                    }
                }
                if (location == null) problem = "That passphrase doesn't open this backup." else onAdded(location)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Couldn't set up Google Drive"
            } finally {
                working = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(if (fresh) "Choose a passphrase" else "Enter your passphrase") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(if (fresh) "It locks the backup in ${setup.account}. Lumora can't reset it: without it the backup can't be opened, so keep it somewhere safe. At least ${DriveCrypto.MIN_PASSPHRASE} characters."
                    else "${setup.account} already has a Lumora backup. Type its passphrase to use it.",
                    color = LumoraColors.TextSecondary, fontSize = 13.sp)
                PassphraseField(first, "Passphrase", show) { first = it }
                if (fresh) PassphraseField(again, "Type it again", show) { again = it }
                Row {
                    TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") }
                    if (!fresh) TextButton(onClick = { fresh = true; first = ""; problem = null }, enabled = !working) {
                        Text("Forgot it? Start a new backup")
                    }
                }
                problem?.let { Text(it, color = LumoraColors.Danger, fontSize = 13.sp) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = ::confirm, enabled = ready) { Text(if (fresh) "Create backup" else "Open backup") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("Cancel") } }
    )
}

@Composable
private fun PassphraseField(value: String, label: String, show: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(12.dp),
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
}
