package com.hazia.amicorum.lock

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal

/** Asks for the owner's fingerprint or screen lock. */
interface Authenticator {
    /** False while the phone has no screen lock: then the app lock cannot be on. */
    fun available(): Boolean

    /** [done] gets true once the owner is confirmed, false when they cancel or it fails for good. */
    fun authenticate(activity: Activity, done: (Boolean) -> Unit)
}

/**
 * Android's own prompt, a fingerprint or the phone's PIN, pattern or password (API 30+, no
 * library). It guards the screens only, so no key is tied to it.
 */
class SystemAuthenticator(private val context: Context) : Authenticator {
    override fun available(): Boolean =
        context.getSystemService(BiometricManager::class.java)?.canAuthenticate(ALLOWED) == BiometricManager.BIOMETRIC_SUCCESS

    override fun authenticate(activity: Activity, done: (Boolean) -> Unit) {
        val prompt = BiometricPrompt.Builder(activity)
            .setTitle(PROMPT_TITLE)
            .setAllowedAuthenticators(ALLOWED)
            .setConfirmationRequired(false)
            .build()
        prompt.authenticate(CancellationSignal(), activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = done(true)
            // A finger not recognised keeps the prompt open; only an error ends it.
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done(false)
        })
    }

    private companion object {
        const val ALLOWED = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
    }
}

const val PROMPT_TITLE = "Unlock Amicorum"
