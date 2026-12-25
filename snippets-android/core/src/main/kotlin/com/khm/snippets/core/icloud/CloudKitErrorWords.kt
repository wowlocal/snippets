package com.khm.snippets.core.icloud

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/** What a refusal means, for a whole call or for one record. The policy for each is in [ICloudTransport]. */
internal enum class CloudKitErrorKind {
    SIGN_IN_REQUIRED,

    /** The web token or the API token is refused; the answer does not say which. */
    AUTHENTICATION_FAILED,
    ACCESS_DENIED,

    /** The record exists with another generation, or exists although it was to be created. */
    CONFLICT,
    NOT_FOUND,
    ZONE_NOT_FOUND,

    /** Refused without having been carried out: throttled, or another write holds the zone. */
    BUSY,

    /** The service failed. Whether it carried the request out is not known. */
    SERVER_FAILURE,
    QUOTA_EXCEEDED,
    BAD_REQUEST,

    /** The request body was too large for the service or something in front of it. */
    REQUEST_TOO_LARGE,

    /** A word or a status this build does not know. Never a reason to refuse a record for ever. */
    UNKNOWN,
}

/** [retryAfter] in seconds, when the service gave one. */
internal data class CloudKitError(val kind: CloudKitErrorKind, val retryAfter: Double? = null)

/**
 * The service's error vocabulary (`docs/spec/05-icloud.md` §4.4).
 * **Experiments E1, E8 and E9 may correct this table, and nothing else reads an error word.**
 *
 * `reason` is prose and decides nothing.
 */
internal object CloudKitErrorWords {

    private val KINDS = mapOf(
        "AUTHENTICATION_REQUIRED" to CloudKitErrorKind.SIGN_IN_REQUIRED,
        "AUTHENTICATION_FAILED" to CloudKitErrorKind.AUTHENTICATION_FAILED,
        "ACCESS_DENIED" to CloudKitErrorKind.ACCESS_DENIED,
        "CONFLICT" to CloudKitErrorKind.CONFLICT,
        "EXISTS" to CloudKitErrorKind.CONFLICT,
        "NOT_FOUND" to CloudKitErrorKind.NOT_FOUND,
        "ZONE_NOT_FOUND" to CloudKitErrorKind.ZONE_NOT_FOUND,
        "TRY_AGAIN_LATER" to CloudKitErrorKind.BUSY,
        "THROTTLED" to CloudKitErrorKind.BUSY,
        "ZONE_BUSY" to CloudKitErrorKind.BUSY,
        "INTERNAL_ERROR" to CloudKitErrorKind.SERVER_FAILURE,
        "QUOTA_EXCEEDED" to CloudKitErrorKind.QUOTA_EXCEEDED,
        "BAD_REQUEST" to CloudKitErrorKind.BAD_REQUEST,
        "ATOMIC_ERROR" to CloudKitErrorKind.BAD_REQUEST,
        "VALIDATING_REFERENCE_ERROR" to CloudKitErrorKind.BAD_REQUEST,
        "UNIQUE_FIELD_ERROR" to CloudKitErrorKind.BAD_REQUEST,
    )

    /**
     * What the changes feed answers to a `syncToken` it does not honour. Undocumented; one
     * project saw `BAD_REQUEST`. The transport then asks once more without the token (§4.2).
     */
    fun mayMeanStaleCursor(kind: CloudKitErrorKind): Boolean = kind == CloudKitErrorKind.BAD_REQUEST

    /** The error in [json] (an answer, a zone entry or a record entry), or `null` when it holds none. */
    fun inside(json: JsonObject): CloudKitError? {
        val code = (json["serverErrorCode"] as? JsonPrimitive)?.contentOrNull ?: return null
        return CloudKitError(KINDS[code] ?: CloudKitErrorKind.UNKNOWN, retryAfter(json))
    }

    /** The error of an answer with this HTTP [status], or `null` for a success. [json] is `null` for a body that is not JSON. */
    fun ofAnswer(status: Int, json: JsonObject?, headers: Map<String, String>): CloudKitError? {
        val named = json?.let(::inside)
        if (named == null && status == 200) return null
        val kind = named?.kind?.takeIf { it != CloudKitErrorKind.UNKNOWN } ?: when {
            status == 421 -> CloudKitErrorKind.SIGN_IN_REQUIRED
            status == 401 -> CloudKitErrorKind.AUTHENTICATION_FAILED
            status == 413 -> CloudKitErrorKind.REQUEST_TOO_LARGE
            status == 429 -> CloudKitErrorKind.BUSY
            status in 500..599 -> CloudKitErrorKind.SERVER_FAILURE
            else -> CloudKitErrorKind.UNKNOWN
        }
        return CloudKitError(kind, named?.retryAfter ?: headers["retry-after"]?.toDoubleOrNull()?.takeIf(::isUsable))
    }

    private fun retryAfter(json: JsonObject): Double? = (json["retryAfter"] as? JsonPrimitive)?.doubleOrNull?.takeIf(::isUsable)

    private fun isUsable(seconds: Double): Boolean = seconds.isFinite() && seconds >= 0
}
