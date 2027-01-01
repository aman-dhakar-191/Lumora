// Google's permission for Lumora to use its own files in Drive (scope drive.file: it can't see anything else there).
// Google knows Lumora by its package name and signing key, set up once in the Google Cloud project, so there is no
// secret in the app and nothing of the account is stored but its address.
package com.aman.lumora.backup

import android.accounts.Account
import android.content.Context
import android.os.SystemClock
import com.google.android.gms.auth.api.identity.AuthorizationRequest
import com.google.android.gms.auth.api.identity.AuthorizationResult
import com.google.android.gms.auth.api.identity.ClearTokenRequest
import com.google.android.gms.auth.api.identity.Identity
import com.google.android.gms.common.api.ApiException
import com.google.android.gms.common.api.CommonStatusCodes
import com.google.android.gms.common.api.Scope
import com.google.android.gms.tasks.Tasks
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

object DriveAuth {
    private const val SCOPE = "https://www.googleapis.com/auth/drive.file"
    private const val SETUP = "Google Drive isn't set up for Lumora yet. In Google Cloud project mynote-d76ff, check the " +
        "Android client for com.aman.lumora and that the Drive API is on."

    /** [account] asks for that account; empty lets Google ask or use the one allowed before. */
    fun request(account: String): AuthorizationRequest {
        val builder = AuthorizationRequest.builder().setRequestedScopes(listOf(Scope(SCOPE)))
        if (account.isNotBlank()) builder.setAccount(Account(account, "com.google"))
        return builder.build()
    }

    /** What went wrong, in words for the owner. */
    fun explain(error: Throwable): String = when {
        error is ApiException && error.statusCode == CommonStatusCodes.DEVELOPER_ERROR -> SETUP
        error is ApiException && error.statusCode == CommonStatusCodes.CANCELED -> "Google Drive wasn't connected."
        error is ApiException && error.statusCode == CommonStatusCodes.NETWORK_ERROR -> "No internet connection."
        else -> "Google Drive couldn't be connected (${error.message})"
    }

    /** The token in a finished authorization, or an error when Drive wasn't allowed. */
    fun tokenOf(result: AuthorizationResult): String {
        val token = result.accessToken
        // Google's consent screen lets each permission be unticked.
        if (token == null || result.grantedScopes.none { it == SCOPE }) {
            throw DriveSignInNeeded("Lumora wasn't allowed to use Google Drive.")
        }
        return token
    }

    /** Tokens without asking anything on screen. Call off the main thread. */
    fun tokens(context: Context, account: String): DriveTokens = object : DriveTokens {
        private val client = Identity.getAuthorizationClient(context.applicationContext)

        // Google's tokens last an hour; asking again every few minutes is plenty.
        private var kept: String? = null
        private var keptAt = 0L

        @Synchronized
        override fun token(): String {
            kept?.let { if (SystemClock.elapsedRealtime() - keptAt < 5 * 60_000) return it }
            val result = try {
                Tasks.await(client.authorize(request(account)), 60, TimeUnit.SECONDS)
            } catch (e: ExecutionException) {
                val cause = e.cause ?: e
                if (cause is ApiException && cause.statusCode == CommonStatusCodes.NETWORK_ERROR) {
                    throw LocationDown("No internet connection.")
                }
                throw DriveSignInNeeded(explain(cause))
            } catch (e: TimeoutException) {
                throw LocationDown("Google didn't answer.")
            }
            if (result.hasResolution()) throw DriveSignInNeeded()
            return tokenOf(result).also {
                kept = it
                keptAt = SystemClock.elapsedRealtime()
            }
        }

        @Synchronized
        override fun refused(token: String) {
            kept = null
            runCatching { Tasks.await(client.clearToken(ClearTokenRequest.builder().setToken(token).build()), 30, TimeUnit.SECONDS) }
        }
    }
}
