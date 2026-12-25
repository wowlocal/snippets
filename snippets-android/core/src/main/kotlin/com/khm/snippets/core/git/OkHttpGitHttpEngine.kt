package com.khm.snippets.core.git

import com.khm.snippets.core.http.HardenedHttp
import java.io.Closeable
import java.io.OutputStream
import okhttp3.OkHttpClient

/**
 * [GitHttpEngine] on OkHttp. What OkHttp may and may not do by itself, the threads and
 * the closed failure codes are those of [HardenedHttp].
 *
 * `allowsInsecureLoopback` is the **test seam** of [GitRemote.normalizedUrl]. Left
 * false (production), the engine has no cleartext connection spec and refuses every
 * address that is not `https`. Set true, it also talks plain `http` to a loopback
 * host and to nothing else.
 *
 * The timeouts mirror `URLSession`: `idleTimeoutMillis` is the time one connect, read
 * or write may stall; `requestTimeoutMillis` caps the whole exchange.
 */
class OkHttpGitHttpEngine internal constructor(
    private val allowsInsecureLoopback: Boolean,
    idleTimeoutMillis: Long,
    requestTimeoutMillis: Long,
    /** Test seam: trust for a test certificate, an instrumented socket factory. */
    configure: (OkHttpClient.Builder) -> Unit,
) : GitHttpEngine, Closeable {
    constructor(
        allowsInsecureLoopback: Boolean = false,
        idleTimeoutMillis: Long = 60_000,
        requestTimeoutMillis: Long = 600_000,
    ) : this(allowsInsecureLoopback, idleTimeoutMillis, requestTimeoutMillis, {})

    private val http = HardenedHttp(allowsInsecureLoopback, idleTimeoutMillis, requestTimeoutMillis, configure)

    override suspend fun execute(request: GitHttpRequest, maximumResponseBytes: Long): GitHttpResponse {
        val parts = HttpUrlParts.parse(request.url)
        val permitted = parts != null && (
            parts.scheme == "https" ||
                (parts.scheme == "http" && allowsInsecureLoopback && GitUrlNormalizer.isLoopbackHost(parts.host))
            )
        // URLSession's "a secure connection is required".
        if (!permitted) throw GitRemoteFailure.Unreachable("network_-1022")
        try {
            return http.exchange(request.method, request.url, request.headers, request.body?.let(::WireBody)) { answer ->
                // Only a successful answer is worth its body; an error page is never buffered.
                val body = if (answer.status == 200) answer.body(maximumResponseBytes) else ByteArray(0)
                GitHttpResponse(answer.status, answer.headers, body)
            }
        } catch (failure: HardenedHttp.Failure) {
            throw when (failure) {
                is HardenedHttp.Failure.Unreachable -> GitRemoteFailure.Unreachable(failure.detail)
                is HardenedHttp.Failure.AnswerTooLarge -> GitRemoteFailure.ResponseTooLarge()
            }
        }
    }

    /** Stops accepting requests; cancels the ones in flight and drops idle connections. */
    override fun close() = http.close()

    private class WireBody(private val body: GitWireBody) : HardenedHttp.Body {
        override val size: Long get() = body.size
        override fun writeTo(out: OutputStream) = body.writeTo(out)
    }
}
