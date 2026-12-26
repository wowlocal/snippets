package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.vault.VaultFileIo
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalCodec
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SnippetCryptoSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertIs

// Shared by the engine tests. Every body, id and key here is fictional test data.

/** The process is gone. Not an `Exception`, so no code of the engine can catch it. */
internal class ProcessDeath : Error("the process died here")

/**
 * The durable half of one device, in memory. Everything that survives a restart is changed
 * through [step], which can be told to fail, or to be the last thing the process did.
 */
internal class TestDisk : DurableFileIo, VaultFileIo {

    private val contents = HashMap<File, ByteArray>()

    /** Every step so far, by name: `write:base.json`, `library:apply`, `submit` … */
    val log = ArrayList<String>()

    /** Die at the n-th step from now … */
    private var remaining = -1

    /** … after it happened, or before. */
    private var dieAfter = false
    private var isDead = false

    /** Steps for which this is true throw and do not happen. */
    var failing: (String) -> Boolean = { false }

    /** Runs before each step, dead or alive. */
    var beforeStep: (String) -> Unit = {}

    /** Runs after each step that happened, also when it was the last. */
    var afterStep: (String) -> Unit = {}

    /** The same, for the library that is applying something at the moment. */
    var observer: (String) -> Unit = {}

    /** While this is true nothing is a step: what the user does is over before the process dies. */
    var isQuiet = false

    fun dieAt(step: Int, after: Boolean) {
        remaining = step
        dieAfter = after
    }

    /** The next launch. */
    fun revive() {
        isDead = false
        remaining = -1
    }

    val hasDied: Boolean get() = isDead

    @Synchronized
    fun <T> step(name: String, action: () -> T): T {
        if (isDead) throw ProcessDeath()
        if (isQuiet) return action()
        beforeStep(name)
        val isLast = remaining > 0 && --remaining == 0
        if (isLast && !dieAfter) die()
        if (failing(name)) throw IOException("injected failure of $name")
        val result = action()
        log.add(name)
        afterStep(name)
        observer(name)
        if (isLast) die()
        return result
    }

    private fun die(): Nothing {
        isDead = true
        throw ProcessDeath()
    }

    @Synchronized
    override fun read(file: File): FileRead {
        if (isDead) throw ProcessDeath()
        return contents[file.absoluteFile]?.let { FileRead.Bytes(it.copyOf()) } ?: FileRead.Missing
    }

    override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) =
        step("write:${destination.name}") { contents[destination.absoluteFile] = data.copyOf() }

    override fun synchronize(file: File) = step("force:${file.name}") {
        if (file.absoluteFile !in contents) throw IOException("nothing to force")
    }

    override fun removeDurably(file: File) = step("remove:${file.name}") { remove(file) }

    override fun moveAside(source: File, destination: File) = step("move:${source.name}") {
        contents[destination.absoluteFile] = contents.remove(source.absoluteFile) ?: throw IOException("nothing to move")
    }

    @Synchronized
    override fun exists(file: File): Boolean = file.absoluteFile in contents

    /** Changes behind the engine's back; not a step. */
    @Synchronized
    fun put(file: File, data: ByteArray) {
        contents[file.absoluteFile] = data
    }

    @Synchronized
    fun remove(file: File) {
        contents.remove(file.absoluteFile)
    }

    @Synchronized
    fun bytes(file: File): ByteArray? = contents[file.absoluteFile]

    @Synchronized
    fun files(): Set<File> = HashSet(contents.keys)
}

/** `FakeLibrary` of the Swift suites: a map of envelopes. What it holds survives a restart. */
internal open class ValueLibrary(private val disk: TestDisk) : SyncLibraryAccess {

    var envelopes: Map<UUID, SyncEnvelope> = emptyMap()

    val applied = ArrayList<List<SyncEnvelope>>()
    var reads = 0
        private set
    var lastAgreed: SyncBase? = null
        private set

    var deferIds: Set<UUID> = emptySet()
    var incompatibleIds: Set<UUID> = emptySet()

    /** Fails every read. */
    var readFailure: Exception? = null

    /** The next applies find the library changed. */
    var missNext = 0

    /** Once, inside the next read, after the values were taken: something the user does while the projection runs. */
    var duringNextRead: (() -> Unit)? = null
    var afterApply: (List<SyncEnvelope>) -> Unit = {}

    fun put(vararg changed: SyncEnvelope) {
        envelopes = envelopes + changed.associateBy { it.id }
    }

    fun remove(vararg ids: UUID) {
        envelopes = envelopes - ids.toSet()
    }

    override suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot {
        readFailure?.let { throw it }
        reads += 1
        lastAgreed = agreedBase
        val taken = SyncLibrarySnapshot.ofValues(envelopes)
        duringNextRead?.let {
            duringNextRead = null
            it()
        }
        return taken
    }

    override suspend fun prepareRemote(envelopes: List<SyncEnvelope>) = RemoteClassification(
        envelopes.filter { it.id !in deferIds && it.id !in incompatibleIds },
        envelopes.map { it.id }.filter { it in deferIds },
        envelopes.map { it.id }.filter { it in incompatibleIds },
    )

    override suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome {
        val incoming = batch.envelopes
        val changedMeanwhile = batch.expectedPrimary.any { (id, expected) ->
            expected != (envelopes[id]?.let(PrimaryState::Projected) ?: PrimaryState.Absent)
        }
        if (missNext > 0 || changedMeanwhile) {
            missNext = maxOf(0, missNext - 1)
            return ApplyOutcome(retryIds = incoming.map { it.id })
        }
        val (waiting, ready) = incoming.partition { it.id in deferIds }
        disk.step("library:apply") {
            envelopes = envelopes + ready.filter { !it.deleted }.associateBy { it.id } - ready.filter { it.deleted }.map { it.id }.toSet()
        }
        applied.add(incoming)
        afterApply(incoming)
        return ApplyOutcome(changedIds = ready.map { it.id }, deferredIds = waiting.map { it.id })
    }
}

/** A transport with hooks around another one. */
internal open class HookedTransport(val inner: SyncTransport) : SyncTransport by inner {

    var beforeSubmit: suspend (List<WireRecord>, SyncCursor?) -> Unit = { _, _ -> }
    var afterSubmit: suspend (SyncSubmission) -> SyncSubmission = { it }
    var beforeFetch: suspend (SyncCursor?) -> Unit = {}
    var afterFetch: suspend (SyncFetch) -> SyncFetch = { it }
    val submissions = ArrayList<SyncSubmission>()
    val acknowledged = ArrayList<SyncCursor?>()
    var beforeAcknowledge: (SyncCursor?) -> Unit = {}

    /** The next reply gets lost after the backend took the batch. */
    fun loseNextReply(with: () -> Throwable = { ProcessDeath() }) {
        afterSubmit = {
            afterSubmit = { reply -> reply }
            throw with()
        }
    }

    // `by` does not forward these: the interface has defaults for them.
    override val roundPacing get() = inner.roundPacing
    override suspend fun resolveAccountIdentity(): SyncAccountIdentity? = inner.resolveAccountIdentity()
    override suspend fun preflightScope(): SyncScopePreflight = inner.preflightScope()
    override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
        inner.resetAfterAccountReview(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
        inner.resetAfterCheckpointReview(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetAfterRemoteDataResetReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = inner.resetAfterRemoteDataResetReview(expectedIdentity, expectedDatasetIdentity)

    override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
        inner.resetForLocalFullResync(expectedIdentity, expectedDatasetIdentity)

    override suspend fun shutdown() = inner.shutdown()

    override suspend fun acknowledgeFetched(through: SyncCursor?) {
        beforeAcknowledge(through)
        acknowledged.add(through)
        inner.acknowledgeFetched(through)
    }

    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
        beforeSubmit(records, at)
        return afterSubmit(inner.submit(records, at).also(submissions::add))
    }

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
        beforeFetch(since)
        return afterFetch(inner.fetchChanges(since))
    }
}

/** What the engine reported. An unexpected failure is a bug unless a test says otherwise. */
internal class RecordingEvents : SyncEngineEvents {
    val consumed = HashSet<UUID>()
    var onConsumed: (Set<UUID>) -> Unit = {}
    var unsavedHalts = 0
    val reports = ArrayList<SyncRoundReport>()
    val unexpected = ArrayList<Exception>()
    val storageFailures = ArrayList<SyncEngineEvents.StorageArea>()

    override fun userDeletionIntentsConsumed(ids: Set<UUID>) {
        consumed.addAll(ids)
        onConsumed(ids)
    }

    override fun safetyHaltNotSaved() {
        unsavedHalts += 1
    }

    override fun roundFinished(report: SyncRoundReport) {
        reports.add(report)
    }

    override fun storageFailed(area: SyncEngineEvents.StorageArea, failure: Exception?) {
        storageFailures.add(area)
    }

    override fun roundFailedUnexpectedly(failure: Exception) {
        unexpected.add(failure)
    }
}

internal class TestClock(var time: Double = MergeFixtures.unix(1_000.0)) : () -> Double {
    override fun invoke(): Double = time
}

/** One device: its disk, its library, and as many launches of the engine as a test needs. */
internal class TestDevice<L : SyncLibraryAccess>(
    val name: String,
    val transport: SyncTransport,
    sealer: BlobSealer,
    private val dispatcher: CoroutineDispatcher,
    val disk: TestDisk = TestDisk(),
    makeLibrary: (TestDisk, StorageLocations) -> L,
) {

    // Never a real folder: the unreadable-record store is the only code that would create one.
    val storage = StorageLocations(File("/nowhere/snippets-engine-test/${UUID.randomUUID()}"))
    val provider = storage.protocolLocations("0123456789abcdef0123456789abcdef")!!
    val library: L = makeLibrary(disk, storage)
    var sealer: BlobSealer = sealer
        private set
    var events = RecordingEvents()
    val clock = TestClock()

    /** One process launch. A test that restarts the app replaces it. */
    var owners = RecoveryClaimOwners(UUID.randomUUID())
    val marker = LibraryQuarantineMarker(storage, disk)

    /** Another transport key, which no engine has adopted yet. */
    private var keyAdopted: (suspend () -> Unit)? = null

    /** From the next launch on this device seals with [next]. */
    fun changeKey(next: BlobSealer) {
        sealer = next
        keyAdopted = { disk.step("key") { keyAdopted = null } }
    }

    suspend fun engine(
        followUpRounds: Int = 0,
        transport: SyncTransport = this.transport,
        library: SyncLibraryAccess = this.library,
        dispatchers: SyncEngineDispatchers = SyncEngineDispatchers(dispatcher, dispatcher),
    ): SyncEngine = SyncEngine.open(
        transport, library, sealer, SyncEngineFiles(storage, provider, disk, lockTimeoutMillis = 20), name, owners, dispatchers,
        events, followUpRounds, keyAdopted, now = clock,
    ).also { engine ->
        val library = this.library as? UserLibrary ?: return@also
        library.attach(engine)
        events.onConsumed = library::deletionsConsumed
    }

    /** The app starts again: everything in memory is gone. */
    suspend fun relaunched(followUpRounds: Int = 0): SyncEngine {
        disk.revive()
        (library as? UserLibrary)?.restart()
        owners = RecoveryClaimOwners(UUID.randomUUID())
        return engine(followUpRounds)
    }

    var base: SyncBase
        get() = SyncBaseCodec.decode(disk.bytes(provider.baseFile) ?: error("there is no base.json"))
        set(value) = disk.put(provider.baseFile, SyncBaseCodec.encode(value))

    var journal: SyncJournal
        get() = SyncJournalCodec.decode(disk.bytes(provider.journalFile) ?: error("there is no journal.json"))
        set(value) = disk.put(provider.journalFile, SyncJournalCodec.encode(value))

    var syncState: SyncState
        get() = SyncStateCodec.decode(disk.bytes(storage.syncStateFile) ?: error("there is no state.json"))
        set(value) = disk.put(storage.syncStateFile, SyncStateCodec.encode(value))

    var halt: Halt?
        get() = if (disk.exists(storage.syncStateFile)) syncState.halt else null
        set(value) {
            syncState = (if (disk.exists(storage.syncStateFile)) syncState else SyncState.fresh(name)).copy(halt = value)
        }

    val hasBase: Boolean get() = disk.exists(provider.baseFile)
    val hasJournal: Boolean get() = disk.exists(provider.journalFile)
}

internal typealias SimpleFileDevice = TestDevice<FileLibrary>

/** Makes a device with the library a kind of test is about, and with a clock of its own. */
internal interface MakeUserDevice {
    fun EngineTestScope.make(name: String, transport: SyncTransport, vault: TestVault?, now: () -> Double): UserDevice

    /** The steps of the disk at which a merge reaches the library. */
    val libraryWrites: Set<String>

    companion object {
        val OVER_FILES = object : MakeUserDevice {
            override val libraryWrites = setOf("library:apply")
            override fun EngineTestScope.make(name: String, transport: SyncTransport, vault: TestVault?, now: () -> Double): UserDevice =
                fileDevice(name, transport, vault, now)
        }
    }
}

/** The scope of one test: a dispatcher for everything, in real time, with a limit. */
internal class EngineTestScope(scope: CoroutineScope) : CoroutineScope by scope {

    val dispatcher = coroutineContext[ContinuationInterceptor] as CoroutineDispatcher
    val sealer: BlobSealer = testSealer()

    fun valueDevice(name: String = "aaaaaaa1", transport: SyncTransport = InMemoryTransport(), sealer: BlobSealer = this.sealer) =
        TestDevice(name, transport, sealer, dispatcher) { disk, _ -> ValueLibrary(disk) }

    /** A device with the files of the app, ordinary and, with a [vault], secure. */
    fun fileDevice(name: String, transport: SyncTransport, vault: TestVault? = null, now: () -> Double = { AppleTime.fromUnixMillis(1_790_000_000_000) }): SimpleFileDevice {
        lateinit var device: SimpleFileDevice
        device = TestDevice(name, transport, sealer, dispatcher) { disk, _ ->
            FileLibrary(disk, name, vault, now) {
                if (device.hasBase) device.journal.projectionKnowledge(device.base).envelopes else emptyMap()
            }
        }
        return device
    }

    fun seal(envelope: SyncEnvelope): WireRecord = WireCodec.seal(envelope, sealer)

    fun open(record: WireRecord): SyncEnvelope = WireCodec.open(record, sealer)

    fun InMemoryTransport.held(sealer: BlobSealer = this@EngineTestScope.sealer): Map<UUID, SyncEnvelope> =
        snapshot.associate { it.id to WireCodec.open(it, sealer) }

    fun InMemoryTransport.submitted(after: Int = 0): List<List<SyncEnvelope>> = submittedBatches.drop(after).map { it.map(::open) }
}

internal fun engineTest(seconds: Long = 60, test: suspend EngineTestScope.() -> Unit) = runBlocking {
    withTimeout(seconds * 1_000) { EngineTestScope(this).test() }
}

internal fun testSealer(keyByte: Int = 0x42): BlobSealer = SnippetCryptoSealer(
    SnippetCrypto.Keyring(ByteArray(32) { keyByte.toByte() }, ByteArray(32) { (keyByte + 1).toByte() }), scopeId = "k-test",
)

internal fun envelope(
    id: UUID,
    name: String,
    content: String = "body",
    ms: Long = 1_000,
    device: String = "aaaaaaa1",
    secure: Boolean = false,
    tags: List<String> = emptyList(),
): SyncEnvelope = if (secure) {
    SyncEnvelope(
        id, MergeFixtures.hlc(ms, device = device), device, secure = true, deleted = false,
        fields = MergeFixtures.plainEnvelope(id, ms, device, content, name, name, tags).fields,
    )
} else {
    MergeFixtures.plainEnvelope(id, ms, device, content, name, name, tags, updatedAt = MergeFixtures.unix(2.0))
}

internal fun tombstone(id: UUID, ms: Long, device: String = "aaaaaaa1", deletes: SyncEnvelope? = null): SyncEnvelope {
    val plain = SyncEnvelope.tombstone(id, secure = false, hlc = MergeFixtures.hlc(ms, device = device), origin = device)
    if (deletes == null) return plain
    return plain.withExtension(
        SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY,
        JsonValue.array(MergeFixtures.text(deletes.envelopeHash())),
    )
}

/**
 * What a Swift device checks in each record before it looks at its library. One it refuses
 * stops it for good (`prepareRemote` in `SnippetLibraryBridge.swift`), so none may be sent.
 */
internal fun assertSwiftTakes(envelope: SyncEnvelope) {
    check(!ConflictCopies.hasUnresolvedContentConflict(envelope)) { "a losing version left the device in ${envelope.id}" }
    ConflictCopies.validateContentConflictExtensions(envelope)
    if (ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY in envelope.x) {
        check(ConflictCopies.hasValidConflictCopyIdentity(envelope)) { "${envelope.id} is no conflict copy of what it names" }
    }
}

internal fun contentOf(envelope: SyncEnvelope?): String? = envelope?.fields?.let { String(it.content, Charsets.UTF_8) }

internal fun assertHalted(state: SyncEngineState, reason: HaltReason, code: SyncHaltCode? = null): SyncEngineState.Halted {
    assertIs<SyncEngineState.Halted>(state, "expected a stop for $reason, got $state")
    assertEquals(reason, state.reason, "$state")
    if (code != null) assertEquals(code, SyncHaltCode.of(state.detail), "$state")
    return state
}

internal fun assertIdle(state: SyncEngineState) = assertIs<SyncEngineState.Idle>(state, "expected idle, got $state")

internal fun massDeletionFacts(halt: Halt?): RecoveryContext.MassDeletion = assertIs(halt?.recoveryContext)

internal val testDetail: HaltDetail = HaltDetail.of("test")
