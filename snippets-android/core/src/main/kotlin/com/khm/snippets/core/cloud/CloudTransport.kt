package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncCursorKind
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.net.URLEncoder
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * One library of Snippets Cloud (`snippets/Core/SnippetsCloudTransport.swift`). It carries sealed
 * records and never sees a snippet or a key.
 *
 * What the engine may be told is decided by the **pinned scope**: the first one the server gave,
 * and only an explicit review moves it to another membership or data set. A new `feedEpoch` alone
 * is housekeeping of the server and is taken over silently.
 *
 * Main-safe; operations run one at a time in the order they were called.
 */
internal class CloudTransport(
    private val http: CloudAuthorizedHttp,
    private val address: CloudLibraryAddress,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SyncTransport {
    init {
        require(http.origin == address.origin) { "a transport for another server" }
    }

    /** The persisted name of this provider, the one Swift uses. */
    override val identifier: String get() = "snippets-cloud"
    override val supportsPush: Boolean get() = true
    override val pollInterval: Double get() = 60.0

    /** The service has no way to notify yet. */
    override val events: Flow<SyncTransportEvent> get() = emptyFlow()

    /** The scope the engine works with, and its two names. */
    private class Pin(val scope: CloudScope, val account: SyncAccountIdentity, val dataset: SyncDatasetIdentity)

    // Touched only by the operation that holds `gate`.
    private val gate = Mutex()
    private var pin: Pin? = null
    private var reading: Reading? = null

    @Volatile private var isShutDown = false

    // Scope

    override suspend fun resolveAccountIdentity(): SyncAccountIdentity? = preflightScope().identity

    override suspend fun preflightScope(): SyncScopePreflight = serialized { preflight() }

    private suspend fun preflight(): SyncScopePreflight {
        val current = pinOf(currentScope())
        val before = pin
        // Anything but a new feed stays unpinned until the engine has had it reviewed.
        if (before == null || before.account == current.account && before.dataset == current.dataset) pin = current
        return SyncScopePreflight(identity = current.account, datasetIdentity = current.dataset)
    }

    private suspend fun pinned(): Pin {
        if (pin == null) preflight()
        return pin ?: throw SyncTransportFailure.Unreachable("scope_identity_missing")
    }

    private fun pinOf(scope: CloudScope) = Pin(scope, scope.accountIdentity(address.origin), scope.datasetIdentity(address.origin))

    private suspend fun currentScope(): CloudScope {
        val answer = http.send("GET", libraryPath, maximumBytes = MAXIMUM_ANSWER_BYTES)
        return scopeOf(success(answer))
    }

    /** The scope of an answer, which has to be this library on this installation. */
    private fun scopeOf(answer: CloudFields): CloudScope {
        val scope = CloudScope.read(answer.fields("scope"), CloudFailure.Companion::invalidAnswer)
        if (scope.serverInstanceId != address.serverInstanceId) throw SyncTransportFailure.AccountChanged()
        if (scope.spaceId != address.spaceId) throw SyncTransportFailure.Unreachable("invalid_scope_response")
        return scope
    }

    /** Requires [scope] to be [expected] but for the feed, which is then taken over. */
    private fun adoptFeed(scope: CloudScope, expected: Pin) {
        val current = requireSameLibrary(scope, expected)
        pin = current
    }

    private fun requireSameLibrary(scope: CloudScope, expected: Pin): Pin {
        val current = pinOf(scope)
        if (current.account != expected.account) throw SyncTransportFailure.AccountChanged()
        if (current.dataset != expected.dataset) throw SyncTransportFailure.RemoteDataReset(CloudFailure.Code.DATASET_RESET)
        return current
    }

    override suspend fun resetAfterAccountReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetAfterCheckpointReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetAfterRemoteDataResetReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetForLocalFullResync(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    /** There is nothing of this transport's own to erase, the cursor is the engine's: only the reviewed scope is pinned. */
    private suspend fun reset(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = serialized {
        val current = pinOf(currentScope())
        if (current.account != expectedIdentity) throw SyncTransportFailure.AccountChanged()
        if (current.dataset != expectedDatasetIdentity) throw SyncTransportFailure.RemoteDataReset(CloudFailure.Code.DATASET_RESET)
        pin = current
    }

    // Reading

    private class Page(
        val scope: CloudScope, val records: List<WireRecord>, val cursor: String, val hasMore: Boolean, val isFullSnapshot: Boolean,
    )

    /**
     * The pages that follow one another. The engine goes on for as long as a page says that there
     * are more, so a feed that never ends has to end here.
     */
    private class Reading {
        private val cursors = HashSet<String>()
        private var pages = 0
        private var emptyPages = 0
        private var restarts = 0
        var next: String? = null
            private set

        /** The feed started over, and leads through the same places again. It counts on. */
        fun onRestart() {
            restarts += 1
            if (restarts > MAXIMUM_RESTARTS) throw SyncTransportFailure.Unreachable("feed_stuck")
            cursors.clear()
        }

        fun onPage(page: Page) {
            pages += 1
            emptyPages = if (page.records.isEmpty()) emptyPages + 1 else 0
            next = page.cursor.takeIf { page.hasMore }
            if (!page.hasMore) return
            val isStuck = !cursors.add(page.cursor) || emptyPages > MAXIMUM_EMPTY_PAGES || pages >= MAXIMUM_PAGES
            if (isStuck) throw SyncTransportFailure.Unreachable("feed_stuck")
        }
    }

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch = serialized {
        val established = pinned()
        val known = reading?.takeIf { since != null && it.next == since.rawValue } ?: Reading()
        reading = null
        var replacesPriorPages = false
        val page = try {
            changes(since)
        } catch (refused: CloudFailure.Refused) {
            if (refused.code != CloudFailure.Code.CURSOR_INVALID || since == null) throw refused
            replacesPriorPages = true
            changes(null).also { adoptFeed(it.scope, established) }
        }
        requireSameLibrary(page.scope, established)
        if (page.scope != pin?.scope) throw SyncTransportFailure.Unreachable("feed_changed_during_response")
        // Without a place to start from, anything but a declared whole library cannot be told
        // from a part of it.
        if ((since == null || replacesPriorPages) && !page.isFullSnapshot) throw permanent("incomplete_full_snapshot")
        if (page.hasMore && page.cursor == since?.rawValue) throw SyncTransportFailure.Unreachable("feed_stuck")
        if (replacesPriorPages) known.onRestart()
        known.onPage(page)
        reading = known
        SyncFetch(
            records = page.records,
            cursor = SyncCursor(page.cursor),
            cursorKind = SyncCursorKind.LEGACY,
            hasMore = page.hasMore,
            isFullResync = page.isFullSnapshot,
            replacesPriorPages = replacesPriorPages,
            accountIdentity = established.account,
            datasetIdentity = established.dataset,
        )
    }

    private suspend fun changes(since: SyncCursor?): Page {
        val cursor = since?.let { "&cursor=" + URLEncoder.encode(it.rawValue, "UTF-8").replace("+", "%20") }.orEmpty()
        val answer = success(http.send("GET", "$libraryPath/changes?limit=$RECORDS_PER_MESSAGE$cursor", maximumBytes = MAXIMUM_ANSWER_BYTES))
        val scope = scopeOf(answer)
        val next = answer.text("cursor")
        if (next.length !in 1..MAXIMUM_CURSOR_LENGTH) CloudFailure.invalidAnswer()
        return Page(scope, answer.objects("records").map(::record), next, answer.bool("hasMore"), answer.bool("fullSnapshot"))
    }

    private fun record(fields: CloudFields): WireRecord {
        val rev = fields.text("rev")
        val blob = fields.bytes("blob")
        if (Utf8.encode(rev).size !in REV_BYTES || blob.size > MAXIMUM_BLOB_BYTES) CloudFailure.invalidAnswer()
        return WireRecord(fields.uuid("id"), rev, fields.bool("deleted"), blob, version(fields.text("recordVersion")))
    }

    /** Checked on arrival: one that could not be sent back would stop the record for ever. */
    private fun version(text: String): SyncRecordVersion {
        val bytes = Utf8.encode(text)
        if (bytes.size !in VERSION_BYTES) CloudFailure.invalidAnswer()
        return SyncRecordVersion(bytes)
    }

    // Writing

    /**
     * As many records as the engine has, in as many requests as that takes. When one of them fails,
     * what the requests before it have stored is reported all the same: the records left are put off,
     * and the round's fetch shows which of them did arrive.
     */
    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission = serialized {
        if (records.isEmpty()) throw permanent("invalid_batch_size")
        if (records.any { it.blobByteCount > MAXIMUM_BLOB_BYTES || Utf8.encode(it.rev).size !in REV_BYTES }) throw permanent("record_too_large")
        val items = records.map(::item)

        val established = pinned()
        val results = ArrayList<SyncSubmitResult>(records.size)
        // Ten of the largest records stay below the limits of a request and an answer.
        for (range in records.indices.chunked(RECORDS_PER_MESSAGE)) {
            val outcomes = try {
                outcomes(items.slice(range), established)
            } catch (failure: Exception) {
                val reason = when (failure) {
                    is CloudFailure -> failure.toTransportFailure()
                    is SyncTransportFailure -> failure
                    else -> throw failure
                }
                if (results.isEmpty()) throw reason
                // Another account or data set is found again by the fetch that follows, which then stops sync.
                val putOff = (reason as? SyncTransportFailure.Rejected)?.rejection ?: SyncRejection.RateLimited(RETRY_SECONDS)
                records.drop(results.size).mapTo(results) { SyncSubmitResult(it.id, SyncSubmitOutcome.Rejected(putOff)) }
                break
            }
            range.zip(outcomes) { index, outcome -> results.add(SyncSubmitResult(records[index].id, outcome)) }
        }
        SyncSubmission(results, cursor = at, accountIdentity = established.account, datasetIdentity = established.dataset)
    }

    private suspend fun outcomes(items: List<JsonValue>, established: Pin): List<SyncSubmitOutcome> {
        val answer = submitChunk(items, established)
        // Storing may have rotated the feed, and nothing else.
        adoptFeed(scopeOf(answer), established)
        val outcomes = answer.objects("outcomes")
        if (outcomes.size != items.size) throw SyncTransportFailure.Unreachable("invalid_batch_response")
        return outcomes.map(::outcome)
    }

    private suspend fun submitChunk(items: List<JsonValue>, established: Pin): CloudFields {
        try {
            return sendBatch(items, established)
        } catch (refused: CloudFailure.Refused) {
            when (refused.code) {
                // The feed was rotated since. Nothing was stored, and every record carries its own condition.
                CloudFailure.Code.CURSOR_INVALID -> {
                    adoptFeed(currentScope(), established)
                    return sendBatch(items, established)
                }
                // Another installation refuses the old one's scope like this. Asking for the scope tells it apart.
                CloudFailure.Code.FORBIDDEN -> {
                    currentScope()
                    throw refused
                }
                else -> throw refused
            }
        }
    }

    private suspend fun sendBatch(items: List<JsonValue>, established: Pin): CloudFields {
        val scope = (pin ?: established).scope
        val body = CloudJson.encode("expectedScope" to scope.toJson(), "items" to JsonValue.Array(items))
        return success(http.send("POST", "$libraryPath/records/batch", body, MAXIMUM_ANSWER_BYTES))
    }

    /** A create says so with an explicit `null`: the server refuses a member that is missing. */
    private fun item(record: WireRecord): JsonValue {
        val version = record.recordVersion?.let { version ->
            Utf8.decodeStrict(version.data)?.takeIf { version.byteCount in VERSION_BYTES } ?: throw permanent("invalid_record_version")
        }
        return JsonValue.obj(
            "record" to JsonValue.obj(
                "id" to record.id.json, "rev" to record.rev.json, "deleted" to record.deleted.json, "blob" to record.blobBytes.base64Json(),
            ),
            "expectedRecordVersion" to version.orJsonNull { it.json },
        )
    }

    private fun outcome(fields: CloudFields): SyncSubmitOutcome = when (fields.text("kind")) {
        "accepted" -> SyncSubmitOutcome.Accepted(fields.text("revision"), version(fields.text("recordVersion")))
        "conflict" -> SyncSubmitOutcome.Rejected(
            SyncRejection.Conflict(fields.ifPresent("authoritativeRecord") { record(fields(it)) }))
        "rejected" -> SyncSubmitOutcome.Rejected(refusedRecord(fields))
        else -> throw SyncTransportFailure.Unreachable("invalid_batch_outcome")
    }

    private fun refusedRecord(fields: CloudFields): SyncRejection =
        when (val code = CloudFailure.Code.known(fields.textOrNull("errorCode"))) {
            CloudFailure.Code.AUTHENTICATION_REQUIRED -> SyncRejection.AuthenticationRequired(code)
            CloudFailure.Code.RATE_LIMITED ->
                SyncRejection.RateLimited((fields.longOrNull("retryAfterSeconds") ?: CloudFailure.DEFAULT_RETRY_SECONDS.toLong()).toDouble())
            else -> SyncRejection.Permanent(code ?: "record_rejected")
        }

    // Ending

    /** Refuses further calls and returns when the operation that is under way has ended. */
    override suspend fun shutdown() {
        isShutDown = true
        withContext(NonCancellable) { gate.withLock { } }
    }

    private suspend fun <T> serialized(operation: suspend () -> T): T = withContext(dispatcher) {
        gate.withLock {
            if (isShutDown) throw SyncTransportFailure.Unreachable("cloud_stopped")
            try {
                operation()
            } catch (failure: CloudFailure) {
                throw failure.toTransportFailure()
            }
        }
    }

    private fun success(answer: CloudAnswer): CloudFields = if (answer.isSuccess) answer.fields() else throw answer.failure()

    private val libraryPath = "v2/spaces/${address.spaceId}"

    companion object {
        const val MAXIMUM_BLOB_BYTES = 900_000
        val REV_BYTES = 1..256
        val VERSION_BYTES = 32..2_048
        const val RECORDS_PER_MESSAGE = 10
        const val MAXIMUM_ANSWER_BYTES = 16 * 1_024 * 1_024
        private const val MAXIMUM_CURSOR_LENGTH = 4_096

        /** A hundred thousand changes. */
        private const val MAXIMUM_PAGES = 10_000
        private const val MAXIMUM_EMPTY_PAGES = 10
        private const val MAXIMUM_RESTARTS = 3

        /** After a request without an answer. */
        private const val RETRY_SECONDS = 5.0
    }
}
