package com.khm.snippets.core.cloud

import java.time.DateTimeException
import java.time.OffsetDateTime
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** RFC 3339, with or without fractions of a second, as seconds since 1970. */
internal fun CloudFields.seconds(key: String): Long = try {
    val text = text(key)
    if (text.length > 64) CloudFailure.invalidAnswer()
    OffsetDateTime.parse(text).toEpochSecond()
} catch (_: DateTimeException) {
    CloudFailure.invalidAnswer()
}

/**
 * The sign-in of this device: gets, renews and revokes grants (`SnippetsCloudNativeAuthClient` in
 * `SyncBackendSelectionStore.swift`).
 *
 * A grant is written down as soon as it has arrived and before anything else happens with it, so
 * that one which comes to nothing is always revoked, by the next process if need be. Renewing uses
 * up the refresh token, so renewals run one at a time and to their end whoever stops waiting. When
 * the answer to one is lost, the server takes the next attempt for theft and ends the sign-in;
 * the contract has no way around that.
 *
 * One per process. Main-safe.
 */
internal class CloudAuth(
    private val http: CloudHttp,
    private val store: CloudStateStore,
    /** Outlives the callers of a renewal. */
    private val scope: CoroutineScope,
    private val now: () -> Long,
) {
    private val gate = Mutex()

    /**
     * Held while a grant is asked for and while grants are revoked. A new one is written down as to
     * be revoked until it is known to be sound; cleaning up beside that would revoke it.
     */
    private val grants = Mutex()

    /** A renewed session that could not be saved, and the one in the storage, which it has used up. */
    private class Unsaved(val old: CloudSession, val renewed: CloudSession)
    @Volatile private var unsaved: Unsaved? = null

    // Getting in

    /** What the user has signed in with, before it counts. */
    inner class Candidate internal constructor(val session: CloudSession, val approved: Approval?) : CloudAccess {
        override suspend fun token(refused: String?): String = tokenOf(refused) { it.candidate }
    }

    /** What the device that let this one in has said. */
    class Approval(val spaceId: UUID, val pairingId: UUID)

    /** Makes an account. */
    suspend fun <T> creatingAccount(use: suspend (Candidate) -> T): T = granted(use) {
        val fields = success(http.send("POST", "v2/auth/accounts", maximumBytes = MAXIMUM_BYTES))
        val session = fields.fields("session")
        val tokens = noting(session)
        val key = CloudAccountKey.canonical(fields.text("accountKey")) ?: CloudFailure.invalidAnswer()
        Candidate(CloudSession.granted(tokens, session, key, now()), null)
    }

    suspend fun <T> signingIn(key: CloudAccountKey, use: suspend (Candidate) -> T): T = granted(use) {
        val body = CloudJson.encode("accountKey" to key.canonical.json)
        val fields = success(http.send("POST", "v2/auth/sign-in", body = body, maximumBytes = MAXIMUM_BYTES))
        Candidate(CloudSession.granted(noting(fields), fields, key, now()), null)
    }

    /** @return `null` while nobody has answered [pending]. */
    suspend fun <T> claiming(pending: CloudPendingDeviceSignIn, use: suspend (Candidate) -> T): T? = grantedOrNull(use) {
        val body = CloudJson.encode("pollToken" to pending.pollToken.json)
        val path = "v2/auth/device-requests/${pending.request.requestId}/claim"
        val answer = http.send("POST", path, body = body, maximumBytes = MAXIMUM_BYTES)
        when (answer.code) {
            CloudFailure.Code.PAIRING_EXPIRED -> fail(CloudProblem.DEVICE_SIGN_IN_EXPIRED)
            CloudFailure.Code.NOT_FOUND, CloudFailure.Code.CONFLICT -> fail(CloudProblem.DEVICE_SIGN_IN_REJECTED)
        }
        val fields = success(answer)
        when (fields.text("state")) {
            "pending" -> if (fields.keys == setOf("state", "expiresAt")) null else CloudFailure.invalidAnswer()
            "approved" -> {
                val session = fields.fields("session")
                val tokens = noting(session)
                if (fields.keys != setOf("state", "expiresAt", "spaceId", "pairingId", "session")) CloudFailure.invalidAnswer()
                Candidate(CloudSession.granted(tokens, session, null, now()), Approval(fields.uuid("spaceId"), fields.uuid("pairingId")))
            }
            else -> CloudFailure.invalidAnswer()
        }
    }

    private suspend fun <T> granted(use: suspend (Candidate) -> T, request: suspend () -> Candidate): T = grantedOrNull(use, request)!!

    /** Gives up the grant of [request] unless [use] has made it the session. */
    private suspend fun <T : Any?> grantedOrNull(use: suspend (Candidate) -> T, request: suspend () -> Candidate?): T? {
        currentCoroutineContext().ensureActive()
        try {
            // Whoever stops waiting for a grant must not lose it.
            val candidate = withContext(NonCancellable) {
                grants.withLock {
                    request()?.also { got ->
                        store.update { it.copy(candidate = got.session, retired = it.retired.filter { old -> old.refresh != got.session.tokens.refresh }) }
                    }
                }
            } ?: return null
            currentCoroutineContext().ensureActive()
            return use(candidate)
        } finally {
            withContext(NonCancellable) { abandonCandidate() }
        }
    }

    /**
     * The tokens of an answer, already written down as to be revoked: what else the answer says may
     * turn out to be wrong. A grant that cannot even be written down is revoked at once.
     */
    private suspend fun noting(session: CloudFields): CloudTokens {
        val tokens = CloudTokens.read(session, CloudFailure.Companion::invalidAnswer)
        try {
            store.update { it.copy(retired = it.retired + tokens) }
        } catch (failure: CloudAccountFailure) {
            tryRevoking(listOf(tokens))
            throw failure
        }
        return tokens
    }

    private suspend fun abandonCandidate() {
        val state = store.latest.value ?: return
        val candidate = state.candidate
        if (candidate == null && state.retired.isEmpty()) return
        try {
            if (candidate != null) store.update { it.retiring(it.candidate).copy(candidate = null) }
        } catch (_: CloudAccountFailure) {
            // The next process finds it.
        }
        scope.launch { tryRevokingRetired() }
    }

    /** Asks for a sign-in that another device can approve. */
    suspend fun requestDevice(draft: CloudPairingDraft): CloudPendingDeviceSignIn {
        val body = CloudJson.encode(
            "recipientPublicKey" to draft.recipient.publicKey.base64Json(), "nonce" to draft.recipient.nonce.base64Json(),
        )
        val answer = http.send("POST", "v2/auth/device-requests", body = body, maximumBytes = MAXIMUM_BYTES)
        val fields = success(answer)
        fun requestAt(time: Long) = try {
            val request = CloudDeviceSignInRequest.create(http.origin, fields.uuid("requestId"), draft.recipient, fields.seconds("expiresAt"), time)
            CloudPendingDeviceSignIn(draft, request, fields.text("pollToken"))
        } catch (_: CloudKeyFailure) {
            null
        }
        return requestAt(now()) ?: if (answer.sentAt?.let(::requestAt) != null) fail(CloudProblem.CLOCK_WRONG) else CloudFailure.invalidAnswer()
    }

    // Staying in

    /** For the setup of the library: as long as somebody is signed in. */
    val account = CloudAccess { refused -> tokenOf(refused) { if (it.isSigningOut) null else it.session } }

    /** For sync: only while exactly this library is chosen and its setup is finished. */
    fun accessTo(address: CloudLibraryAddress) = CloudAccess { refused ->
        tokenOf(refused) { state ->
            state.session.takeIf { !state.isSigningOut && !state.isSetupUnfinished && state.library?.address(http.origin) == address }
        }
    }

    private suspend fun tokenOf(refused: String?, select: (CloudState) -> CloudSession?): String {
        fun usable(state: CloudState): CloudSession? {
            val session = select(state)?.takeIf { !it.isEnded } ?: throw CloudFailure.SignInRequired()
            return session.takeIf { it.isFresh(now()) && it.tokens.access != refused }
        }
        usable(reading())?.let { if (unsaved == null) return it.tokens.access }
        // In a scope of its own: a renewal goes on when whoever asked for it is cancelled.
        return scope.async {
            gate.withLock {
                saveUnsaved()
                val state = reading()
                (usable(state) ?: renew(select(state)!!)).tokens.access
            }
        }.await()
    }

    private suspend fun reading(): CloudState = try {
        store.current()
    } catch (failure: CloudAccountFailure) {
        throw if (failure.problem == CloudProblem.STORAGE_UNAVAILABLE) CloudFailure.Unreachable(STORAGE) else CloudFailure.SignInRequired()
    }

    private suspend fun saveUnsaved() {
        val pending = unsaved ?: return
        try {
            replace(pending.old, pending.renewed)
            unsaved = null
        } catch (_: CloudAccountFailure) {
            throw CloudFailure.Unreachable(STORAGE)
        }
    }

    /** Puts [renewed] in the place of [old]. When that has gone meanwhile, the grant is one to revoke. */
    private suspend fun replace(old: CloudSession, renewed: CloudSession) = store.update { state ->
        when (old.tokens.refresh) {
            state.session?.tokens?.refresh -> state.copy(session = renewed)
            state.candidate?.tokens?.refresh -> state.copy(candidate = renewed)
            else -> if (renewed.tokens.refresh == old.tokens.refresh) state else state.retiring(renewed)
        }
    }

    private suspend fun renew(old: CloudSession): CloudSession {
        val body = CloudJson.encode("refreshToken" to old.tokens.refresh.json)
        val answer = http.send("POST", "v2/auth/refresh", body = body, maximumBytes = MAXIMUM_BYTES)
        if (answer.code == CloudFailure.Code.AUTHENTICATION_REQUIRED) {
            try {
                replace(old, old.copy(isEnded = true))
            } catch (_: CloudAccountFailure) {
                // The next attempt has the same answer.
            }
            throw CloudFailure.SignInRequired()
        }
        val fields = success(answer)
        val tokens = CloudTokens.read(fields, CloudFailure.Companion::invalidAnswer)
        val renewed = CloudSession.granted(tokens, fields, old.accountKey, now())
        val isSound = renewed.accountId == old.accountId && tokens.refresh != old.tokens.refresh && tokens.access != old.tokens.access
        if (!isSound) {
            // Not this account's session any more, whatever it is.
            withContext(NonCancellable) { store.update { it.copy(retired = it.retired + tokens) } }
            CloudFailure.invalidAnswer()
        }
        try {
            replace(old, renewed)
        } catch (_: CloudAccountFailure) {
            // It is good, and the only one there is; the old one is used up.
            unsaved = Unsaved(old, renewed)
        }
        // The access token before it dies within a minute by itself, or was refused.
        scope.launch { tryRevokingRetired() }
        return renewed
    }

    // Getting out

    /** Revokes what no longer counts. @throws CloudAccountFailure with [CloudProblem.CLEANUP_REQUIRED] while something is left. */
    suspend fun revokeRetired() = grants.withLock {
        val retired = store.current().retired
        if (retired.isEmpty()) return@withLock
        try {
            revoke(retired)
        } catch (_: CloudFailure) {
            fail(CloudProblem.CLEANUP_REQUIRED)
        }
        val done = retired.mapTo(HashSet()) { it.refresh }
        store.update { state -> state.copy(retired = state.retired.filter { it.refresh !in done }) }
    }

    /** As [revokeRetired], for when it is only good manners. */
    suspend fun tryRevokingRetired() {
        try {
            revokeRetired()
        } catch (_: CloudAccountFailure) {
            // It stays written down.
        }
    }

    /**
     * Ends the session at the server. Nothing uses it any more from the first write on, and nothing
     * is forgotten before the server has confirmed.
     */
    suspend fun revokeAll() {
        // A renewal under way ends first, or its new grant would outlive this.
        gate.withLock {
            val renewed = unsaved?.renewed
            store.update { state ->
                state.copy(isSigningOut = true).retiring(renewed ?: state.session).retiring(state.candidate).copy(session = null, candidate = null)
            }
            unsaved = null
        }
        revokeRetired()
    }

    private suspend fun tryRevoking(tokens: List<CloudTokens>) {
        try {
            revoke(tokens)
        } catch (_: CloudFailure) {
            // Nothing else can be done.
        }
    }

    /** Safe to repeat: a token that is no longer valid counts as revoked. */
    private suspend fun revoke(retired: List<CloudTokens>) {
        for (tokens in retired) {
            val ended = http.send("DELETE", "v2/session", token = tokens.access, maximumBytes = MAXIMUM_BYTES)
            if (ended.status != 401 && !(ended.status == 204 && ended.body.isEmpty())) throw refusal(ended)
        }
        for (tokens in retired) {
            val body = CloudJson.encode("token" to tokens.refresh.json, "tokenTypeHint" to "refresh_token".json)
            val revoked = http.send("POST", "v2/auth/revoke", body = body, maximumBytes = MAXIMUM_BYTES)
            if (revoked.status != 204 || revoked.body.isNotEmpty()) throw refusal(revoked)
        }
    }

    private fun refusal(answer: CloudAnswer): CloudFailure = if (answer.isSuccess) CloudFailure.InvalidAnswer() else answer.failure()

    private fun success(answer: CloudAnswer): CloudFields = when {
        answer.status == 200 -> answer.fields()
        answer.isSuccess -> CloudFailure.invalidAnswer()
        else -> throw answer.failure()
    }

    private companion object {
        const val MAXIMUM_BYTES = 256 * 1_024
        const val STORAGE = "secure_storage"
    }
}
