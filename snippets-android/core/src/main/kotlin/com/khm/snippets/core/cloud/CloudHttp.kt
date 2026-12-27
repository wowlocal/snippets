package com.khm.snippets.core.cloud

import com.khm.snippets.core.http.HardenedHttp
import java.io.Closeable
import java.io.OutputStream
import java.time.DateTimeException
import java.time.Instant
import java.time.format.DateTimeFormatter

/** An answer with its whole body. Its content never reaches a log through `toString`. */
internal class CloudAnswer(val status: Int, private val headers: Map<String, String>, val body: ByteArray, private val skewSeconds: Long = 0) {
    override fun toString(): String = "CloudAnswer($status)"

    val isSuccess: Boolean get() = status in 200..299

    /** The contract's word for a refusal, if the answer has one. */
    val code: String? by lazy {
        if (isSuccess) null else CloudFailure.Code.known(problem?.textOrNull("code"))
    }

    /** When the server says it has sent this, in seconds since 1970. */
    val sentAt: Long? by lazy {
        try {
            headers["date"]?.let { Instant.from(DateTimeFormatter.RFC_1123_DATE_TIME.parse(it)).epochSecond + skewSeconds }
        } catch (_: DateTimeException) {
            null
        }
    }

    /** The body as an object. Whatever else it holds is left alone: the server may be newer. */
    fun fields(): CloudFields = CloudJson.open(body, CloudFailure.Companion::invalidAnswer)

    /** What to throw for an answer that is no success. */
    fun failure(): CloudFailure = when {
        code == CloudFailure.Code.RATE_LIMITED || code == null && status == 429 -> CloudFailure.RateLimited(retryAfterSeconds())
        status >= 500 || code == null && status == 408 -> CloudFailure.Unreachable(code ?: "http_$status")
        else -> CloudFailure.Refused(code ?: "http_$status")
    }

    private fun retryAfterSeconds(): Int {
        val inBody = problem?.longOrNull("retryAfterSeconds")
        val seconds = inBody ?: headers["retry-after"]?.trim()?.toLongOrNull() ?: return CloudFailure.DEFAULT_RETRY_SECONDS
        return seconds.coerceIn(CloudFailure.RETRY_SECONDS.first.toLong(), CloudFailure.RETRY_SECONDS.last.toLong()).toInt()
    }

    private val problem: CloudFields? by lazy {
        try {
            fields()
        } catch (_: CloudFailure) {
            null
        }
    }
}

/**
 * One exchange with the pinned server of the build, and with no other one: a request names a path,
 * never an address. It can only be made from a [CloudFeature], so a build without the service
 * cannot send anything.
 *
 * Follows no redirect, keeps no cookie, repeats at most a request without a body, and logs nothing. Main-safe and cancellable.
 */
internal class CloudHttp private constructor(
    val origin: CloudOrigin,
    /** Where [origin] is really found: itself, or a loopback server in tests. */
    private val address: String,
    allowsCleartext: Boolean,
    stallLimitMillis: Long,
    exchangeLimitMillis: Long,
    private val skewSeconds: () -> Long = { 0 },
) : Closeable {
    constructor(feature: CloudFeature) : this(feature.origin, feature.origin.text, false, STALL_LIMIT_MILLIS, EXCHANGE_LIMIT_MILLIS)

    private val http = HardenedHttp(allowsCleartext, idleTimeoutMillis = stallLimitMillis, requestTimeoutMillis = exchangeLimitMillis)

    /** @throws CloudFailure.Unreachable when there was no complete answer of at most [maximumBytes]. */
    suspend fun send(
        method: String,
        path: String,
        token: String? = null,
        body: ByteArray? = null,
        maximumBytes: Int,
        headers: List<Pair<String, String>> = emptyList(),
    ): CloudAnswer {
        val all = ArrayList<Pair<String, String>>()
        all.add("Accept" to JSON)
        if (token != null) all.add("Authorization" to "Bearer $token")
        if (body != null) all.add("Content-Type" to JSON)
        all.addAll(headers)
        // OkHttp insists on a body for these; the contract wants none, which is one of no bytes.
        val sent = body ?: if (method == "POST" || method == "PUT") NOTHING else null
        try {
            return http.exchange(method, "$address/$path", all, sent?.let(::WholeBody)) { answer ->
                CloudAnswer(answer.status, answer.headers, answer.body(maximumBytes.toLong()), skewSeconds())
            }
        } catch (failure: HardenedHttp.Failure) {
            throw CloudFailure.Unreachable(
                when (failure) {
                    is HardenedHttp.Failure.Unreachable -> failure.detail
                    is HardenedHttp.Failure.AnswerTooLarge -> "response_too_large"
                },
            )
        }
    }

    /** What the server's clock says; `null` when it does not answer. For telling a wrong clock from a wrong date. */
    suspend fun serverTime(): Long? = try {
        send("GET", CloudDiscovery.PATH, maximumBytes = CloudDiscovery.MAXIMUM_BYTES).sentAt
    } catch (_: CloudFailure) {
        null
    }

    override fun close() = http.close()
    override fun toString(): String = "CloudHttp(redacted)"

    private class WholeBody(private val bytes: ByteArray) : HardenedHttp.Body {
        override val size: Long get() = bytes.size.toLong()
        override fun writeTo(out: OutputStream) = out.write(bytes)
    }

    companion object {
        private const val JSON = "application/json"
        private val NOTHING = ByteArray(0)

        /** As Swift's `timeoutInterval`: how long nothing may happen. */
        const val STALL_LIMIT_MILLIS = 30_000L

        /** Ten of the largest records are 12 MB, which a slow phone needs minutes for. */
        const val EXCHANGE_LIMIT_MILLIS = 180_000L

        /**
         * Test seam: [origin] is what everything is bound to, the server listens on 127.0.0.1. It dates
         * its answers by the clock of the machine, which is [skewSeconds] behind the one it goes by.
         */
        fun loopback(origin: CloudOrigin, port: Int, limitMillis: Long = STALL_LIMIT_MILLIS, skewSeconds: () -> Long = { 0 }): CloudHttp =
            CloudHttp(origin, "http://127.0.0.1:$port", allowsCleartext = true, limitMillis, limitMillis, skewSeconds)
    }
}

/** The access token of the account signed in on this device. */
internal fun interface CloudAccess {
    /**
     * A token to send now. [refused] is one the server has just answered 401 to; it is renewed
     * unless somebody else has done so already.
     *
     * @throws CloudFailure.SignInRequired when there is none to be had without the user.
     * @throws CloudFailure when it could not be renewed now.
     */
    suspend fun token(refused: String?): String
}

/** Requests in the name of the signed-in account. */
internal class CloudAuthorizedHttp(private val http: CloudHttp, private val access: CloudAccess) {
    val origin: CloudOrigin get() = http.origin

    /**
     * A token the server no longer takes is renewed once and the request sent again. That is safe
     * for every request: the server refused the first one before looking at it.
     */
    suspend fun send(
        method: String,
        path: String,
        body: ByteArray? = null,
        maximumBytes: Int,
        headers: List<Pair<String, String>> = emptyList(),
    ): CloudAnswer {
        val token = access.token(refused = null)
        val answer = http.send(method, path, token, body, maximumBytes, headers)
        if (answer.status != 401 || answer.code != CloudFailure.Code.AUTHENTICATION_REQUIRED) return answer
        return http.send(method, path, access.token(refused = token), body, maximumBytes, headers)
    }
}
