package com.khm.snippets.core.http

import com.khm.snippets.core.git.ByteAccumulator
import java.io.Closeable
import java.io.EOFException
import java.io.IOException
import java.io.InterruptedIOException
import java.io.OutputStream
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.net.UnknownServiceException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.ConnectionPool
import okhttp3.ConnectionSpec
import okhttp3.Dispatcher
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink

/**
 * One HTTP exchange on OkHttp, configured so that OkHttp decides as little as it can: no
 * redirects, no cache, cookie jar or authenticator, TLS 1.2 or newer. The Git and iCloud
 * engines are adapters over this.
 *
 * Two things OkHttp does on its own, both invisible to the server's state. It replaces a
 * pooled connection that turns out to be dead (a host that closed an idle connection must
 * not fail every other poll). And it never sends a request body twice: a body is one-shot,
 * so a POST that has begun is not replayed by any of OkHttp's retry or follow-up paths, and
 * the answers OkHttp would otherwise act on by itself (408, and 503 with `Retry-After: 0`)
 * are handed to the caller unanswered.
 *
 * The timeouts mirror `URLSession`: `idleTimeoutMillis` is the time one connect, read or
 * write may stall; `requestTimeoutMillis` caps the whole exchange.
 *
 * Main-safe: all network I/O, including closing sockets on cancellation and in [close],
 * runs on OkHttp's own threads. Which addresses are allowed is the adapter's decision;
 * without `allowsCleartext` there is no cleartext connection spec at all.
 */
internal class HardenedHttp(
    allowsCleartext: Boolean,
    idleTimeoutMillis: Long,
    requestTimeoutMillis: Long,
    /** Test seam: trust for a test certificate, an instrumented socket factory. */
    configure: (OkHttpClient.Builder) -> Unit = {},
) : Closeable {

    /** Closed failures; nothing the server or the stack said is part of one. */
    sealed class Failure(message: String) : Exception(message) {
        /** [detail] is `network` or `network_<URLError code>`. */
        class Unreachable(val detail: String) : Failure(detail)
        class AnswerTooLarge : Failure("answer too large")
    }

    /** A request body with a declared length, written once and without a second copy. */
    interface Body {
        val size: Long
        fun writeTo(out: OutputStream)
    }

    /** An answer whose body has not been read. Header names are lower case; the first value of a repeated one counts. */
    class Answer internal constructor(
        val status: Int,
        val headers: Map<String, String>,
        private val call: Call,
        private val response: Response,
    ) {
        /**
         * The decoded body (after OkHttp's transparent gzip, so the limit applies to what
         * would be held in memory). Fails as soon as it exceeds [maximumBytes], or at once
         * when a declared length already does. Call it at most once.
         */
        @Throws(Failure::class, IOException::class)
        fun body(maximumBytes: Long): ByteArray {
            val limit = minOf(maximumBytes, MAXIMUM_ARRAY_BYTES)
            val body = response.body
            val declared = body.contentLength()
            if (declared > limit) tooLarge()
            val source = body.source()
            if (declared >= 0) {
                // The usual case for a small answer: one buffer of the exact size.
                val bytes = ByteArray(declared.toInt())
                try {
                    source.readFully(bytes)
                } catch (_: EOFException) {
                    throw Failure.Unreachable("network_-1005")
                }
                return bytes
            }
            // No declared length (chunked): gathered in blocks and joined once, each block
            // released as it is copied.
            val accumulator = ByteAccumulator()
            val chunk = ByteArray(READ_CHUNK)
            while (true) {
                val count = source.read(chunk)
                if (count < 0) break
                accumulator.append(chunk, 0, count)
                if (accumulator.size > limit) tooLarge()
            }
            return accumulator.drain()
        }

        private fun tooLarge(): Nothing {
            call.cancel()
            throw Failure.AnswerTooLarge()
        }
    }

    private val dispatcher = Dispatcher()
    private val connections = ConnectionPool()

    /**
     * Made for the first request and away from its caller's thread, since it reads the system's
     * certificates: an app is put together on its main thread, and asks from there too.
     */
    private val client = lazy {
        OkHttpClient.Builder()
            .apply(configure)
            .dispatcher(dispatcher)
            .connectionPool(connections)
            .followRedirects(false)
            .followSslRedirects(false)
            .retryOnConnectionFailure(true)
            .cache(null)
            .connectionSpecs(
                if (allowsCleartext) listOf(ConnectionSpec.MODERN_TLS, ConnectionSpec.CLEARTEXT)
                else listOf(ConnectionSpec.MODERN_TLS),
            )
            .connectTimeout(idleTimeoutMillis, TimeUnit.MILLISECONDS)
            .readTimeout(idleTimeoutMillis, TimeUnit.MILLISECONDS)
            .writeTimeout(idleTimeoutMillis, TimeUnit.MILLISECONDS)
            .callTimeout(requestTimeoutMillis, TimeUnit.MILLISECONDS)
            .addInterceptor(ClosedFailures)
            .addNetworkInterceptor(NoFollowUp)
            .build()
    }

    /**
     * Sends the request and hands the answer to [read] on an OkHttp thread; returns what
     * [read] returned. Whatever fails, [read] included, arrives as a [Failure] or as a
     * cancellation.
     */
    suspend fun <T> exchange(
        method: String,
        url: String,
        headers: List<Pair<String, String>>,
        body: Body?,
        read: (Answer) -> T,
    ): T {
        val client = if (client.isInitialized()) client.value else withContext(Dispatchers.IO) { client.value }
        val call = client.newCall(request(method, url, headers, body))
        return suspendCancellableCoroutine { continuation ->
            // Cancelling closes the socket, which must not happen on the caller's thread.
            continuation.invokeOnCancellation { offTheCallersThread { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resumeWithException(closed(e))
                }

                // Nothing may leave this callback: it runs on OkHttp's dispatcher
                // thread, where an exception would be uncaught (and, on Android, end
                // the process) while the caller waited for ever.
                override fun onResponse(call: Call, response: Response) {
                    val result = try {
                        response.use { read(Answer(it.code, headersOf(it), call, it)) }
                    } catch (error: Throwable) {
                        continuation.resumeWithException(closed(error))
                        if (error is VirtualMachineError || error is LinkageError) throw error
                        return
                    }
                    continuation.resume(result)
                }
            })
        }
    }

    /** Stops accepting requests; cancels the ones in flight and drops idle connections. */
    override fun close() {
        offTheCallersThread {
            dispatcher.cancelAll()
            connections.evictAll()
        }
        dispatcher.executorService.shutdown()
    }

    private fun offTheCallersThread(work: () -> Unit) {
        try {
            dispatcher.executorService.execute(work)
        } catch (_: RejectedExecutionException) {
            // Closed already: its last task cancels every call and empties the pool.
        }
    }

    private fun request(method: String, url: String, headers: List<Pair<String, String>>, body: Body?): Request = try {
        val builder = Request.Builder().url(url)
        for ((name, value) in headers) builder.header(name, value)
        builder.method(method, body?.let(::OneShotBody)).build()
    } catch (_: IllegalArgumentException) {
        // An address, a method or a header value OkHttp will not send. -1000 is URLSession's "bad URL".
        throw Failure.Unreachable("network_-1000")
    }

    private fun headersOf(response: Response): Map<String, String> {
        val headers = LinkedHashMap<String, String>()
        for ((name, value) in response.headers) headers.putIfAbsent(name.lowercase(), value)
        NoFollowUp.restore(response.code, headers)
        return headers
    }

    /**
     * A fixed-length body written straight from the request. One-shot: once its first byte
     * may have left, OkHttp must not send it again, whatever went wrong and whatever the
     * server answered.
     */
    private class OneShotBody(private val body: Body) : RequestBody() {
        // The request's own `Content-Type` header is sent as given.
        override fun contentType(): MediaType? = null
        override fun contentLength(): Long = body.size
        override fun isOneShot(): Boolean = true
        override fun writeTo(sink: BufferedSink) = body.writeTo(sink.outputStream())
    }

    /**
     * Outermost in the chain. OkHttp reports an `IOException` to the callback, but
     * anything else thrown while it works (by its own code on a malformed answer, or
     * by a request body) it rethrows on its dispatcher thread after telling the
     * callback, which on Android ends the process. Turned into an I/O failure here,
     * it ends as the closed `network` failure and nothing more.
     */
    private object ClosedFailures : Interceptor {
        class StackFailure : IOException("http stack failure")

        override fun intercept(chain: Interceptor.Chain): Response = try {
            chain.proceed(chain.request())
        } catch (failure: IOException) {
            throw failure
        } catch (_: RuntimeException) {
            // No cause attached: its message may quote the server.
            throw StackFailure()
        }
    }

    /**
     * OkHttp re-sends a request by itself when the answer is 408, or 503 with
     * `Retry-After: 0`. Retrying is the sync engine's decision (and one request per
     * poll is an invariant), so those two answers reach OkHttp's follow-up logic with
     * a `Retry-After` it does not act on, and the real value is put back afterwards.
     */
    private object NoFollowUp : Interceptor {
        private const val STASH = "x-snippets-retry-after"

        override fun intercept(chain: Interceptor.Chain): Response {
            val response = chain.proceed(chain.request())
            if (response.code != 408 && response.code != 503) return response
            val original = response.header("Retry-After")
            val builder = response.newBuilder().removeHeader(STASH).header("Retry-After", "1")
            if (original != null) builder.header(STASH, original)
            return builder.build()
        }

        fun restore(status: Int, headers: MutableMap<String, String>) {
            if (status != 408 && status != 503) return
            val original = headers.remove(STASH)
            if (original != null) headers["retry-after"] = original else headers.remove("retry-after")
        }
    }

    companion object {
        private const val READ_CHUNK = 64 * 1024

        /** No answer can be larger than one array; the limits asked for are far below this. */
        private const val MAXIMUM_ARRAY_BYTES = Int.MAX_VALUE - 64L

        /**
         * Closed codes only. The numbers are `URLError` codes, so one network problem
         * reads the same in every platform's status: -1001 timed out, -1003 host not
         * found, -1004 cannot connect, -1200 TLS failure, -1022 cleartext refused,
         * -1005 connection lost. Anything that is not an I/O failure (an answer
         * OkHttp itself trips over) is the bare `network`.
         */
        internal fun closed(error: Throwable): Failure = when {
            error is Failure -> error
            // OkHttp tries every address of a host and reports the first failure with
            // the others attached. A host that was reached and failed TLS is the one
            // to report, not a sibling address that refused the connection.
            error is SSLException || error.suppressed.any { it is SSLException } -> Failure.Unreachable("network_-1200")
            else -> closedByType(error)
        }

        private fun closedByType(error: Throwable): Failure = when (error) {
            is InterruptedIOException -> Failure.Unreachable("network_-1001")
            is UnknownHostException -> Failure.Unreachable("network_-1003")
            is ConnectException, is NoRouteToHostException -> Failure.Unreachable("network_-1004")
            is UnknownServiceException -> Failure.Unreachable("network_-1022")
            is ClosedFailures.StackFailure -> Failure.Unreachable("network")
            is IOException -> Failure.Unreachable("network_-1005")
            else -> Failure.Unreachable("network")
        }
    }
}
