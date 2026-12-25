package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.wire.WireRecord
import java.io.Closeable
import java.io.IOException
import java.net.URI
import java.net.URISyntaxException
import java.time.DateTimeException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * CloudKit Web Services for one container and one environment (`docs/spec/05-icloud.md` §2 to §4).
 *
 * **One instance per [ICloudSessionStore].** Every answer replaces the web token, and a
 * replaced token is worthless, so two clients over one store would sign each other out.
 * Setup and transport share the instance.
 *
 * How a token survives:
 * - requests go out one at a time, in the order they were asked for;
 * - the next token is taken from the headers whatever the status is and whether or not the
 *   body could be read, and it is durable before the answer is used;
 * - an exchange that has begun is finished even when its caller is cancelled: the caller
 *   returns at once, and the next request waits for the exchange (60 seconds at most).
 *
 * Which tokens, words and limits the service uses is assumed in exactly these places:
 * [CloudKitTokenRules], [CloudKitErrorWords], [CloudKitLimits], [CloudKitPosition], [CloudKitAccount].
 *
 * Main-safe. Failures are [CloudKitFailure]s; a cancellation is let through. Nothing is logged.
 */
class CloudKitWebClient internal constructor(
    val environment: CloudKitEnvironment,
    /** The container's API token: identifies the app, not the user. Built into the APK. */
    private val apiToken: String,
    private val sessions: ICloudSessionStore,
    private val engine: CloudKitHttpEngine,
    /** Test seam: a loopback server. */
    private val origin: String,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val pause: suspend (Long) -> Unit = { delay(it) },
) : Closeable {

    constructor(
        environment: CloudKitEnvironment,
        apiToken: String,
        sessions: ICloudSessionStore,
        engine: CloudKitHttpEngine,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(environment, apiToken, sessions, engine, APPLE, dispatcher)

    /** A successful answer. */
    private class Answer(val json: JsonObject, val serverTimeMillis: Long?)

    /** Exchanges run here, so that cancelling a caller cannot lose the token an answer brings. */
    private val exchanges = CoroutineScope(SupervisorJob() + dispatcher)

    /** Fair: requests keep their order. */
    private val turn = Mutex()

    /** A newer session that the store refused to take. Touched only by whoever has the [turn]. */
    private var unsaved: ICloudSession? = null

    // Signing in

    /**
     * The address of Apple's sign-in page, to be opened in a browser. Sends no web token.
     *
     * @throws CloudKitFailure.AppTokenRefused when the app's own token is no longer accepted.
     */
    suspend fun signInPage(): String = alone {
        val response = send(CALLER, null, webToken = null)
        val json = json(response)
        when (CloudKitErrorWords.ofAnswer(response.status, json, response.headers)?.kind) {
            CloudKitErrorKind.SIGN_IN_REQUIRED ->
                (json?.get("redirectURL") as? JsonPrimitive)?.contentOrNull?.takeIf(::isApplePage)
                    ?: throw CloudKitFailure.InvalidAnswer()
            CloudKitErrorKind.AUTHENTICATION_FAILED -> throw CloudKitFailure.AppTokenRefused()
            else -> throw refusal(response, json) ?: CloudKitFailure.InvalidAnswer()
        }
    }

    /** The web token in the address Apple's page returned to, or `null` when it holds none that can be used. */
    fun webTokenIn(callbackAddress: String): String? = CloudKitTokenRules.callbackToken(callbackAddress, environment)

    /**
     * Finishes a sign-in with the token from [webTokenIn]: asks who it belongs to and stores
     * the session. Nothing is stored before Apple accepted the token.
     *
     * @param expected the account this device is linked to. For the first sign-in `null`; the
     *   link code then proves the account.
     * @throws CloudKitFailure.OtherAccount for another account than [expected].
     */
    suspend fun signIn(webToken: String, expected: SyncAccountIdentity? = null): SyncAccountIdentity = alone {
        var token = webToken
        suspend fun caller(): JsonObject {
            val response = send(CALLER, null, token)
            CloudKitTokenRules.nextToken(response.headers)?.let { token = it }
            return accepted(response, sentWebToken = true).json
        }
        val answer = try {
            caller()
        } catch (_: CloudKitFailure.SignInRequired) {
            // Seen right after a successful sign-in (§3.6). Once more, then it is a refusal.
            pause(CloudKitTokenRules.FRESH_TOKEN_RETRY_MILLIS)
            caller()
        }
        val name = CloudKitAccount.callerName(answer) ?: throw CloudKitFailure.InvalidAnswer()
        val identity = CloudKitAccount.identity(environment, name)
        if (expected != null && identity != expected) throw CloudKitFailure.OtherAccount()
        save(ICloudSession(token, identity))
        identity
    }

    /** Forgets the web token. Apple has no way to revoke one; changing the account's password ends every web session. */
    suspend fun signOut() = alone {
        unsaved = null
        try {
            sessions.clear()
        } catch (_: IOException) {
            throw CloudKitFailure.SessionStorage()
        }
    }

    /** Whose sign-in is stored, or `null`. Sends nothing. */
    suspend fun signedInIdentity(): SyncAccountIdentity? = withContext(dispatcher) {
        try {
            sessions.load()?.identity
        } catch (_: IOException) {
            throw CloudKitFailure.SessionStorage()
        }
    }

    // Data

    /** The user's own zones in this container. */
    suspend fun zoneNames(): List<String> = private("zones/list", null, null) { CloudKitAnswers.zoneNames(it.json) }

    // `identity` below is whose library the caller works on. Another sign-in that was stored
    // meanwhile must not make a request land in another account.

    internal suspend fun changes(identity: SyncAccountIdentity, syncToken: String?, limit: Int): CloudKitPage =
        private("changes/zone", identity, { CloudKitRequests.changes(syncToken, limit) }) { CloudKitAnswers.page(it.json) }

    /** The results of a lookup, with the server's own time beside them. */
    internal class Lookup(val results: List<CloudKitRecordResult>, val serverTimeMillis: Long?)

    internal suspend fun lookup(zone: String, identity: SyncAccountIdentity?, names: List<String>): Lookup =
        private("records/lookup", identity, { CloudKitRequests.lookup(zone, names) }) {
            Lookup(CloudKitAnswers.recordResults(it.json), it.serverTimeMillis)
        }

    /** Creates and conditionally updates records of the library. */
    internal suspend fun save(identity: SyncAccountIdentity, records: List<WireRecord>): List<CloudKitRecordResult> =
        private("records/modify", identity, { CloudKitRequests.save(records) }) { CloudKitAnswers.recordResults(it.json) }

    internal suspend fun removeLink(tag: String): List<CloudKitRecordResult> =
        private("records/modify", null, { CloudKitRequests.removeLink(tag) }) { CloudKitAnswers.recordResults(it.json) }

    /** Returns when every exchange asked for before this call has ended. */
    internal suspend fun awaitIdle() {
        turn.lock()
        turn.unlock()
    }

    /** Ends everything at once; an exchange that is under way may lose its token. Wait for the transport's `shutdown` first. */
    override fun close() {
        exchanges.cancel()
        (engine as? Closeable)?.close()
    }

    // One exchange

    private suspend fun <T> private(
        path: String,
        identity: SyncAccountIdentity?,
        body: (() -> JsonObject)?,
        read: (Answer) -> T,
    ): T = alone {
        val session = currentSession()
        if (identity != null && session.identity != identity) throw CloudKitFailure.OtherAccount()
        val bytes = body?.let { Utf8.encode(it().toString()) }
        val response = send("private/$path", bytes, session.webToken)
        // Before anything else, the status included.
        val next = CloudKitTokenRules.nextToken(response.headers)
        if (next != null && next != session.webToken) save(ICloudSession(next, session.identity))
        read(accepted(response, sentWebToken = true))
    }

    /**
     * Runs [block] when every earlier exchange has ended, and to its end even if the caller is
     * cancelled. A caller that is cancelled while it still waits for its turn sends nothing.
     */
    private suspend fun <T> alone(block: suspend () -> T): T {
        turn.lock()
        val exchange = exchanges.async { block() }
        // Runs whatever happens, also when the scope was cancelled before the block began.
        exchange.invokeOnCompletion { turn.unlock() }
        try {
            return exchange.await()
        } catch (cancellation: CancellationException) {
            currentCoroutineContext().ensureActive()
            // Not the caller's: the client was closed.
            throw CloudKitFailure.Unreachable("closed")
        }
    }

    private fun currentSession(): ICloudSession {
        unsaved?.let {
            save(it)
            return it
        }
        return try {
            sessions.load()
        } catch (_: IOException) {
            throw CloudKitFailure.SessionStorage()
        } ?: throw CloudKitFailure.SignInRequired()
    }

    private fun save(session: ICloudSession) {
        unsaved = session
        try {
            sessions.save(session)
        } catch (_: IOException) {
            // Kept in memory: the next exchange saves it first, and sends nothing until that works.
            throw CloudKitFailure.SessionStorage()
        }
        unsaved = null
    }

    private suspend fun send(path: String, body: ByteArray?, webToken: String?): CloudKitHttpResponse {
        val url = "$origin/database/1/${CloudKitSchema.CONTAINER}/${environment.rawValue}/$path" +
            "?ckAPIToken=${CloudKitTokenRules.encode(apiToken)}" +
            (webToken?.let { "&ckWebAuthToken=${CloudKitTokenRules.encode(it)}" } ?: "")
        return engine.execute(CloudKitHttpRequest(if (body == null) "GET" else "POST", url, body), CloudKitLimits.MAXIMUM_ANSWER_BYTES)
    }

    /** The answer, unless the service refused the call. */
    private suspend fun accepted(response: CloudKitHttpResponse, sentWebToken: Boolean): Answer {
        val json = json(response)
        val failure = refusal(response, json)
        if (failure == null) return Answer(json ?: throw CloudKitFailure.InvalidAnswer(), serverTime(response))
        if (failure is CloudKitFailure.Refused && failure.error.kind == CloudKitErrorKind.AUTHENTICATION_FAILED) {
            throw if (sentWebToken) refusedToken() else CloudKitFailure.AppTokenRefused()
        }
        throw failure
    }

    /**
     * Which of the two tokens is refused? Asked without the web token, the service either
     * offers its sign-in page (the app's token is fine) or refuses again (§3.6).
     */
    private suspend fun refusedToken(): CloudKitFailure {
        val response = send(CALLER, null, webToken = null)
        return when (CloudKitErrorWords.ofAnswer(response.status, json(response), response.headers)?.kind) {
            CloudKitErrorKind.SIGN_IN_REQUIRED -> CloudKitFailure.SignInRequired()
            CloudKitErrorKind.AUTHENTICATION_FAILED -> CloudKitFailure.AppTokenRefused()
            else -> CloudKitFailure.Unreachable("token_check")
        }
    }

    private fun refusal(response: CloudKitHttpResponse, json: JsonObject?): CloudKitFailure? {
        val error = CloudKitErrorWords.ofAnswer(response.status, json, response.headers)
        return when {
            // The status says more than a body that could not be read.
            error == null -> response.bodyFailure
            error.kind == CloudKitErrorKind.SIGN_IN_REQUIRED -> CloudKitFailure.SignInRequired()
            else -> CloudKitFailure.Refused(error)
        }
    }

    private fun json(response: CloudKitHttpResponse): JsonObject? {
        val text = response.body?.let(Utf8::decodeStrict) ?: return null
        return try {
            Json.parseToJsonElement(text) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    private fun serverTime(response: CloudKitHttpResponse): Long? = try {
        response.headers["date"]?.let { ZonedDateTime.parse(it, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
    } catch (_: DateTimeException) {
        null
    }

    private fun isApplePage(address: String): Boolean = try {
        val uri = URI(address)
        val host = uri.host?.lowercase()
        uri.scheme == "https" && uri.userInfo == null && uri.port == -1 && host != null &&
            APPLE_DOMAINS.any { host == it || host.endsWith(".$it") }
    } catch (_: URISyntaxException) {
        false
    }

    private companion object {
        const val APPLE = "https://api.apple-cloudkit.com"
        const val CALLER = "public/users/caller"
        val APPLE_DOMAINS = listOf("apple.com", "icloud.com")
    }
}
