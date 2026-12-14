package com.hazia.amicorum.lock

import android.app.Activity
import android.content.Context
import android.hardware.biometrics.BiometricManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import com.hazia.amicorum.data.logError
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** Asks for the owner's fingerprint or screen lock. */
interface Authenticator {
    /** False while the phone has no screen lock: then the app lock cannot be on. */
    fun available(): Boolean

    /** [done] gets true once the owner is confirmed, false when they cancel or it fails for good. */
    fun authenticate(activity: Activity, done: (Boolean) -> Unit)
}

/**
 * Android's own prompt, a fingerprint or the phone's PIN, pattern or password (API 30+, no
 * library). A success counts only once a Keystore key that needs that very prompt has been
 * used: the callback alone could be faked inside the app's process, the key's use cannot.
 */
class SystemAuthenticator(private val context: Context) : Authenticator {
    override fun available(): Boolean =
        context.getSystemService(BiometricManager::class.java)?.canAuthenticate(ALLOWED) == BiometricManager.BIOMETRIC_SUCCESS

    override fun authenticate(activity: Activity, done: (Boolean) -> Unit) {
        val cipher: Cipher
        val prompt: BiometricPrompt
        try {
            cipher = gateCipher()
            prompt = BiometricPrompt.Builder(activity)
                .setTitle(PROMPT_TITLE)
                .setAllowedAuthenticators(ALLOWED)
                .setConfirmationRequired(false)
                .build()
        } catch (e: Exception) {
            logError("app lock: no gate key or prompt", e)
            done(false)
            return
        }
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                // The key refuses this unless the prompt just succeeded in the secure hardware.
                val proved = try {
                    result.cryptoObject?.cipher?.doFinal(CHALLENGE) != null
                } catch (e: Exception) {
                    logError("app lock: the gate key was refused", e)
                    false
                }
                done(proved)
            }

            // A finger not recognised keeps the prompt open; only an error ends it.
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = done(false)
        }
        // A prompt that cannot be shown leaves the lock screen and its button, not a crash at
        // every start (the lock asks as soon as the app comes back).
        try {
            prompt.authenticate(BiometricPrompt.CryptoObject(cipher), CancellationSignal(), activity.mainExecutor, callback)
        } catch (e: Exception) {
            logError("app lock: the prompt could not be shown", e)
            done(false)
        }
    }

    /**
     * A cipher on the gate key, ready to be unlocked by the prompt. A change to the phone's
     * screen lock may retire the key; it is made again, since it guards nothing stored.
     */
    private fun gateCipher(): Cipher {
        val cipher = Cipher.getInstance(TRANSFORMATION)
        try {
            cipher.init(Cipher.ENCRYPT_MODE, gateKey())
        } catch (e: KeyPermanentlyInvalidatedException) {
            KeyStore.getInstance(STORE).apply { load(null) }.deleteEntry(ALIAS)
            cipher.init(Cipher.ENCRYPT_MODE, gateKey())
        }
        return cipher
    }

    private fun gateKey(): SecretKey {
        val store = KeyStore.getInstance(STORE).apply { load(null) }
        (store.getKey(ALIAS, null) as? SecretKey)?.let { return it }
        val spec = KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setUserAuthenticationRequired(true)
            // 0: every use needs its own prompt, by either of the ways the prompt allows.
            .setUserAuthenticationParameters(0, KeyProperties.AUTH_BIOMETRIC_STRONG or KeyProperties.AUTH_DEVICE_CREDENTIAL)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE).apply { init(spec) }.generateKey()
    }

    private companion object {
        const val ALLOWED = BIOMETRIC_STRONG or DEVICE_CREDENTIAL
        const val STORE = "AndroidKeyStore"
        const val ALIAS = "amicorum_app_lock_gate"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        val CHALLENGE = "amicorum app lock".toByteArray()
    }
}

const val PROMPT_TITLE = "Unlock Amicorum"
