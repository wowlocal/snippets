package com.khm.snippets.android.platform

import android.app.KeyguardManager
import android.content.Context
import android.os.Build
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_STRONG
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.fragment.app.FragmentActivity
import com.khm.snippets.android.platform.security.AuthenticationBinding
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * The authenticators a prompt accepts (screens-secure.md §2).
 *
 * API 30+: a class 3 biometric or the screen lock, exactly what the vault's Keystore key accepts
 * ([AuthenticationBinding.Keystore]). API 28-29 cannot combine `BIOMETRIC_STRONG` with
 * `DEVICE_CREDENTIAL`; there it is any biometric or the screen lock, and the vault key is not
 * bound to the prompt ([AuthenticationBinding.AppGate]). The combination with the screen lock
 * also means that the prompt has no negative button: the system supplies its own fallback.
 */
fun allowedAuthenticators(sdkInt: Int): Int =
    if (AuthenticationBinding.forSdk(sdkInt) == AuthenticationBinding.Keystore) {
        BIOMETRIC_STRONG or DEVICE_CREDENTIAL
    } else {
        BIOMETRIC_WEAK or DEVICE_CREDENTIAL
    }

/** What an error code of `BiometricPrompt` means to the app. A dismissal is never an error (D15). */
fun authResultOf(errorCode: Int, systemMessage: String): AuthResult = when (errorCode) {
    BiometricPrompt.ERROR_USER_CANCELED,
    BiometricPrompt.ERROR_NEGATIVE_BUTTON,
    BiometricPrompt.ERROR_CANCELED,
    -> AuthResult.Cancelled
    BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL -> AuthResult.NoScreenLock
    BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT -> AuthResult.Blocked(systemMessage, AuthBlock.Lockout)
    BiometricPrompt.ERROR_TIMEOUT -> AuthResult.Blocked(systemMessage, AuthBlock.Timeout)
    else -> AuthResult.Blocked(systemMessage, AuthBlock.Unavailable)
}

/**
 * [DeviceAuthenticator] on `BiometricPrompt`, attached to whichever activity is resumed. The
 * prompt outlives a rotation: `androidx.biometric` keeps the callback with the activity's
 * ViewModels, and the callback here holds nothing but the waiting coroutine.
 *
 * Without a resumed activity (the user left between the tap and the prompt) the answer is
 * [AuthResult.Cancelled].
 */
class BiometricDeviceAuthenticator(
    context: Context,
    private val host: ResumedActivity,
    private val main: CoroutineDispatcher = Dispatchers.Main.immediate,
) : DeviceAuthenticator {
    private val appContext = context.applicationContext
    private val keyguard = appContext.getSystemService(KeyguardManager::class.java)
    private val onePrompt = Mutex()

    @Volatile
    private var isPrompting = false

    override val isPromptAnActivity: Boolean get() = isPrompting && Build.VERSION.SDK_INT < Build.VERSION_CODES.R

    override val isDeviceSecure: Boolean get() = keyguard.isDeviceSecure

    override suspend fun authenticate(reason: AuthReason): AuthResult = onePrompt.withLock {
        withContext(main) {
            if (!isDeviceSecure) return@withContext AuthResult.NoScreenLock
            val activity = withTimeoutOrNull(RESUME_TIMEOUT_MILLIS) { host.current.filterNotNull().first() }
            // `BiometricPrompt` drops the request, without a callback, once state is saved.
            if (activity == null || activity.supportFragmentManager.isStateSaved) return@withContext AuthResult.Cancelled
            isPrompting = true
            try {
                prompt(activity, reason)
            } finally {
                isPrompting = false
            }
        }
    }

    private suspend fun prompt(activity: FragmentActivity, reason: AuthReason): AuthResult = suspendCancellableCoroutine { waiting ->
        val callback = object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) = finish(AuthResult.Success)

            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) = finish(authResultOf(errorCode, errString.toString()))

            // `onAuthenticationFailed` is one rejected attempt; the prompt stays and says so itself.

            private fun finish(result: AuthResult) {
                if (waiting.isActive) waiting.resume(result)
            }
        }
        val prompt = BiometricPrompt(activity, activity.mainExecutor, callback)
        waiting.invokeOnCancellation { appContext.mainExecutor.execute { prompt.cancelAuthentication() } }
        val text = authPromptText(reason)
        val title = if (text.name == null) appContext.getString(text.title) else appContext.getString(text.title, text.name)
        val info = BiometricPrompt.PromptInfo.Builder()
            .setTitle(title)
            .setSubtitle(text.subtitle?.let { if (text.code == null) appContext.getString(it) else appContext.getString(it, text.code) })
            .setConfirmationRequired(reason.requiresConfirmation)
            .setAllowedAuthenticators(allowedAuthenticators(Build.VERSION.SDK_INT))
            .build()
        prompt.authenticate(info)
    }

    private companion object {
        /** A tap on a resuming window is rare; an activity that never resumes must not hang the action. */
        const val RESUME_TIMEOUT_MILLIS = 1_500L
    }
}
