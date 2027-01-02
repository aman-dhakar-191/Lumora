package com.aman.lumora.backup

import android.app.Activity
import android.content.ClipboardManager
import android.content.Context
import android.util.Log
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aman.lumora.LumoraTheme
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class PasskeyUiTest {
    @get:Rule val compose = createComposeRule()

    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val drive = PretendDrive()
    private val api = DriveApi(pretendTokens, drive) { }
    private val secrets = mutableMapOf<String, ByteArray>()
    private var refuse: String? = null

    private val passkeys = object : Passkeys {
        override suspend fun create(activity: Activity, name: String, salt: ByteArray): PasskeyMade {
            refuse?.let { throw PasskeyProblem(it) }
            val id = "cred-${secrets.size}"
            val secret = DriveCrypto.randomBytes(32)
            secrets[id] = secret
            return PasskeyMade(id, secret)
        }

        override suspend fun use(activity: Activity, credentialId: String, salt: ByteArray) =
            secrets[credentialId] ?: throw PasskeyProblem("not there")
    }

    @Before
    fun prepare() {
        BackupPasskeys.provider = passkeys
        BackupTargets.drive = { _, _ -> api }
        BackupStore.locations(context).forEach { BackupStore.remove(context, it.id) }
    }

    private fun waitFor(text: String) = compose.waitUntil(20_000) {
        compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    }

    private fun click(text: String) {
        waitFor(text)
        compose.onNodeWithText(text).performClick()
        Log.i("E2E", "tapped $text")
    }

    private fun copied(): String {
        click("Copy")
        compose.waitForIdle()
        return context.getSystemService(ClipboardManager::class.java).primaryClip!!.getItemAt(0).text.toString()
    }

    private fun confirm(code: String) {
        compose.onNodeWithText("I saved it").assertIsNotEnabled()
        compose.onNodeWithText("Type its last 4 characters").performTextInput(code.takeLast(4).lowercase())
        compose.onNodeWithText("I saved it").assertIsEnabled().performClick()
    }

    private fun show(content: @Composable () -> Unit) = compose.setContent { LumoraTheme { content() } }

    @Test
    fun aNewBackupIsLockedWithAPasskeyOnlyAfterTheCodeIsTypedBack() {
        var added: BackupLocation? = null
        show { DriveLockDialog(DriveSetup(api, "owner@example.com", emptyList()), {}) { added = it } }
        click("Create passkey")
        waitFor("Write down your recovery code")
        val code = copied()
        assertTrue("nothing is made before the code is saved", drive.files.isEmpty())
        confirm(code)
        compose.waitUntil(20_000) { added != null }
        assertTrue(added!!.passkey)
        val header = DriveVault.find(api).single().header
        assertArrayEquals(added!!.key, DriveCrypto.openRecovery(header, code))
        assertArrayEquals(added!!.key, DriveCrypto.openPasskey(header, secrets.getValue("cred-0")))
    }

    @Test
    fun aNewPhoneOpensItWithThePasskeyOrTheCode() {
        val (header, key) = DriveCrypto.newVault()
        val code = DriveCrypto.recoveryCode()
        secrets["old"] = DriveCrypto.randomBytes(32)
        DriveCrypto.addPasskey(header, key, PasskeyMade("old", secrets.getValue("old")), DriveCrypto.randomBytes(32))
        DriveCrypto.addRecovery(header, key, code)
        DriveVault.create(api, header)
        val setup = DriveSetup(api, "owner@example.com", DriveVault.find(api))

        var added: BackupLocation? = null
        val round = mutableStateOf(0)
        show { androidx.compose.runtime.key(round.value) { DriveLockDialog(setup, {}) { added = it } } }
        click("Use passkey")
        compose.waitUntil(20_000) { added != null }
        assertArrayEquals(key, added!!.key)

        added = null
        secrets.clear() // the passkey is gone
        round.value = 1
        click("Use passkey")
        waitFor("not there")
        click("Use the recovery code")
        compose.onNodeWithText("Recovery code").performTextInput(code)
        click("Open backup")
        compose.waitUntil(20_000) { added != null }
        assertArrayEquals(key, added!!.key)
    }

    @Test
    fun aPassphraseBackupMovesToAPasskey() {
        val (header, key) = DriveCrypto.createVault("correct horse".toCharArray(), 2_000)
        val folder = DriveVault.create(api, header)
        val location = BackupLocation("drive-x", "Google Drive", "", key, emptyList(), auto = false,
            kind = BackupLocation.DRIVE, account = "owner@example.com", folderId = folder)
        BackupStore.put(context, location)
        var done = false
        show { PasskeySetupDialog(location, {}) { done = true } }
        click("Create passkey")
        waitFor("Write down your recovery code")
        val code = copied()
        assertTrue(!DriveCrypto.hasPasskey(DriveVault.find(api).single().header))
        confirm(code)
        compose.waitUntil(20_000) { done }
        assertTrue(BackupStore.locations(context).single().passkey)
        val saved: JSONObject = DriveVault.find(api).single().header
        assertArrayEquals(key, DriveCrypto.openRecovery(saved, code))
        assertArrayEquals(key, DriveCrypto.openVault(saved, "correct horse".toCharArray()))
    }

    @Test
    fun aPhoneThatCantDoItIsToldAndCanUseAPassphrase() {
        refuse = "This phone has no password manager that can save passkeys."
        var added: BackupLocation? = null
        show { DriveLockDialog(DriveSetup(api, "owner@example.com", emptyList()), {}) { added = it } }
        click("Create passkey")
        waitFor("This phone has no password manager that can save passkeys.")
        click("Use a passphrase instead")
        compose.onNodeWithText("Passphrase").performTextInput("correct horse")
        compose.onNodeWithText("Type it again").performTextInput("correct horse")
        click("Create backup")
        compose.waitUntil(60_000) { added != null }
        assertEquals(false, added!!.passkey)
    }
}
