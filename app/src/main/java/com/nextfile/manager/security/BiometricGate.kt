package com.nextfile.manager.security

import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import kotlinx.coroutines.suspendCancellableCoroutine
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Outcome of one lock prompt. Three states, because the caller has to react
 * differently to each: unlocking is a state change, aborting is a normal answer
 * that must stay silent, and failing has to be shown to the user.
 */
sealed interface Unlock {
    /** The user proved it is them. */
    data object Granted : Unlock

    /** The user dismissed the sheet, or pressed the negative button. */
    data object Aborted : Unlock

    /** The device refused to even try (no sensor, hardware busy, lockout…). */
    data class Failed(val code: Int, val why: CharSequence) : Unlock
}

/**
 * Biometric prompt, written as a suspending call rather than a callback.
 *
 * Why suspension: the prompt is a one-shot event whose result the caller needs
 * *in sequence* with the rest of its logic (flip a switch, drop a lock screen).
 * Expressing it as `val r = prompt(...)` keeps that logic in one block instead
 * of splitting it across three lambdas, and it makes cancellation natural — if
 * the surrounding coroutine dies, the system sheet is dismissed with it.
 *
 * Two rules keep the lock from becoming a trap:
 *
 *  - On Android 11+ the prompt accepts **biometric OR the device credential**, so
 *    a phone whose sensor stopped working can still be unlocked with the PIN it
 *    already has.
 *  - [available] is checked before prompting; a device with nothing enrolled
 *    answers `false` instead of throwing `ERROR_NO_BIOMETRICS` at the user.
 */
object BiometricGate {

    private val ABORT_CODES = intArrayOf(
        BiometricPrompt.ERROR_CANCELED,
        BiometricPrompt.ERROR_USER_CANCELED,
        BiometricPrompt.ERROR_NEGATIVE_BUTTON,
    )

    private fun authenticators(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            BiometricManager.Authenticators.BIOMETRIC_STRONG or
                BiometricManager.Authenticators.DEVICE_CREDENTIAL
        } else {
            BiometricManager.Authenticators.BIOMETRIC_WEAK
        }

    /** Whether this device can actually show a prompt right now. */
    fun available(context: Context): Boolean = try {
        BiometricManager.from(context).canAuthenticate(authenticators()) ==
            BiometricManager.BIOMETRIC_SUCCESS
    } catch (_: Throwable) {
        false
    }

    /**
     * Shows the system prompt and suspends until the user answers.
     *
     * Only the first terminal callback wins: the framework occasionally reports
     * an error on a prompt that already succeeded, and resuming a continuation
     * twice would crash.
     */
    suspend fun prompt(
        activity: FragmentActivity,
        title: CharSequence,
        subtitle: CharSequence? = null,
        negativeText: CharSequence? = null,
    ): Unlock = suspendCancellableCoroutine { cont ->
        val settled = AtomicBoolean(false)
        fun conclude(outcome: Unlock) {
            if (settled.compareAndSet(false, true) && cont.isActive) cont.resume(outcome)
        }

        val sheet = BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                    conclude(Unlock.Granted)
                }

                override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                    conclude(
                        if (errorCode in ABORT_CODES) Unlock.Aborted
                        else Unlock.Failed(errorCode, errString)
                    )
                }

                // A single wrong scan is not terminal — the system sheet stays
                // open and invites another try, so nothing is reported here.
                override fun onAuthenticationFailed() = Unit
            },
        )

        val allowed = authenticators()
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setAllowedAuthenticators(allowed)
            .apply {
                if (subtitle != null) setSubtitle(subtitle)
                // A negative button and DEVICE_CREDENTIAL are mutually
                // exclusive: the credential path draws its own "use PIN" entry,
                // and the API rejects a button added next to it.
                val credential = allowed and BiometricManager.Authenticators.DEVICE_CREDENTIAL != 0
                if (!credential && negativeText != null) setNegativeButtonText(negativeText)
            }
            .build()

        cont.invokeOnCancellation { sheet.cancelAuthentication() }
        try {
            sheet.authenticate(info)
        } catch (e: Throwable) {
            conclude(Unlock.Failed(BiometricPrompt.ERROR_UNABLE_TO_PROCESS, e.message ?: ""))
        }
    }
}

/** Nearest hosting activity, for call sites that only hold a Context. */
fun Context.findFragmentActivity(): FragmentActivity? {
    var current: Context? = this
    while (current is android.content.ContextWrapper) {
        if (current is FragmentActivity) return current
        current = current.baseContext
    }
    return null
}
