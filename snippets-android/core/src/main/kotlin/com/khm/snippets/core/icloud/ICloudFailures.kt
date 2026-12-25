package com.khm.snippets.core.icloud

import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure

/**
 * The closed codes the engine and the status line know for this provider
 * (`docs/spec/05-icloud.md` §4.4, §5.5, §6.2). The app phrases them.
 */
object ICloudFailureCode {
    /** Apple refuses the token built into the app: update Snippets. */
    const val APP_TOKEN = "icloud_app_token"

    /** Nobody is signed in, or the sign-in ended. */
    const val SIGN_IN = "icloud_sign_in"

    /** Apple refuses this app access to the account's data; Advanced Data Protection is the usual cause. */
    const val BLOCKED = "icloud_blocked"

    /** The account has no Snippets library. Only an Apple device can start one. */
    const val LIBRARY_MISSING = "icloud_library_missing"

    /** The library this phone was syncing is gone. */
    const val ZONE_MISSING = "icloud_zone_missing"

    /** A record was removed physically, which no Snippets app does. */
    const val RECORD_REMOVED = "icloud_record_removed"

    /** The library is sealed under another key than this phone holds. Nothing was written: link again. */
    const val KEY_CHANGED = "icloud_key_changed"

    /** The key of a new link opens nothing in the library. */
    const val KEY_MISMATCH = "icloud_key_mismatch"

    /** The library holds something that no Snippets version writes; Apple devices stop on it too. */
    const val UNKNOWN_RECORD = "icloud_unknown_record"
    const val QUOTA_EXCEEDED = "quota_exceeded"
    const val RECORD_TOO_LARGE = "record_too_large"
    const val INTERNAL_ERROR = "internal_error"
}

internal fun permanent(code: String): SyncTransportFailure = SyncTransportFailure.Rejected(SyncRejection.Permanent(code))

/** What the engine is told about a whole call that failed. Never called with a cancellation. */
internal fun iCloudTransportFailure(error: Exception): SyncTransportFailure = when (error) {
    is SyncTransportFailure -> error
    is CloudKitFailure.SignInRequired ->
        SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired(ICloudFailureCode.SIGN_IN))
    is CloudKitFailure.AppTokenRefused -> permanent(ICloudFailureCode.APP_TOKEN)
    is CloudKitFailure.OtherAccount -> SyncTransportFailure.AccountChanged()
    is CloudKitFailure.Refused -> refusedCall(error.error)
    is CloudKitFailure.Unreachable -> SyncTransportFailure.Unreachable("icloud_${error.detail}")
    is CloudKitFailure.AnswerTooLarge -> SyncTransportFailure.Unreachable("icloud_answer_too_large")
    is CloudKitFailure.InvalidAnswer -> SyncTransportFailure.Unreachable("icloud_answer_invalid")
    is CloudKitFailure.SessionStorage -> SyncTransportFailure.Unreachable("icloud_session_storage")
    else -> SyncTransportFailure.Unreachable("icloud_local")
}

private fun refusedCall(error: CloudKitError): SyncTransportFailure = when (error.kind) {
    CloudKitErrorKind.SIGN_IN_REQUIRED, CloudKitErrorKind.AUTHENTICATION_FAILED ->
        SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired(ICloudFailureCode.SIGN_IN))
    CloudKitErrorKind.ACCESS_DENIED -> permanent(ICloudFailureCode.BLOCKED)
    CloudKitErrorKind.QUOTA_EXCEEDED -> permanent(ICloudFailureCode.QUOTA_EXCEEDED)
    CloudKitErrorKind.BUSY, CloudKitErrorKind.CONFLICT ->
        SyncTransportFailure.Rejected(SyncRejection.RateLimited(error.retryAfter ?: DEFAULT_RETRY_SECONDS))
    CloudKitErrorKind.SERVER_FAILURE -> SyncTransportFailure.Unreachable("icloud_server_failure")
    CloudKitErrorKind.UNKNOWN -> SyncTransportFailure.Unreachable("icloud_unknown_answer")
    // The callers handle a missing zone themselves; it means something else before the first sync than after.
    CloudKitErrorKind.ZONE_NOT_FOUND -> permanent(ICloudFailureCode.LIBRARY_MISSING)
    CloudKitErrorKind.REQUEST_TOO_LARGE -> permanent(ICloudFailureCode.RECORD_TOO_LARGE)
    CloudKitErrorKind.NOT_FOUND, CloudKitErrorKind.BAD_REQUEST -> permanent(ICloudFailureCode.INTERNAL_ERROR)
}

/** What the engine is told about one record that was refused for another reason than its generation. */
internal fun refusedRecord(error: CloudKitError): SyncRejection = when (error.kind) {
    CloudKitErrorKind.ACCESS_DENIED -> SyncRejection.Permanent("forbidden")
    CloudKitErrorKind.QUOTA_EXCEEDED -> SyncRejection.Permanent(ICloudFailureCode.QUOTA_EXCEEDED)
    CloudKitErrorKind.REQUEST_TOO_LARGE -> SyncRejection.Permanent(ICloudFailureCode.RECORD_TOO_LARGE)
    CloudKitErrorKind.BAD_REQUEST -> SyncRejection.Permanent(ICloudFailureCode.INTERNAL_ERROR)
    CloudKitErrorKind.SIGN_IN_REQUIRED, CloudKitErrorKind.AUTHENTICATION_FAILED ->
        SyncRejection.AuthenticationRequired(ICloudFailureCode.SIGN_IN)
    // Including a word this build does not know: a record is never refused for ever over one.
    else -> SyncRejection.RateLimited(error.retryAfter ?: DEFAULT_RETRY_SECONDS)
}

internal const val DEFAULT_RETRY_SECONDS = 5.0
