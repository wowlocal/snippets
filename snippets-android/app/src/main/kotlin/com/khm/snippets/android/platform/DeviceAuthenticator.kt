package com.khm.snippets.android.platform

/**
 * Why the device owner is asked to authenticate (screens-secure.md §2). The prompt's title and
 * subtitle come from [authPromptText]; names are display names.
 */
sealed interface AuthReason {
    data class CopySnippet(val name: String) : AuthReason
    data class InsertSnippet(val name: String) : AuthReason
    data class RevealSnippet(val name: String) : AuthReason
    data object MakeSecure : AuthReason
    data object MakeOrdinary : AuthReason
    data object CreateRecoveryKey : AuthReason
    data object ExportBackup : AuthReason
    data object ImportBackup : AuthReason
    data object GitCreateRecoveryCode : AuthReason
    data object GitNewRecoveryCode : AuthReason
    data object GitReplaceKeys : AuthReason
    data object GitMoveSecureSnippets : AuthReason

    /** @param code What the user has compared with the other device. */
    data class CloudApproveDevice(val code: String) : AuthReason
    data class CloudSignInDevice(val code: String) : AuthReason
    data object CloudShowAccountKey : AuthReason
    data object CloudRevealKit : AuthReason
    data object CloudReplaceKit : AuthReason

    /** An action a provider has already phrased as a prompt title. */
    data class Other(val title: String) : AuthReason

    /** Copy and reveal skip the explicit confirmation step; everything else requires it. */
    val requiresConfirmation: Boolean
        get() = this !is CopySnippet && this !is RevealSnippet
}

/** How a prompt ended. */
sealed interface AuthResult {
    data object Success : AuthResult

    /** The user dismissed the prompt: silent everywhere. */
    data object Cancelled : AuthResult

    /** Lockout, timeout or unavailable hardware, with the system's own message. */
    data class Blocked(val systemMessage: String, val cause: AuthBlock = AuthBlock.Unavailable) : AuthResult

    /** The device has no screen lock, so there is nothing to authenticate with. */
    data object NoScreenLock : AuthResult

    /** The attempt was not approved. */
    data object NotApproved : AuthResult
}

/** Why the system refused to authenticate anybody now. */
enum class AuthBlock {
    /** Too many failed attempts: for a while, or until the screen lock is used. */
    Lockout,
    Timeout,

    /** The hardware is missing, busy or not trusted at the moment. */
    Unavailable,
}

/**
 * Proves the device owner is present: fingerprint, face or screen lock through the system
 * prompt. The app never draws authentication UI and never prompts without a user action.
 *
 * Contract: every call shows a fresh prompt; it suspends until the user answers; cancelling the
 * calling coroutine dismisses the prompt (on API 28-29 not its screen-lock step, whose answer then
 * has no effect); prompts are never stacked.
 */
interface DeviceAuthenticator {
    /** False when the device has no screen lock (`KeyguardManager.isDeviceSecure`). */
    val isDeviceSecure: Boolean

    /**
     * A prompt is up that covers the app with an activity of its own, as the screen-lock step of
     * API 28-29 does. Our activity is then stopped although the user has not left.
     */
    val isPromptAnActivity: Boolean get() = false

    suspend fun authenticate(reason: AuthReason): AuthResult
}
