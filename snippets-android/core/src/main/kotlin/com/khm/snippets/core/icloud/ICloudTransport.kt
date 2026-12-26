package com.khm.snippets.core.icloud

import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The library that Snippets on a Mac, iPhone or iPad keeps in iCloud, read and written
 * through CloudKit Web Services (`docs/spec/05-icloud.md` §5).
 *
 * ## How the sync contract maps onto the service
 *
 * - **Record version**: the record's `recordChangeTag`. An update is conditional on it, a
 *   create on there being no record.
 * - **Cursor**: the zone's `syncToken`, see [CloudKitPosition].
 * - **Tombstones** are record saves. A physical deletion, or a zone that is gone, is
 *   `RemoteDataReset`, as on Apple devices.
 * - **Dataset identity**: none; the service has no generation id for a zone.
 * - **Notifications**: none; the transport is polled.
 *
 * ## What it must never do, because a shipped Apple version would stop syncing
 *
 * It never creates or deletes the zone, never deletes a record physically and never saves
 * another kind of record: [CloudKitRequests] cannot express any of these. And it never writes
 * a record sealed under an outdated key: Apple devices hold their cursor at a record they
 * cannot open, and still say "synced". So this device's key is checked against the library
 * before each submit ([requireCurrentKey]).
 *
 * ## Never an older generation than an answered submit
 *
 * There is no inbox: a page is asked for after the submit was answered, and the pages the key
 * check reads are thrown away. If the service itself answers a read with an older state, the
 * generation is recognised and the page refused ([Generations]).
 *
 * **One key per transport.** [keyCheck] belongs to the key in use now; a new key needs a new
 * transport, which proves it again before its first write.
 *
 * **Threading.** Main-safe. Operations run one at a time in the order they were called.
 *
 * @param keyCheck judges this device's wire key; [ICloudKeyCheck.of] the sealer the engine uses.
 * @param stateDirectory this provider's folder, the one that holds `base.json`.
 */
class ICloudTransport internal constructor(
    private val client: CloudKitWebClient,
    private val keyCheck: ICloudKeyCheck,
    stateDirectory: File,
    temporaryDirectory: File,
    private val dispatcher: CoroutineDispatcher,
    private val pause: suspend (Long) -> Unit,
) : SyncTransport {

    constructor(
        client: CloudKitWebClient,
        keyCheck: ICloudKeyCheck,
        stateDirectory: File,
        temporaryDirectory: File,
        dispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(client, keyCheck, stateDirectory, temporaryDirectory, dispatcher, { delay(it) })

    /** The persisted name of this provider, the one Swift uses. */
    override val identifier: String get() = "icloud"
    override val supportsPush: Boolean get() = true
    override val pollInterval: Double get() = 60.0
    override val roundPacing: SyncRoundPacing = SyncRoundPacing(
        localChangeDelay = 3.0, localChangeMaximumWait = 15.0, activationRefreshInterval = 30.0,
    )

    // Unlimited: an event is one object, and there is at most one per operation.
    private val eventChannel = Channel<SyncTransportEvent>(Channel.UNLIMITED)
    override val events: Flow<SyncTransportEvent> = eventChannel.receiveAsFlow()

    // Everything below is touched only by the operation that holds `gate`.
    private val gate = Mutex()
    private val unreadable = ICloudUnreadableRecords(stateDirectory, temporaryDirectory)
    private val generations = Generations()

    /** Records that an update found missing. The engine would wait for their values for ever, so the next fetch says so. */
    private val vanished = HashSet<String>()

    /** Those that a read from the beginning was given the chance to show. */
    private val vanishedBefore = HashSet<String>()

    /** Whether something in the library has opened under this transport's key. */
    private var keyIsProven = false

    /** Index into [CloudKitLimits.PAGE_SIZES]. Only ever grows. */
    private var pageSize = 0

    /** Whether the last operation ended with a refused sign-in: a poll every minute must not announce it every minute. */
    private var isSignInRefused = false

    @Volatile private var isShutDown = false

    // Scope

    /** From the stored sign-in, without a request: a web token belongs to one user, and only a new sign-in changes it. */
    override suspend fun resolveAccountIdentity(): SyncAccountIdentity = serialized { identity() }

    override suspend fun resetAfterAccountReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetAfterCheckpointReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetForLocalFullResync(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity)

    /**
     * Only an Apple device may recreate the zone. Once one has, the core may merge this device's
     * library into it as a whole: what the core knew of the zone before says nothing about this one.
     */
    override suspend fun resetAfterRemoteDataResetReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = reset(expectedIdentity, expectedDatasetIdentity) {
        if (CloudKitSchema.LIBRARY_ZONE !in client.zoneNames()) throw SyncTransportFailure.RemoteDataReset(ICloudFailureCode.ZONE_MISSING)
    }

    private suspend fun reset(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
        check: suspend () -> Unit = {},
    ) = serialized {
        if (expectedDatasetIdentity != null) throw SyncTransportFailure.RemoteDataReset("unexpected dataset scope")
        if (identity() != expectedIdentity) throw SyncTransportFailure.AccountChanged()
        check()
        generations.clear()
        vanished.clear()
        vanishedBefore.clear()
    }

    private suspend fun identity(): SyncAccountIdentity = client.signedInIdentity() ?: throw CloudKitFailure.SignInRequired()

    // Reading

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch = serialized {
        val identity = identity()
        if (vanished.isNotEmpty()) {
            // A read from the beginning shows what is really there, once.
            val isLost = since != null || vanished.any(vanishedBefore::contains)
            if (!isLost) vanishedBefore.addAll(vanished)
            vanished.clear()
            if (isLost) throw SyncTransportFailure.RemoteDataReset(ICloudFailureCode.RECORD_REMOVED)
        }

        var read = read(CloudKitPosition.of(since), identity)
        if (read.position.reading == CloudKitPosition.Reading.FULL && read.position.syncToken == null) {
            // The zone may have been recreated, and its generations could repeat old ones.
            generations.clear()
        } else if (read.page.records.any(generations::isSuperseded)) {
            read = read(CloudKitPosition.of(since), identity)
            if (read.page.records.any(generations::isSuperseded)) throw SyncTransportFailure.Unreachable("icloud_stale_read")
        }
        // Everything is mapped before anything is noted: a page counts as a whole or not at all.
        val records = read.page.records.map { it.toWireRecord() ?: throw permanent(ICloudFailureCode.UNKNOWN_RECORD) }
        read.page.records.forEach(generations::delivered)

        val isFull = read.position.reading == CloudKitPosition.Reading.FULL
        val replacesPrior = isFull && read.position.syncToken == null
        if (replacesPrior) eventChannel.trySend(SyncTransportEvent.CursorInvalidated("icloud_cursor_expired"))
        SyncFetch(
            records = records,
            cursor = read.position.next(read.page.syncToken, read.page.moreComing),
            hasMore = read.page.moreComing,
            isFullResync = isFull,
            replacesPriorPages = replacesPrior,
            accountIdentity = identity,
        )
    }

    /** One page, and the place it was really read from: not the one asked for when that was no longer valid. */
    private class Read(val position: CloudKitPosition, val page: CloudKitPage)

    /** Reads one page. Checks what must be true of every page, whoever asked for it. */
    private suspend fun read(from: CloudKitPosition, identity: SyncAccountIdentity): Read {
        var position = from
        val page = try {
            page(position.syncToken, identity)
        } catch (refused: CloudKitFailure.Refused) {
            if (position.syncToken == null || !CloudKitErrorWords.mayMeanStaleCursor(refused.error.kind)) {
                throw missingZone(refused, position)
            }
            // A full read that has just begun: starting over again could go on for ever.
            if (position.reading == CloudKitPosition.Reading.FULL) throw SyncTransportFailure.Unreachable("icloud_cursor_refused")
            // If it works without the token, it was the token.
            position = CloudKitPosition.RESTART
            try {
                page(null, identity)
            } catch (again: CloudKitFailure.Refused) {
                throw missingZone(again, position)
            }
        }
        if (!CloudKitAccount.mayOwn(identity, client.environment, page.ownerRecordName)) throw SyncTransportFailure.AccountChanged()
        if (page.removedNames.isNotEmpty() && position.reading != CloudKitPosition.Reading.FIRST) {
            throw SyncTransportFailure.RemoteDataReset(ICloudFailureCode.RECORD_REMOVED)
        }
        // The engine follows pages without a limit, so one that leads to itself must not be passed on.
        if (page.moreComing && page.syncToken == position.syncToken) throw SyncTransportFailure.Unreachable("icloud_feed_stuck")
        return Read(position, page)
    }

    private suspend fun page(syncToken: String?, identity: SyncAccountIdentity): CloudKitPage {
        while (true) {
            try {
                return client.changes(identity, syncToken, CloudKitLimits.PAGE_SIZES[pageSize])
            } catch (tooLarge: CloudKitFailure.AnswerTooLarge) {
                if (pageSize == CloudKitLimits.PAGE_SIZES.lastIndex) throw tooLarge
                pageSize += 1
            }
        }
    }

    /** A zone that is not there: no library yet for a device that never synced, a lost one for any other. */
    private fun missingZone(refused: CloudKitFailure.Refused, position: CloudKitPosition): Exception = when {
        refused.error.kind != CloudKitErrorKind.ZONE_NOT_FOUND -> refused
        position.reading == CloudKitPosition.Reading.FIRST -> permanent(ICloudFailureCode.LIBRARY_MISSING)
        else -> SyncTransportFailure.RemoteDataReset(ICloudFailureCode.ZONE_MISSING)
    }

    // The key

    /**
     * Throws unless this device's key is the one the library is sealed under **now** (§5.6).
     *
     * - No record saved since [at] may refuse the key. A device whose key lost against another
     *   one saves every record again; the engine holds its cursor before the first record that
     *   does not open, so those records stay in this answer until the phone is linked again.
     *   One that opens beside them proves nothing: it may be older than the change of keys, or
     *   this device's own.
     * - Some record of the library must have opened since this transport was made. If none has
     *   been looked at yet, the library is read until one does.
     *
     * One request in the usual case. What is left is the time between this and the write.
     */
    private suspend fun requireCurrentKey(at: SyncCursor?, identity: SyncAccountIdentity) {
        val known = unreadable.read()
        var position = CloudKitPosition.of(at)
        do {
            val read = read(position, identity)
            for (record in read.page.records) {
                when (judge(record)) {
                    ICloudKeyCheck.Verdict.OPENS -> keyIsProven = true
                    ICloudKeyCheck.Verdict.REFUSED -> if (known[record.name] != record.changeTag) {
                        keyIsProven = false
                        throw permanent(ICloudFailureCode.KEY_CHANGED)
                    }
                    ICloudKeyCheck.Verdict.UNKNOWN_FORMAT -> Unit
                }
            }
            position = CloudKitPosition(read.position.reading, read.page.syncToken)
        } while (read.page.moreComing)
        if (keyIsProven) return
        when (firstVerdict(identity)) {
            null -> Unit   // The library is empty: nothing is sealed under any key yet.
            ICloudKeyCheck.Verdict.OPENS -> keyIsProven = true
            ICloudKeyCheck.Verdict.REFUSED -> throw permanent(ICloudFailureCode.KEY_CHANGED)
            ICloudKeyCheck.Verdict.UNKNOWN_FORMAT -> throw permanent(ICloudFailureCode.UNKNOWN_RECORD)
        }
    }

    /** `OPENS` as soon as one record of the library opens; otherwise what speaks most against the key. `null` for no records. */
    private suspend fun firstVerdict(identity: SyncAccountIdentity): ICloudKeyCheck.Verdict? {
        var position = CloudKitPosition.BEGINNING
        val seen = HashSet<ICloudKeyCheck.Verdict>()
        do {
            val read = read(position, identity)
            for (record in read.page.records) {
                val verdict = judge(record)
                if (verdict == ICloudKeyCheck.Verdict.OPENS) return verdict
                seen.add(verdict)
            }
            position = CloudKitPosition(read.position.reading, read.page.syncToken)
        } while (read.page.moreComing)
        return if (ICloudKeyCheck.Verdict.REFUSED in seen) ICloudKeyCheck.Verdict.REFUSED else seen.firstOrNull()
    }

    private fun judge(record: CloudKitRecord): ICloudKeyCheck.Verdict =
        keyCheck.judge(record.toWireRecord() ?: throw permanent(ICloudFailureCode.UNKNOWN_RECORD))

    /**
     * Checks a key that has just come from an Apple device (§7.6, `verifying`), before it is
     * stored: reads the library once; if it holds records, at least one must open.
     *
     * The records that do not open are then known not to speak against this key. Without that,
     * one damaged record would stop the phone's writes after every new link.
     *
     * @throws SyncTransportFailure `Rejected(Permanent("icloud_key_mismatch"))` when none opens.
     */
    suspend fun proveKeyAfterLinking(): Unit = serialized {
        val identity = identity()
        val refused = HashMap<String, String>()
        var records = 0
        var opened = 0
        var position = CloudKitPosition.BEGINNING
        do {
            val read = read(position, identity)
            for (record in read.page.records) {
                records += 1
                when (judge(record)) {
                    ICloudKeyCheck.Verdict.OPENS -> opened += 1
                    ICloudKeyCheck.Verdict.REFUSED -> refused[record.name] = record.changeTag.orEmpty()
                    ICloudKeyCheck.Verdict.UNKNOWN_FORMAT -> Unit
                }
            }
            position = CloudKitPosition(read.position.reading, read.page.syncToken)
        } while (read.page.moreComing)
        if (records > 0 && opened == 0) throw permanent(ICloudFailureCode.KEY_MISMATCH)
        unreadable.replace(refused)
        keyIsProven = opened > 0
    }

    // Writing

    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission = serialized {
        val identity = identity()
        val outcomes = arrayOfNulls<SyncSubmitOutcome>(records.size)
        // An index, because a batch may name one record twice.
        val places = HashMap<WireRecord, ArrayDeque<Int>>()
        val sendable = ArrayList<WireRecord>(records.size)
        for ((index, record) in records.withIndex()) {
            if (record.blobByteCount > CloudKitLimits.MAXIMUM_SENT_BLOB_BYTES) {
                outcomes[index] = SyncSubmitOutcome.Rejected(SyncRejection.Permanent(ICloudFailureCode.RECORD_TOO_LARGE))
            } else {
                places.getOrPut(record) { ArrayDeque() }.addLast(index)
                sendable.add(record)
            }
        }
        if (sendable.isNotEmpty()) {
            requireCurrentKey(at, identity)
            var stopped: SyncRejection? = null
            for (batch in CloudKitLimits.batches(sendable)) {
                val answers = stopped?.let { reason -> batch.map { SyncSubmitOutcome.Rejected(reason) } } ?: try {
                    submitBatch(batch, identity)
                } catch (failure: CloudKitFailure) {
                    // Nothing was answered so far: the whole call failed. Otherwise the answers
                    // that did come must reach the engine, and the rest is told why it stopped.
                    if (outcomes.none { it is SyncSubmitOutcome.Accepted }) throw failure
                    val (sent, unsent) = interrupted(failure)
                    stopped = unsent
                    batch.map { SyncSubmitOutcome.Rejected(sent) }
                }
                for ((record, outcome) in batch.zip(answers)) outcomes[places.getValue(record).removeFirst()] = outcome
            }
        }
        SyncSubmission(
            results = records.mapIndexed { index, record -> SyncSubmitResult(record.id, outcomes[index]!!) },
            cursor = at,
            accountIdentity = identity,
        )
    }

    /**
     * What to say about the batch that failed, and about those after it. A batch without an
     * answer may have been stored, and only a conflict keeps the engine from forgetting that
     * it was offered (`finishSubmit` in `CloudKitSyncEngineAdapter.swift`).
     */
    private fun interrupted(failure: CloudKitFailure): Pair<SyncRejection, SyncRejection> {
        val whole = iCloudTransportFailure(failure)
        // The library is gone: that outweighs a few acknowledgements, which a repeated submit settles.
        if (whole !is SyncTransportFailure.Rejected && whole !is SyncTransportFailure.Unreachable) throw whole
        val rejection = (whole as? SyncTransportFailure.Rejected)?.rejection
        return when (rejection) {
            null -> SyncRejection.Conflict(null) to SyncRejection.RateLimited(DEFAULT_RETRY_SECONDS)
            else -> rejection to rejection
        }
    }

    /** One request, repeated while the zone is busy; then the values of the records that conflict. In the order of [batch]. */
    private suspend fun submitBatch(batch: List<WireRecord>, identity: SyncAccountIdentity): List<SyncSubmitOutcome> {
        val results = try {
            saveWhenNotBusy(batch, identity)
        } catch (refused: CloudKitFailure.Refused) {
            when (refused.error.kind) {
                CloudKitErrorKind.ZONE_NOT_FOUND -> throw SyncTransportFailure.RemoteDataReset(ICloudFailureCode.ZONE_MISSING)
                // Nothing was stored. Halves find the record that is too large for the service.
                CloudKitErrorKind.REQUEST_TOO_LARGE -> if (batch.size > 1) {
                    val half = batch.size / 2
                    return submitBatch(batch.take(half), identity) + submitBatch(batch.drop(half), identity)
                } else {
                    return listOf(SyncSubmitOutcome.Rejected(refusedRecord(refused.error)))
                }
                else -> throw refused
            }
        }
        val byName = results.filter { it.name != null }.associateBy { it.name }
        val outcomes = batch.map { record -> outcome(record, byName[Uuids.lowercase(record.id)]) }
        val unsettled = batch.filterIndexed { index, _ -> outcomes[index] == null }
        val current = if (unsettled.isEmpty()) emptyMap() else currentValues(unsettled, identity)
        return batch.mapIndexed { index, record ->
            outcomes[index] ?: SyncSubmitOutcome.Rejected(SyncRejection.Conflict(current[record.id]))
        }
    }

    /** `null` for a conflict, and for an answer that does not say what became of the record: its value has to be looked up. */
    private fun outcome(sent: WireRecord, result: CloudKitRecordResult?): SyncSubmitOutcome? {
        val error = result?.error
        if (error != null) return when (error.kind) {
            CloudKitErrorKind.CONFLICT -> null
            CloudKitErrorKind.NOT_FOUND -> {
                if (sent.recordVersion != null) vanished.add(Uuids.lowercase(sent.id))
                SyncSubmitOutcome.Rejected(SyncRejection.Conflict(null))
            }
            CloudKitErrorKind.ZONE_NOT_FOUND -> throw SyncTransportFailure.RemoteDataReset(ICloudFailureCode.ZONE_MISSING)
            else -> SyncSubmitOutcome.Rejected(refusedRecord(error))
        }
        // As `CloudKitTransport.submissionOutcome`: only the write that was sent counts, and only with its generation.
        val saved = result?.record ?: return null
        val tag = saved.changeTag
        if (tag.isNullOrEmpty() || saved.rev != sent.rev || saved.isDeleted != sent.deleted) return null
        generations.replaced(sent, tag)
        return SyncSubmitOutcome.Accepted(sent.rev, CloudKitGeneration.of(tag))
    }

    /** What the library holds for records whose write was refused. A lookup that fails leaves them out: the engine then waits. */
    private suspend fun currentValues(records: List<WireRecord>, identity: SyncAccountIdentity): Map<UUID, WireRecord> {
        val results = try {
            client.lookup(CloudKitSchema.LIBRARY_ZONE, identity, records.map { Uuids.lowercase(it.id) }).results
        } catch (_: CloudKitFailure.AnswerTooLarge) {
            if (records.size == 1) return emptyMap()
            val half = records.size / 2
            return currentValues(records.take(half), identity) + currentValues(records.drop(half), identity)
        } catch (_: CloudKitFailure) {
            return emptyMap()
        }
        val sent = records.associateBy { it.id }
        val values = HashMap<UUID, WireRecord>()
        for (result in results) {
            val value = result.record?.toWireRecord() ?: continue
            val offered = sent[value.id] ?: continue
            // The generation the write was refused for: this answer is older than the refusal.
            if (value.recordVersion == offered.recordVersion || generations.isSuperseded(result.record)) continue
            generations.replaced(offered, result.record.changeTag!!)
            values[value.id] = value
        }
        return values
    }

    /**
     * Another write to the zone, by any device, makes this one fail for a moment (§4.5).
     * Repeating it is safe: if an earlier attempt was stored after all, it is a conflict with
     * our own value.
     */
    private suspend fun saveWhenNotBusy(batch: List<WireRecord>, identity: SyncAccountIdentity): List<CloudKitRecordResult> {
        for (standardWait in BUSY_WAITS_MILLIS) {
            try {
                return client.save(identity, batch)
            } catch (refused: CloudKitFailure.Refused) {
                if (refused.error.kind !in REPEATABLE) throw refused
                val asked = refused.error.retryAfter?.let { (it * 1_000).toLong() }
                // A longer wait is the engine's business.
                if (asked != null && asked > LONGEST_WAIT_MILLIS) throw refused
                pause(asked ?: standardWait)
            }
        }
        return client.save(identity, batch)
    }

    // Ending

    /** Refuses further calls, and returns when the exchange that is under way has ended (60 seconds at most). */
    override suspend fun shutdown() {
        isShutDown = true
        withContext(NonCancellable) {
            withTimeoutOrNull(OkHttpCloudKitHttpEngine.EXCHANGE_LIMIT_MILLIS) {
                gate.withLock { }
                client.awaitIdle()
            }
        }
        eventChannel.close()
    }

    private suspend fun <T> serialized(operation: suspend () -> T): T = withContext(dispatcher) {
        gate.withLock {
            if (isShutDown) throw SyncTransportFailure.Unreachable("icloud_stopped")
            try {
                operation().also { isSignInRefused = false }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                currentCoroutineContext().ensureActive()
                val failure = iCloudTransportFailure(error)
                val isRefusedNow = (failure as? SyncTransportFailure.Rejected)?.rejection is SyncRejection.AuthenticationRequired
                if (isRefusedNow && !isSignInRefused) eventChannel.trySend(SyncTransportEvent.AuthenticationRequired)
                isSignInRefused = isSignInRefused || isRefusedNow
                throw failure
            }
        }
    }

    /**
     * The order of the generations of the records this device has written, as far as it has
     * seen them. It recognises a read that is older than an answered submit.
     */
    private class Generations {
        private class History(var current: String) {
            val older = HashSet<String>()
            fun advance(tag: String) {
                if (tag == current) return
                older.add(current)
                current = tag
            }
        }

        private val histories = HashMap<String, History>()

        /** A submit of [sent] was answered: the record is at [tag] now, and has left the generation it was built on. */
        fun replaced(sent: WireRecord, tag: String) {
            val history = histories.getOrPut(Uuids.lowercase(sent.id)) { History(tag) }
            history.advance(tag)
            CloudKitGeneration.tag(sent.recordVersion)?.takeIf { it != tag }?.let(history.older::add)
        }

        fun isSuperseded(record: CloudKitRecord): Boolean = record.changeTag in histories[record.name]?.older.orEmpty()

        fun delivered(record: CloudKitRecord) {
            histories[record.name]?.advance(record.changeTag ?: return)
        }

        fun clear() = histories.clear()
    }

    private companion object {
        val BUSY_WAITS_MILLIS = longArrayOf(1_000, 2_000, 4_000)
        const val LONGEST_WAIT_MILLIS = 10_000L
        val REPEATABLE = setOf(CloudKitErrorKind.BUSY, CloudKitErrorKind.SERVER_FAILURE, CloudKitErrorKind.CONFLICT)
    }
}
