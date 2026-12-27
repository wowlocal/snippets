package com.khm.snippets.core.cloud

import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure

/**
 * Why a request to Snippets Cloud did not do what it was sent for. Closed: nothing the server or
 * the network said is part of one, except the words of the contract ([Code]).
 */
sealed class CloudFailure(message: String) : Exception(message) {

    /**
     * There was no complete answer, or the server has a problem of its own. The request **may have
     * been carried out**. [detail] is a closed code.
     */
    class Unreachable(val detail: String) : CloudFailure("no answer: $detail")

    /** The server refused and changed nothing. [code] is a word of the contract or `http_<status>`. */
    class Refused(val code: String) : CloudFailure("refused: $code")

    /** Refused for now. */
    class RateLimited(val retryAfterSeconds: Int) : CloudFailure("rate limited")

    /** An answer the contract does not allow. The request may have been carried out. */
    class InvalidAnswer : CloudFailure("invalid answer")

    /** Nobody is signed in on this device, or the sign-in has ended. */
    class SignInRequired : CloudFailure("sign-in required")

    /** The words of the contract that something here depends on. */
    internal object Code {
        const val INVALID_ACCOUNT_KEY = "invalid_account_key"
        const val AUTHENTICATION_REQUIRED = "authentication_required"
        const val REAUTHENTICATION_REQUIRED = "reauthentication_required"
        const val FORBIDDEN = "forbidden"
        const val NOT_FOUND = "not_found"
        const val CONFLICT = "conflict"
        const val CURSOR_INVALID = "cursor_invalid"
        const val DATASET_RESET = "dataset_reset"
        const val RATE_LIMITED = "rate_limited"
        const val PAIRING_EXPIRED = "pairing_expired"

        /** Not in the contract; Swift's transport knows it. */
        const val SERVER_IDENTITY_CHANGED = "server_identity_changed"

        private val KNOWN = setOf(
            INVALID_ACCOUNT_KEY, "invalid_request", AUTHENTICATION_REQUIRED, REAUTHENTICATION_REQUIRED, FORBIDDEN, NOT_FOUND,
            CONFLICT, CURSOR_INVALID, DATASET_RESET, "incompatible_version", "payload_too_large", "quota_exceeded", RATE_LIMITED,
            PAIRING_EXPIRED, "dependency_unavailable", "internal_error", SERVER_IDENTITY_CHANGED,
        )

        /** [text] when it is a word of the contract: what a server makes up is not repeated anywhere. */
        fun known(text: String?): String? = text?.takeIf(KNOWN::contains)
    }

    internal companion object {
        const val DEFAULT_RETRY_SECONDS = 60
        val RETRY_SECONDS = 1..86_400

        fun invalidAnswer(): Nothing = throw InvalidAnswer()
    }
}

/**
 * What the engine is told (`failure(status:error:)` in `SnippetsCloudTransport.swift`).
 *
 * Unlike there, being offline while the sign-in is renewed is not reported as a missing sign-in,
 * and a server error is something to try again and not a permanent refusal: a proxy in front of a
 * server that restarts answers 502.
 */
internal fun CloudFailure.toTransportFailure(): SyncTransportFailure = when (this) {
    is CloudFailure.Unreachable -> SyncTransportFailure.Unreachable(detail)
    is CloudFailure.InvalidAnswer -> SyncTransportFailure.Unreachable("invalid_json_response")
    is CloudFailure.RateLimited -> SyncTransportFailure.Rejected(SyncRejection.RateLimited(retryAfterSeconds.toDouble()))
    is CloudFailure.SignInRequired -> authenticationRequired("sign_in_required")
    is CloudFailure.Refused -> when (code) {
        CloudFailure.Code.AUTHENTICATION_REQUIRED, CloudFailure.Code.REAUTHENTICATION_REQUIRED,
        CloudFailure.Code.SERVER_IDENTITY_CHANGED,
        -> authenticationRequired(code)
        CloudFailure.Code.DATASET_RESET -> SyncTransportFailure.RemoteDataReset(code)
        // Handled where it can be; a feed that rotates again at once is settled by the next round.
        CloudFailure.Code.CURSOR_INVALID -> SyncTransportFailure.Unreachable(code)
        else -> permanent(code)
    }
}

private fun authenticationRequired(code: String) = SyncTransportFailure.Rejected(SyncRejection.AuthenticationRequired(code))
internal fun permanent(code: String): SyncTransportFailure = SyncTransportFailure.Rejected(SyncRejection.Permanent(code))
