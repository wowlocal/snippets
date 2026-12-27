package com.khm.snippets.core.cloud

import com.khm.snippets.core.vault.VaultAuthenticationResult

/**
 * What can go wrong with the account and its library, as closed codes for the app to phrase
 * (`docs/design/screens-cloud.md` §12). None of them means that a snippet was changed.
 */
enum class CloudProblem(val code: String) {
    // Signing in
    /** Not of the form of an account key. Nothing was sent. */
    ACCOUNT_KEY_MALFORMED("account_key_malformed"),
    ACCOUNT_KEY_NOT_ACCEPTED("invalid_account_key"),
    RATE_LIMITED("rate_limited"),
    CANCELLED("authorization_cancelled"),

    /** Nobody is signed in, or the sign-in has ended. */
    SIGN_IN_REQUIRED("sign_in_required"),
    DEVICE_SIGN_IN_UNAVAILABLE("device_sign_in_unavailable"),
    DEVICE_SIGN_IN_EXPIRED("device_sign_in_expired"),
    DEVICE_SIGN_IN_REJECTED("device_sign_in_rejected"),
    DEVICE_SIGN_IN_WRONG_SERVER("device_sign_in_wrong_server"),
    DEVICE_SIGN_IN_LIBRARY_MISSING("device_sign_in_library_missing"),

    /** The account cannot write to the library whose setup is to go on. */
    RESUME_ACCOUNT_MISMATCH("resume_account_mismatch"),

    /** An abandoned sign-in could not be revoked yet; signing out has not finished either. */
    CLEANUP_REQUIRED("credential_cleanup_required"),

    // The library
    LIBRARY_SELECTION_REQUIRED("space_selection_required"),
    READ_ONLY_LIBRARY("read_only_library"),

    /** The membership or the data set is another one than when this device signed in. */
    SCOPE_REVIEW_REQUIRED("scope_review_required"),

    /** The setup has to be finished first. */
    SETUP_INCOMPLETE("post_authorization_incomplete"),
    LIBRARY_KEY_REQUIRED("library_key_required"),

    /** This device may have the only key of a library it used before ([CloudAccountState.unfinishedLibraries]). */
    LIBRARY_UNFINISHED("library_setup_unfinished"),

    // Pairing and recovery
    PAIRING_EXPIRED("pairing_expired"),

    /** Not an invitation, one for another library, or one that no longer exists. */
    PAIRING_MISSING("pairing_missing"),

    /** A kit or an envelope that does not open this library. */
    KEY_NOT_VERIFIED("secure_setup_failed"),
    KIT_NOT_SAVED("recovery_kit_not_saved"),
    KIT_CHANGED("recovery_kit_changed"),
    KIT_UNCONFIRMED("recovery_status_unconfirmed"),

    /** The final characters are not those of the kit. */
    KIT_CHECK_MISMATCH("recovery_check_mismatch"),
    OWNER_NOT_CONFIRMED("owner_not_confirmed"),

    // The server and this device
    /** No complete answer. */
    UNAVAILABLE("dependency_unavailable"),

    /** It does not offer what this app needs to sign in safely. No credential was sent. */
    SERVER_INSECURE("server_auth_insecure"),
    INVALID_ANSWER("invalid_response"),

    /** By the server's own answer this device's clock is wrong, and what has to be dated cannot be trusted. Nothing was sent. */
    CLOCK_WRONG("device_clock_wrong"),
    REFUSED("service_refused"),

    /** The saved sign-in can never be read again. [CloudAccount.resetUnreadable] is the way out. */
    CREDENTIALS_UNREADABLE("credentials_unreadable"),

    /** The secret storage did not answer. */
    STORAGE_UNAVAILABLE("secure_storage_unavailable"),
}

/**
 * An operation of [CloudAccount] did not succeed. What it had begun is remembered where it matters,
 * and calling it again goes on from there.
 */
class CloudAccountFailure(
    val problem: CloudProblem,
    /** With [CloudProblem.RATE_LIMITED]. */
    val retryAfterSeconds: Int? = null,
    /** With [CloudProblem.OWNER_NOT_CONFIRMED]. */
    val authentication: VaultAuthenticationResult? = null,
    /**
     * With a refusal to sign out: the server has said that this account's library is not there for
     * it any more. Trying again cannot help; [CloudAccount.signOut] with `acceptsLoss` can.
     */
    val isLibraryGone: Boolean = false,
    /**
     * With such a refusal as well: the server has answered `forbidden`. It refuses this account, for
     * a while or for good, and does not say which. That the library is gone is not known, and
     * neither is when to try again, so the user may leave as when it is gone.
     */
    val isAccountRefused: Boolean = false,
    /** Closed as well: a [CloudFailure], for whoever looks for the place. */
    cause: Throwable? = null,
) : Exception(problem.code, cause)

internal fun fail(problem: CloudProblem): Nothing = throw CloudAccountFailure(problem)

/** The same failure for the user. What the server refuses in one place only is handled there. */
internal fun CloudFailure.toAccountFailure(): CloudAccountFailure = when (this) {
    is CloudFailure.Unreachable -> CloudAccountFailure(CloudProblem.UNAVAILABLE, cause = this)
    is CloudFailure.InvalidAnswer -> CloudAccountFailure(CloudProblem.INVALID_ANSWER, cause = this)
    is CloudFailure.RateLimited -> CloudAccountFailure(CloudProblem.RATE_LIMITED, retryAfterSeconds, cause = this)
    is CloudFailure.SignInRequired -> CloudAccountFailure(CloudProblem.SIGN_IN_REQUIRED, cause = this)
    is CloudFailure.Refused -> CloudAccountFailure(
        when (code) {
            CloudFailure.Code.INVALID_ACCOUNT_KEY -> CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED
            CloudFailure.Code.AUTHENTICATION_REQUIRED, CloudFailure.Code.REAUTHENTICATION_REQUIRED -> CloudProblem.SIGN_IN_REQUIRED
            CloudFailure.Code.PAIRING_EXPIRED -> CloudProblem.PAIRING_EXPIRED
            CloudFailure.Code.DATASET_RESET, CloudFailure.Code.SERVER_IDENTITY_CHANGED -> CloudProblem.SCOPE_REVIEW_REQUIRED
            else -> CloudProblem.REFUSED
        },
        cause = this,
    )
}
