// The passkey that unlocks a Drive backup. A passkey can hand an app 32 secret bytes that are the same every time
// (WebAuthn's "prf" extension); they wrap the backup's key, so there is nothing to remember. The passkey lives in
// the owner's password manager and belongs to lumora.noctan.dev, which names Lumora in /.well-known/assetlinks.json.
package com.aman.lumora.backup

import android.app.Activity
import android.os.Build
import androidx.credentials.CreatePublicKeyCredentialRequest
import androidx.credentials.CreatePublicKeyCredentialResponse
import androidx.credentials.CredentialManager
import androidx.credentials.GetCredentialRequest
import androidx.credentials.GetPublicKeyCredentialOption
import androidx.credentials.PublicKeyCredential
import androidx.credentials.exceptions.CreateCredentialCancellationException
import androidx.credentials.exceptions.CreateCredentialException
import androidx.credentials.exceptions.CreateCredentialProviderConfigurationException
import androidx.credentials.exceptions.CreateCredentialUnsupportedException
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.GetCredentialException
import androidx.credentials.exceptions.GetCredentialProviderConfigurationException
import androidx.credentials.exceptions.GetCredentialUnsupportedException
import androidx.credentials.exceptions.NoCredentialException
import androidx.credentials.exceptions.domerrors.SecurityError
import androidx.credentials.exceptions.publickeycredential.CreatePublicKeyCredentialDomException
import androidx.credentials.exceptions.publickeycredential.GetPublicKeyCredentialDomException
import org.json.JSONArray
import org.json.JSONObject
import java.util.Base64

const val PASSKEY_SITE = "lumora.noctan.dev"

class PasskeyProblem(message: String) : Exception(message)

class PasskeyMade(val credentialId: String, val secret: ByteArray)

/** The requests and answers in WebAuthn's JSON form. Pure JVM, so it is unit tested. */
object PasskeyJson {
    private fun encode(bytes: ByteArray) = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)

    private fun prf(salt: ByteArray) = JSONObject().put("prf", JSONObject().put("eval", JSONObject().put("first", encode(salt))))

    fun create(user: ByteArray, name: String, salt: ByteArray, challenge: ByteArray): String = JSONObject()
        .put("challenge", encode(challenge))
        .put("rp", JSONObject().put("id", PASSKEY_SITE).put("name", "Lumora"))
        .put("user", JSONObject().put("id", encode(user)).put("name", name).put("displayName", name))
        .put("pubKeyCredParams", JSONArray().put(JSONObject().put("type", "public-key").put("alg", -7))
            .put(JSONObject().put("type", "public-key").put("alg", -257)))
        .put("authenticatorSelection", JSONObject().put("residentKey", "required").put("requireResidentKey", true)
            .put("userVerification", "required"))
        .put("attestation", "none")
        .put("extensions", prf(salt))
        .toString()

    fun use(credentialId: String, salt: ByteArray, challenge: ByteArray): String = JSONObject()
        .put("challenge", encode(challenge))
        .put("rpId", PASSKEY_SITE)
        .put("allowCredentials", JSONArray().put(JSONObject().put("type", "public-key").put("id", credentialId)))
        .put("userVerification", "required")
        .put("extensions", prf(salt))
        .toString()

    fun credentialId(answer: String): String = JSONObject(answer).getString("id")

    private fun results(answer: String) = JSONObject(answer).optJSONObject("clientExtensionResults")?.optJSONObject("prf")

    /** The passkey's secret in an answer, or null when it gave none. */
    fun secret(answer: String): ByteArray? = results(answer)?.optJSONObject("results")?.optString("first")
        ?.takeIf { it.isNotEmpty() }?.let { runCatching { Base64.getUrlDecoder().decode(it.trimEnd('=')) }.getOrNull() }
        ?.takeIf { it.size >= 32 }

    /** False when a new passkey says outright that it can't give a secret. */
    fun canGiveSecret(created: String): Boolean = results(created)?.optBoolean("enabled", false) == true
}

interface Passkeys {
    /** Makes a passkey for [name] and returns it with its secret for [salt]. */
    suspend fun create(activity: Activity, name: String, salt: ByteArray): PasskeyMade

    /** The secret for [salt] of the passkey [credentialId], after the owner confirms. */
    suspend fun use(activity: Activity, credentialId: String, salt: ByteArray): ByteArray
}

object BackupPasskeys {
    /** A test puts pretend passkeys here. */
    @Volatile var provider: Passkeys = DevicePasskeys

    /** Android's passkeys start at Android 9. */
    val supported: Boolean get() = Build.VERSION.SDK_INT >= 28
}

private const val NO_SECRET = "Your password manager can't unlock a backup with a passkey. Use a passphrase, or pick " +
    "Google Password Manager and try again."
private const val NOT_LINKED = "Lumora's passkey link on $PASSKEY_SITE isn't set up yet."
private const val NO_MANAGER = "This phone has no password manager that can save passkeys."
private const val NOT_THERE = "That passkey isn't in this phone's password manager. Use the recovery code."

object DevicePasskeys : Passkeys {
    override suspend fun create(activity: Activity, name: String, salt: ByteArray): PasskeyMade {
        val request = CreatePublicKeyCredentialRequest(
            PasskeyJson.create(DriveCrypto.randomBytes(32), name, salt, DriveCrypto.randomBytes(32)))
        val answer = try {
            (CredentialManager.create(activity).createCredential(activity, request) as CreatePublicKeyCredentialResponse)
                .registrationResponseJson
        } catch (e: CreateCredentialException) {
            throw PasskeyProblem(explain(e))
        }
        val id = PasskeyJson.credentialId(answer)
        PasskeyJson.secret(answer)?.let { return PasskeyMade(id, it) }
        // Some password managers give the secret only when the passkey is used.
        if (!PasskeyJson.canGiveSecret(answer)) throw PasskeyProblem(NO_SECRET)
        return PasskeyMade(id, use(activity, id, salt))
    }

    override suspend fun use(activity: Activity, credentialId: String, salt: ByteArray): ByteArray {
        val request = GetCredentialRequest(listOf(
            GetPublicKeyCredentialOption(PasskeyJson.use(credentialId, salt, DriveCrypto.randomBytes(32)))))
        val answer = try {
            (CredentialManager.create(activity).getCredential(activity, request).credential as? PublicKeyCredential)
                ?.authenticationResponseJson ?: throw PasskeyProblem(NOT_THERE)
        } catch (e: GetCredentialException) {
            throw PasskeyProblem(explain(e))
        }
        return PasskeyJson.secret(answer) ?: throw PasskeyProblem(NO_SECRET)
    }

    private fun explain(e: CreateCredentialException): String = when {
        e is CreateCredentialCancellationException -> "No passkey was made."
        e is CreateCredentialProviderConfigurationException || e is CreateCredentialUnsupportedException -> NO_MANAGER
        e is CreatePublicKeyCredentialDomException && e.domError is SecurityError -> NOT_LINKED
        "RP ID cannot be validated" in e.errorMessage?.toString().orEmpty() -> NOT_LINKED
        else -> "The passkey couldn't be made (${e.errorMessage ?: e.type})."
    }

    private fun explain(e: GetCredentialException): String = when {
        e is GetCredentialCancellationException -> "The passkey wasn't used."
        e is NoCredentialException -> NOT_THERE
        e is GetCredentialProviderConfigurationException || e is GetCredentialUnsupportedException -> NO_MANAGER
        e is GetPublicKeyCredentialDomException && e.domError is SecurityError -> NOT_LINKED
        "RP ID cannot be validated" in e.errorMessage?.toString().orEmpty() -> NOT_LINKED
        else -> "The passkey couldn't be used (${e.errorMessage ?: e.type})."
    }
}
