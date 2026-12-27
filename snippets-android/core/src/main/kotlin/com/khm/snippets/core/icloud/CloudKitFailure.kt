package com.khm.snippets.core.icloud

/** Why a call to the web service failed. Closed: nothing Apple's servers said, no address and no name is part of one. */
sealed class CloudKitFailure(message: String) : Exception(message) {

    /** Nobody is signed in, or Apple ended the sign-in. Local state stays as it is. */
    class SignInRequired : CloudKitFailure("sign in required")

    /** The API token built into the app is refused: the app needs an update. */
    class AppTokenRefused : CloudKitFailure("app token refused")

    /** The sign-in belongs to another account than the one this device is linked to. Nothing was stored. */
    class OtherAccount : CloudKitFailure("other account")

    /** The service refused the call. */
    class Refused internal constructor(internal val error: CloudKitError) : CloudKitFailure("refused: ${error.kind}") {
        /** Apple keeps this account's data from the app; Advanced Data Protection is the usual cause. */
        val isAccessDenied: Boolean get() = error.kind == CloudKitErrorKind.ACCESS_DENIED
    }

    /** No answer. Whether the request was carried out is not known. */
    class Unreachable(val detail: String) : CloudKitFailure("unreachable: $detail")

    /** The answer is larger than this device reads. */
    class AnswerTooLarge : CloudKitFailure("answer too large")

    /** A successful answer that does not have the documented form. */
    class InvalidAnswer : CloudKitFailure("invalid answer")

    /** The stored sign-in could not be read or replaced. The request was not sent, or its answer was not used. */
    class SessionStorage : CloudKitFailure("session storage")
}
