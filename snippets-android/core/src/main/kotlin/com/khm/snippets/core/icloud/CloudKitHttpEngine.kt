package com.khm.snippets.core.icloud

import com.khm.snippets.core.http.HardenedHttp
import java.io.Closeable
import java.io.OutputStream

/** One request. Not a data class on purpose: [url] carries both tokens and must not reach a log through `toString`. */
class CloudKitHttpRequest(val method: String, val url: String, val body: ByteArray?) {
    override fun toString(): String = "CloudKitHttpRequest($method)"
}

/**
 * One answer. Its headers are here even when the body is not: they hold the next web token,
 * and losing that would sign the user out.
 */
class CloudKitHttpResponse(
    val status: Int,
    /** Lower-case names. */
    val headers: Map<String, String>,
    /** `null` when [bodyFailure] says why it could not be read. */
    val body: ByteArray?,
    val bodyFailure: CloudKitFailure? = null,
) {
    override fun toString(): String = "CloudKitHttpResponse($status)"
}

/**
 * Performs exactly one HTTPS exchange for [CloudKitWebClient], which owns every decision.
 * An implementation follows no redirect, sends no body twice, never acts on an answer by
 * asking again, limits the whole exchange to 60 seconds, reports a request that got no
 * answer as [CloudKitFailure.Unreachable], is main-safe and cancellable, and never logs an
 * address, a header or a body.
 */
interface CloudKitHttpEngine {
    suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long): CloudKitHttpResponse
}

/** [CloudKitHttpEngine] with the connection rules of [HardenedHttp]. */
class OkHttpCloudKitHttpEngine internal constructor(
    /** Test seam: plain `http`, for a loopback server. [CloudKitWebClient] picks the address. */
    allowsCleartext: Boolean,
    timeoutMillis: Long = EXCHANGE_LIMIT_MILLIS,
) : CloudKitHttpEngine, Closeable {
    constructor() : this(allowsCleartext = false)

    private val http = HardenedHttp(allowsCleartext, idleTimeoutMillis = timeoutMillis, requestTimeoutMillis = timeoutMillis)

    override suspend fun execute(request: CloudKitHttpRequest, maximumBodyBytes: Long): CloudKitHttpResponse = try {
        http.exchange(request.method, request.url, HEADERS, request.body?.let(::WholeBody)) { answer ->
            try {
                CloudKitHttpResponse(answer.status, answer.headers, answer.body(maximumBodyBytes))
            } catch (error: Exception) {
                CloudKitHttpResponse(answer.status, answer.headers, null, failure(HardenedHttp.closed(error)))
            }
        }
    } catch (failure: HardenedHttp.Failure) {
        throw failure(failure)
    }

    private fun failure(failure: HardenedHttp.Failure): CloudKitFailure = when (failure) {
        is HardenedHttp.Failure.Unreachable -> CloudKitFailure.Unreachable(failure.detail)
        is HardenedHttp.Failure.AnswerTooLarge -> CloudKitFailure.AnswerTooLarge()
    }

    override fun close() = http.close()

    private class WholeBody(private val bytes: ByteArray) : HardenedHttp.Body {
        override val size: Long get() = bytes.size.toLong()
        override fun writeTo(out: OutputStream) = out.write(bytes)
    }

    companion object {
        const val EXCHANGE_LIMIT_MILLIS = 60_000L

        /** What Apple's own client sends for a JSON body. */
        private val HEADERS = listOf("Content-Type" to "text/plain")
    }
}
