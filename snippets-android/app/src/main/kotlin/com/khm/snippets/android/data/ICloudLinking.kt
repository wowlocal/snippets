package com.khm.snippets.android.data

import kotlinx.coroutines.flow.StateFlow

/** Whether this device is linked with an iCloud library. */
sealed interface ICloudState {
    /** @param isSignedIn A sign-in is stored: only the link code is missing. */
    data class NotLinked(val isSignedIn: Boolean = false) : ICloudState

    /**
     * @param needsSignIn Apple has ended the sign-in. Everything else stays as it is.
     * @param hasVault The library's secure snippets can be opened here. False when there were none
     *   when this device was linked.
     */
    data class Linked(val needsSignIn: Boolean = false, val hasVault: Boolean = true) : ICloudState
}

/** Why a step of the iCloud setup failed (`docs/spec/05-icloud.md` §6.2, §7.6). [code] is closed and safe to log. */
sealed class ICloudError(val code: String) {
    data object SignInRequired : ICloudError("sign_in_required")

    /** The page came back with something that is not a sign-in, or Apple refused the one it gave. */
    data object SignInIncomplete : ICloudError("sign_in_incomplete")
    data object NoBrowser : ICloudError("no_browser")

    /** Another Apple Account than the one this device is linked to. */
    data object OtherAccount : ICloudError("other_account")

    /** Apple does not let this app read the account's data. */
    data object Blocked : ICloudError("icloud_blocked")

    /** Apple refuses the token built into the app. */
    data object AppToken : ICloudError("app_token")
    data object Offline : ICloudError("offline")
    data object LibraryMissing : ICloudError("library_missing")

    // The link code
    data object CodeInvalid : ICloudError("link_code_invalid")
    data object CodeIncorrect : ICloudError("link_code_incorrect")
    data object CodeMissing : ICloudError("link_code_missing")
    data object CodeExpired : ICloudError("link_code_expired")
    data object CodeTooNew : ICloudError("link_code_too_new")

    /** The Apple device uses another Apple Account than this device signed in with. */
    data object CodeOtherAccount : ICloudError("link_code_other_account")

    /** Not a failure: the secure snippets here were never synced and can move under the library's key, if the user agrees. */
    data class VaultMoveRequired(val secureCount: Int) : ICloudError("vault_move_required")
    data object KeyMismatch : ICloudError("key_mismatch")
    data class DifferentVault(val secureCount: Int) : ICloudError("different_vault")
    data class VaultSetupRequired(val secureCount: Int) : ICloudError("vault_setup_required")
    data object SaveFailed : ICloudError("save_failed")

    /** The user dismissed the prompt. Silent. */
    data object Cancelled : ICloudError("cancelled")
}

/** The steps of [ICloudLinking.link], in order. */
enum class ICloudLinkStep { CheckingCode, ReadingLibrary, SavingKeys }

/**
 * Linking this device with the library Snippets keeps in the user's iCloud: Apple's web sign-in,
 * then the keys from an Apple device through a code that is typed once. Exists only in builds
 * with an Apple API token.
 *
 * Main-safe. Which provider syncs is [SyncController]'s matter.
 */
interface ICloudLinking {
    val state: StateFlow<ICloudState>

    /** Reads what is stored. Asks nobody. */
    suspend fun refresh()

    /** The address of Apple's sign-in page, for a browser. */
    suspend fun signInPage(): Outcome<String, ICloudError>

    /**
     * Finishes the sign-in with the address Apple's page returned to. Nothing is stored before
     * Apple has accepted it, and never another account than the linked one.
     */
    suspend fun finishSignIn(callbackAddress: String): Outcome<Unit, ICloudError>

    /** Whether the signed-in account has a Snippets library. */
    suspend fun findLibrary(): Outcome<Unit, ICloudError>

    /**
     * Takes over the library's keys with the code an Apple device is showing. Every step replaces
     * its own result, so an interrupted link is simply done again with a new code.
     *
     * @param movesVault The user agreed to [ICloudError.VaultMoveRequired].
     */
    suspend fun link(code: String, movesVault: Boolean, onStep: (ICloudLinkStep) -> Unit): Outcome<Unit, ICloudError>

    /** Forgets the sign-in and the library key. With sync off or elsewhere only. */
    suspend fun unlink(): Outcome<Unit, ICloudError>
}
