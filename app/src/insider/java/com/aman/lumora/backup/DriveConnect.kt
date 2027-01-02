// Adding Google Drive as a backup location: Google's permission screen, then what locks the backup: a passkey with a
// recovery code, or a passphrase.
package com.aman.lumora.backup

import android.app.Activity
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.os.Build
import android.os.PersistableBundle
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardCapitalization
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
import org.json.JSONObject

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

private enum class Step { START, OPEN, PASSPHRASE, CODE }

/** A recovery code waiting to be written down, and what to do once it is. */
private class NewCode(val code: String, val keep: suspend () -> Unit)

/** Makes or opens the backup's lock and adds the location. */
@Composable
internal fun DriveLockDialog(setup: DriveSetup, onDismiss: () -> Unit, onAdded: (BackupLocation) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val withPasskey = setup.folders.firstOrNull { DriveCrypto.hasPasskey(it.header) }
    val withPassphrase = setup.folders.filter { DriveCrypto.hasPassphrase(it.header) }
    var step by remember(setup) {
        mutableStateOf(when {
            withPasskey != null -> Step.OPEN
            setup.folders.isNotEmpty() -> Step.PASSPHRASE
            BackupPasskeys.supported -> Step.START
            else -> Step.PASSPHRASE
        })
    }
    var fresh by remember(setup) { mutableStateOf(setup.folders.isEmpty()) }
    var first by remember(setup) { mutableStateOf("") }
    var again by remember(setup) { mutableStateOf("") }
    var typed by remember(setup) { mutableStateOf("") }
    var show by remember { mutableStateOf(false) }
    var made by remember(setup) { mutableStateOf<NewCode?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember(setup) { mutableStateOf<String?>(null) }

    fun work(block: suspend () -> Unit) {
        working = true
        problem = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Couldn't set up Google Drive"
            } finally {
                working = false
            }
        }
    }

    suspend fun add(id: String, folder: String, key: ByteArray, passkey: Boolean) {
        // Drive's room is limited, so nothing goes up by itself until the owner says so.
        val location = BackupLocation("drive-$id", "Google Drive", "", key, emptyList(), auto = false,
            kind = BackupLocation.DRIVE, account = setup.account, folderId = folder, passkey = passkey)
        withContext(Dispatchers.IO) { BackupStore.put(context, location) }
        onAdded(location)
    }

    fun createWithPasskey() = work {
        val prfSalt = DriveCrypto.randomBytes(32)
        val passkey = BackupPasskeys.provider.create(context as Activity, "Lumora backup · ${setup.account}", prfSalt)
        val (header, key) = DriveCrypto.newVault()
        val code = DriveCrypto.recoveryCode()
        DriveCrypto.addPasskey(header, key, passkey, prfSalt)
        DriveCrypto.addRecovery(header, key, code)
        // Nothing is made in Drive until the code is written down.
        made = NewCode(code) {
            val folder = withContext(Dispatchers.IO) { DriveVault.create(setup.api, header) }
            add(header.getString("id"), folder, key, true)
        }
    }

    fun openWithPasskey() = work {
        val folder = withPasskey ?: return@work
        val slot = folder.header.getJSONObject("passkey")
        val secret = BackupPasskeys.provider.use(context as Activity, slot.getString("credential"),
            Wire.fromBase64(slot.getString("prfSalt")))
        val key = DriveCrypto.openPasskey(folder.header, secret)
        if (key == null) problem = "That passkey doesn't open this backup. Use the recovery code."
        else add(folder.header.getString("id"), folder.id, key, true)
    }

    fun openWithCode() = work {
        val found = setup.folders.firstNotNullOfOrNull { folder ->
            DriveCrypto.openRecovery(folder.header, typed)?.let { folder to it }
        }
        if (found == null) problem = "That code doesn't open this backup."
        else add(found.first.header.getString("id"), found.first.id, found.second, DriveCrypto.hasPasskey(found.first.header))
    }

    fun confirmPassphrase() = work {
        val passphrase = first.toCharArray()
        val opened = withContext(Dispatchers.IO) {
            if (fresh) {
                val (header, key) = DriveCrypto.createVault(passphrase)
                Triple(header, DriveVault.create(setup.api, header), key)
            } else withPassphrase.firstNotNullOfOrNull { folder ->
                DriveCrypto.openVault(folder.header, passphrase)?.let { Triple(folder.header, folder.id, it) }
            }
        }
        passphrase.fill(' ')
        if (opened == null) problem = "That passphrase doesn't open this backup."
        else add(opened.first.getString("id"), opened.second, opened.third, DriveCrypto.hasPasskey(opened.first))
    }

    made?.let { new ->
        RecoveryCodeDialog(new.code, working, problem, onCancel = onDismiss) { work { new.keep() } }
        return
    }

    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = {
            Text(when {
                step == Step.START -> "Lock the backup"
                step == Step.OPEN -> "Open your backup"
                step == Step.CODE -> "Enter your recovery code"
                fresh -> "Choose a passphrase"
                else -> "Enter your passphrase"
            })
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Explain(when {
                    step == Step.START -> "A passkey in your password manager will lock the backup in ${setup.account}, so there is nothing to remember. You confirm with your fingerprint or screen lock, then write down a recovery code."
                    step == Step.OPEN -> "${setup.account} already has a Lumora backup."
                    step == Step.CODE -> "The code you wrote down when you set up the passkey."
                    fresh -> "It locks the backup in ${setup.account}. Lumora can't reset it: without it the backup can't be opened, so keep it somewhere safe. At least ${DriveCrypto.MIN_PASSPHRASE} characters."
                    else -> "${setup.account} already has a Lumora backup. Type its passphrase to use it."
                })
                if (step == Step.PASSPHRASE) {
                    PassphraseField(first, "Passphrase", show) { first = it }
                    if (fresh) PassphraseField(again, "Type it again", show) { again = it }
                    TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show") }
                }
                if (step == Step.CODE) CodeField(typed, "Recovery code") { typed = it }
                if (step == Step.START) {
                    TextButton(onClick = { step = Step.PASSPHRASE; problem = null }, enabled = !working) { Text("Use a passphrase instead") }
                }
                if (step == Step.OPEN) {
                    TextButton(onClick = { step = Step.CODE; problem = null }, enabled = !working) { Text("Use the recovery code") }
                    if (withPassphrase.isNotEmpty()) {
                        TextButton(onClick = { step = Step.PASSPHRASE; problem = null }, enabled = !working) { Text("Use the passphrase") }
                    }
                }
                if (!fresh) {
                    TextButton(onClick = {
                        fresh = true
                        first = ""
                        problem = null
                        step = if (BackupPasskeys.supported) Step.START else Step.PASSPHRASE
                    }, enabled = !working) { Text("Lost it? Start a new backup") }
                }
                problem?.let { Problem(it) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = {
            when (step) {
                Step.START -> TextButton(onClick = ::createWithPasskey, enabled = !working) { Text("Create passkey") }
                Step.OPEN -> TextButton(onClick = ::openWithPasskey, enabled = !working && BackupPasskeys.supported) { Text("Use passkey") }
                Step.CODE -> TextButton(onClick = ::openWithCode, enabled = !working && DriveCrypto.normalizeCode(typed).length == 24) {
                    Text("Open backup")
                }
                Step.PASSPHRASE -> TextButton(onClick = ::confirmPassphrase,
                    enabled = !working && first.length >= DriveCrypto.MIN_PASSPHRASE && (!fresh || first == again)) {
                    Text(if (fresh) "Create backup" else "Open backup")
                }
            }
        },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("Cancel") } }
    )
}

/** Puts a passkey on a backup this phone already has open, or replaces the passkey and recovery code it has. */
@Composable
internal fun PasskeySetupDialog(location: BackupLocation, onDismiss: () -> Unit, onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var made by remember { mutableStateOf<NewCode?>(null) }
    var working by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }

    fun work(block: suspend () -> Unit) {
        working = true
        problem = null
        scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                problem = e.message ?: "Couldn't reach Google Drive"
            } finally {
                working = false
            }
        }
    }

    fun create() = work {
        val api = BackupTargets.drive(context, location)
        val folder = withContext(Dispatchers.IO) { DriveVault.read(api, location.folderId) }
            ?: throw PasskeyProblem("The Lumora Backup folder isn't in Drive any more.")
        val prfSalt = DriveCrypto.randomBytes(32)
        val passkey = BackupPasskeys.provider.create(context as Activity, "Lumora backup · ${location.account}", prfSalt)
        val header = JSONObject(folder.header.toString())
        val code = DriveCrypto.recoveryCode()
        DriveCrypto.addPasskey(header, location.key, passkey, prfSalt)
        DriveCrypto.addRecovery(header, location.key, code)
        // The old way in keeps working until the new code is written down.
        made = NewCode(code) {
            withContext(Dispatchers.IO) {
                DriveVault.save(api, folder, header)
                BackupStore.update(context, location.id) { it.copy(passkey = true) }
            }
            onDone()
        }
    }

    made?.let { new ->
        RecoveryCodeDialog(new.code, working, problem, onCancel = onDismiss) { work { new.keep() } }
        return
    }
    AlertDialog(
        onDismissRequest = { if (!working) onDismiss() },
        title = { Text(if (location.passkey) "New passkey and code?" else "Unlock with a passkey") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Explain(if (location.passkey) "Use this if the passkey or the recovery code is lost. The old ones stop working."
                    else "A new phone then needs only your fingerprint or screen lock. You also write down a recovery code. Nothing is uploaded again, and a passphrase you already have keeps working.")
                problem?.let { Problem(it) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = ::create, enabled = !working) { Text("Create passkey") } },
        dismissButton = { TextButton(onClick = onDismiss, enabled = !working) { Text("Cancel") } }
    )
}

/** Shows a new recovery code and doesn't go on until its end has been typed back. */
@Composable
private fun RecoveryCodeDialog(code: String, working: Boolean, problem: String?, onCancel: () -> Unit, onSaved: () -> Unit) {
    val context = LocalContext.current
    var typed by remember(code) { mutableStateOf("") }
    val matches = DriveCrypto.normalizeCode(typed) == DriveCrypto.normalizeCode(code).takeLast(4)
    AlertDialog(
        // A stray tap outside must not lose the code.
        onDismissRequest = {},
        title = { Text("Write down your recovery code") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Explain("It is the only way in if the passkey is gone. Keep it away from this phone; paper at home is fine. Lumora won't show it again.")
                Text(code.chunked(15).joinToString("\n") { it.trimEnd('-') }, fontFamily = FontFamily.Monospace,
                    fontSize = 20.sp, color = LumoraColors.TextPrimary)
                TextButton(onClick = { copySecret(context, code) }) { Text("Copy") }
                CodeField(typed, "Type its last 4 characters") { typed = it }
                problem?.let { Problem(it) }
                if (working) LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        },
        confirmButton = { TextButton(onClick = onSaved, enabled = matches && !working) { Text("I saved it") } },
        dismissButton = { TextButton(onClick = onCancel, enabled = !working) { Text("Cancel") } }
    )
}

private fun copySecret(context: android.content.Context, code: String) {
    val clip = ClipData.newPlainText("Lumora recovery code", code)
    // Keeps the code out of the clipboard's preview.
    if (Build.VERSION.SDK_INT >= 24) clip.description.extras = PersistableBundle().apply {
        putBoolean(if (Build.VERSION.SDK_INT >= 33) ClipDescription.EXTRA_IS_SENSITIVE else "android.content.extra.IS_SENSITIVE", true)
    }
    context.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
}

@Composable
private fun Explain(text: String) = Text(text, color = LumoraColors.TextSecondary, fontSize = 13.sp)

@Composable
private fun Problem(text: String) = Text(text, color = LumoraColors.Danger, fontSize = 13.sp)

@Composable
private fun CodeField(value: String, label: String, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, shape = RoundedCornerShape(12.dp),
        keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, autoCorrectEnabled = false,
            keyboardType = KeyboardType.Password),
        modifier = Modifier.fillMaxWidth())
}

@Composable
private fun PassphraseField(value: String, label: String, show: Boolean, onChange: (String) -> Unit) {
    OutlinedTextField(value, onChange, label = { Text(label) }, singleLine = true, shape = RoundedCornerShape(12.dp),
        visualTransformation = if (show) VisualTransformation.None else PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        modifier = Modifier.fillMaxWidth())
}
