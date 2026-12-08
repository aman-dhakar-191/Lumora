package com.aman.lumora

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * Private Space unlocks with the phone's own screen lock: fingerprint, face, PIN, pattern or
 * password, whatever the owner has set up. Lumora keeps no PIN of its own, so retry limits and
 * lockouts are the system's.
 *
 * The encryption key is deliberately NOT bound to user authentication. A bound Keystore key is
 * destroyed when the screen lock is removed or biometrics change, which would make every
 * encrypted photo unreadable. The screen lock gates the app; the Keystore key protects the files.
 */
object PrivateSpaceLock {
    /** Weak biometrics are allowed so face unlock works on phones where it is Class 2. */
    const val AUTHENTICATORS = BiometricManager.Authenticators.BIOMETRIC_WEAK or
        BiometricManager.Authenticators.DEVICE_CREDENTIAL

    enum class Availability { Ready, NoScreenLock, Unavailable }

    fun availability(context: Context): Availability =
        when (BiometricManager.from(context).canAuthenticate(AUTHENTICATORS)) {
            BiometricManager.BIOMETRIC_SUCCESS -> Availability.Ready
            BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED -> Availability.NoScreenLock
            else -> Availability.Unavailable
        }

    fun authenticate(
        activity: FragmentActivity,
        onSuccess: () -> Unit,
        onError: (String?) -> Unit
    ) {
        val prompt = BiometricPrompt(activity, ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = onSuccess()
                override fun onAuthenticationError(code: Int, message: CharSequence) {
                    val cancelled = code == BiometricPrompt.ERROR_USER_CANCELED ||
                        code == BiometricPrompt.ERROR_NEGATIVE_BUTTON || code == BiometricPrompt.ERROR_CANCELED
                    onError(if (cancelled) null else message.toString())
                }
            })
        prompt.authenticate(BiometricPrompt.PromptInfo.Builder()
            .setTitle("Unlock Lumora")
            .setSubtitle("Use your screen lock")
            .setAllowedAuthenticators(AUTHENTICATORS)
            .setConfirmationRequired(false)
            .build())
    }

    /** Removes the old Lumora PIN verifier from earlier versions; it is no longer used. */
    fun forgetLegacyPin(context: Context) {
        context.getSharedPreferences("private_space_security", Context.MODE_PRIVATE).edit().clear().apply()
    }
}

/**
 * Wraps per-file keys with a non-exportable AES-256-GCM key in the Android Keystore.
 * The Keystore key only ever touches 32-byte data keys and small metadata, never media.
 */
class KeystoreKeyWrapper(private val alias: String = "com.aman.lumora.private-space.wrap.v2") : KeyWrapper {
    override fun wrap(plain: ByteArray): ByteArray {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val iv = cipher.iv
        require(iv.size == 12) { "Unexpected IV size" }
        return iv + cipher.doFinal(plain)
    }

    override fun unwrap(wrapped: ByteArray): ByteArray {
        require(wrapped.size > 12 + 16) { "Wrapped key is truncated" }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(128, wrapped, 0, 12))
        return cipher.doFinal(wrapped, 12, wrapped.size - 12)
    }

    @Synchronized
    private fun key(): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (store.getKey(alias, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setKeySize(256)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true)
            .build())
        return generator.generateKey()
    }

    companion object {
        /** One shared wrapper for the app, so Keystore lookups are not repeated per screen. */
        val shared by lazy { KeystoreKeyWrapper() }
    }
}
