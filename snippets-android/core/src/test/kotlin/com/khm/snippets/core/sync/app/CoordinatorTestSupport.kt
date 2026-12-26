package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreFixture
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.store.saved
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.engine.HookedTransport
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.SyncEngineDispatchers
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.TestDisk
import com.khm.snippets.core.sync.journal.SyncJournalFile
import com.khm.snippets.core.sync.journal.SyncJournalLoad
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.FakeClock
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultSession
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runTest
import java.io.File
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.minutes

/** What one provider's servers hold, for several phones and all their launches. */
internal class Cloud(private val key: Int = 1) {
    val memory = InMemoryTransport(pageSize = 100)
    var account: Int? = null
    var dataset: Int? = null

    fun material(): ByteArray = ByteArray(64) { (key * 40).toByte() }
    fun held(material: ByteArray = material()): Map<UUID, SyncEnvelope> {
        val sealer = SyncKeyMaterial.sealer(material)
        return memory.snapshot.associate { it.id to WireCodec.open(it, sealer) }
    }

    /** The live ordinary texts. */
    fun bodies(): Set<String> = held().values.filter { !it.deleted && !it.secure }
        .mapTo(HashSet()) { String(it.fields!!.content, Charsets.UTF_8) }
}

/** Counts what is open, and proves that nothing of a closed connection is used. */
internal class TestConnections {
    var opened = 0
    var live = 0
    var mostLive = 0
}

/** One phone's way to a [Cloud]. */
internal class TestTransport(
    private val cloud: Cloud,
    private val connections: TestConnections,
    override val roundPacing: SyncRoundPacing?,
) : HookedTransport(cloud.memory) {
    private val channel = Channel<SyncTransportEvent>(Channel.UNLIMITED)
    private var isShutDown = false
    var fetches = 0
        private set

    /** Runs before each call; throw to fail it. */
    var before: suspend (String) -> Unit = {}

    init {
        connections.opened += 1
        connections.live += 1
        connections.mostLive = maxOf(connections.mostLive, connections.live)
    }

    override val events: Flow<SyncTransportEvent> = channel.receiveAsFlow()
    fun notify(event: SyncTransportEvent) {
        channel.trySend(event)
    }

    private val accountIdentity get() = cloud.account?.let { SyncAccountIdentity(byteArrayOf(it.toByte())) }
    private val datasetIdentity get() = cloud.dataset?.let { SyncDatasetIdentity(byteArrayOf(it.toByte())) }

    private suspend fun call(name: String) {
        check(!isShutDown) { "$name on a transport that was shut down" }
        before(name)
    }

    override suspend fun preflightScope(): SyncScopePreflight {
        call("preflight")
        return SyncScopePreflight(accountIdentity, datasetIdentity)
    }

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
        call("fetch")
        fetches += 1
        return super.fetchChanges(since).copy(accountIdentity = accountIdentity, datasetIdentity = datasetIdentity)
    }

    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
        call("submit")
        return super.submit(records, at).copy(accountIdentity = accountIdentity, datasetIdentity = datasetIdentity)
    }

    override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = call("reset")
    override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = call("reset")
    override suspend fun resetAfterRemoteDataResetReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
        call("reset")
    override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) = call("reset")

    override suspend fun shutdown() {
        if (!isShutDown) connections.live -= 1
        isShutDown = true
    }
}

/** A provider whose every answer a test decides. */
internal class TestBackend(
    override val id: SyncProviderId,
    var cloud: Cloud,
    private val connections: TestConnections,
    var pacing: SyncRoundPacing? = null,
) : SyncBackend {
    var key: String? = "%032x".format(id.ordinal + 1)
    var material: ByteArray = cloud.material()

    /** Throw to fail at `location` or `open`. */
    var before: (String) -> Unit = {}

    /** Given to every transport from now on, and to the open one. */
    var beforeCall: suspend (String) -> Unit = {}
    lateinit var transport: TestTransport
        private set

    override suspend fun locationKey(): String? {
        before("location")
        return key
    }

    override suspend fun open(locations: ProtocolLocations): SyncConnection {
        before("open")
        check(locations.locationKey == key)
        val sealer: BlobSealer = SyncKeyMaterial.sealer(material)
        transport = TestTransport(cloud, connections, pacing).also { it.before = { call -> beforeCall(call) } }
        return SyncConnection(transport, sealer, SyncConnection.fingerprintOf(material))
    }
}

/**
 * The whole core of the app on one phone: store, vault, sidecar, selection and coordinator over
 * one set of files. [launch] starts the process and [kill] ends it; only the files stay.
 */
internal class Phone(
    val name: String,
    private val parent: CoroutineScope,
    private val dispatcher: CoroutineDispatcher,
    val now: () -> Double,
    private val testVault: TestVault? = null,
    private val timing: com.khm.snippets.core.store.StoreTiming = StoreFixture.PATIENT,
    /** Where files and projections are worked on. Another one than [dispatcher] makes them overlap with the user. */
    private val rest: CoroutineDispatcher = dispatcher,
    backends: (TestConnections) -> List<SyncBackend>,
) {
    // The folders are real, since the providers are found by looking for theirs. The files are not.
    private val root: File = Files.createTempDirectory("phone-$name-").toFile()
    val storage = StorageLocations(root)
    val disk = TestDisk()
    val connections = TestConnections()
    val backends = backends(connections)
    val vaultKeys = InMemoryVaultKeyStore()

    init {
        storage.createAllDirectories()
        disk.put(storage.syncStateFile, SyncStateCodec.encode(SyncState.fresh(name)))
        if (testVault != null) {
            disk.put(storage.vaultFile, VaultFile.encode(testVault.document()))
            vaultKeys.store(testVault.libraryKey, testVault.kid)
        }
    }

    inner class App {
        val storage get() = this@Phone.storage
        val disk get() = this@Phone.disk
        val backends get() = this@Phone.backends
        val scope = CoroutineScope(
            parent.coroutineContext + dispatcher + SupervisorJob() +
                CoroutineExceptionHandler { _, failure -> if (failure !is ProcessDeath) throw failure },
        )
        val session = VaultSession(vaultKeys, FakeAuthenticator(), FakeClock(), keyStoreContext = EmptyCoroutineContext)
        val selection = SelectionStore(storage, disk)
        val metadata = ProjectionMetadata(storage, disk)
        val ledger = DeletionLedger()
        val changes = StoreChangeListener(ledger)
        val recorded = ArrayList<DiagnosticEvent>()
        val vault = SecureSnippetStore(
            session, vaultKeys, storage, name, selection.policy,
            SyncBookkeeping(storage, metadata, { name }, disk) { selection.activeLocations }, disk, disk, now,
        )
        val store = LibraryStore(storage, scope, rest, disk, timing, now) { ((now() - START) * 1_000).toLong() }
        val sync = SyncCoordinator(
            store, vault, session, storage, selection, metadata, ledger, changes, backends, scope,
            SyncEngineDispatchers(dispatcher, rest), disk, disk, now, lockTimeoutMillis = 20, diagnostics = recorded::add,
        )
        val state: SyncRunState get() = sync.status.value.state
        val engineState: SyncEngineState? get() = (state as? SyncRunState.Engine)?.state

        suspend fun open(starts: Boolean = true, unlocks: Boolean = true) {
            vault.clock = HlcGenerator(name) { AppleTime.hlcMillis(now()) }
            store.syncDelegate = changes
            store.load { VaultRows(vault) }
            if (testVault != null && unlocks) unlock()
            if (starts) sync.start()
        }

        suspend fun unlock() = session.unlock(VaultAuthenticationReason.Reveal("a snippet")).fill(0)

        // The user

        suspend fun add(body: String, name: String = body, id: UUID = UUID.randomUUID(), isSecure: Boolean = false): UUID {
            store.importSnippets(listOf(Snippet(id, name, "", body, createdAt = now(), updatedAt = now()))).value()
            if (isSecure) store.changeOnDisk(ChangeOrigin.LOCAL) { vault.promote(id, notifyChange = false) }.value()
            store.saved()
            return id
        }

        suspend fun edit(id: UUID, body: String) {
            if (vault.document?.record(id) != null) vault.setContent(body, id) else store.update(id, SnippetChanges(content = body)).value()
            store.saved()
        }

        suspend fun delete(id: UUID) {
            store.delete(id).value()
            store.saved()
        }

        /** Leaves the text where typing leaves it: in memory, to be saved some time later. */
        suspend fun type(id: UUID, body: String) = store.update(id, SnippetChanges(content = body)).value()

        /** In or out of the vault, both files in one step. */
        suspend fun move(id: UUID, isSecure: Boolean) = store.changeOnDisk(ChangeOrigin.LOCAL) {
            if (isSecure) vault.promote(id, notifyChange = false) else vault.demote(id, notifyChange = false)
        }.value()

        /** Every text by its record, with whether it is in the vault. */
        val texts: Map<UUID, Pair<String, Boolean>>
            get() = store.state.value.ordinary.associate { it.id to (it.content to false) } +
                vault.document?.records.orEmpty().associate { it.id to (testVault!!.reveal(it) to true) }

        /** [bodies] of a vault that setup made. Reading one locks the vault, so it is opened again if it was open. */
        suspend fun texts(): Set<String> {
            val wasUnlocked = session.isUnlocked
            val secure = vault.document?.records.orEmpty().map { record ->
                vault.leaseContent(record.id, VaultAuthenticationReason.Reveal("a snippet")).use { it.makeUtf8String()!! }
            }
            if (wasUnlocked) unlock()
            return store.state.value.ordinary.mapTo(HashSet()) { it.content } + secure
        }

        /** The texts of the library as the user sees it, secure ones included. */
        val bodies: Set<String>
            get() = store.state.value.ordinary.mapTo(HashSet()) { it.content } +
                vault.document?.records.orEmpty().map { testVault!!.reveal(it) }
    }

    private var running: App? = null
    val app: App get() = running!!

    suspend fun launch(starts: Boolean = true, unlocks: Boolean = true): App {
        kill()
        return App().also {
            running = it
            it.open(starts, unlocks)
        }
    }

    fun kill() {
        running?.scope?.cancel()
        running = null
        connections.live = 0
        disk.revive()
    }

    private val location get() = SelectionStore(storage, disk).activeLocations!!
    val base: SyncBase? get() = SyncBaseFile(storage, location, disk).load().loadedBase
    val isJournalEmpty: Boolean get() = (SyncJournalFile(storage, location, disk).load() as? SyncJournalLoad.Loaded)?.journal?.isEmpty ?: true

    fun close() {
        kill()
        root.deleteRecursively()
    }

    companion object {
        const val START = 811_700_000.0
    }
}

/** Phones in virtual time: a wait of the coordinator takes none, and happens exactly when it should. */
@OptIn(ExperimentalCoroutinesApi::class)
internal class PhoneTest(val scope: TestScope) {
    val dispatcher = StandardTestDispatcher(scope.testScheduler)
    private val phones = ArrayList<Phone>()

    val now: () -> Double = { Phone.START + scope.currentTime / 1_000.0 }
    val seconds: Double get() = scope.currentTime / 1_000.0

    fun phone(name: String = "aaaaaaa1", vault: TestVault? = null, backends: (TestConnections) -> List<SyncBackend>): Phone =
        Phone(name, scope.backgroundScope, dispatcher, now, vault, backends = backends).also(phones::add)

    /** Everything that is due now has happened. */
    fun settle() = scope.testScheduler.runCurrent()

    fun wait(seconds: Double) {
        scope.testScheduler.advanceTimeBy((seconds * 1_000).toLong())
        settle()
    }

    fun close() = phones.forEach(Phone::close)
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun phoneTest(test: suspend PhoneTest.() -> Unit) = runTest(timeout = 5.minutes) {
    val phones = PhoneTest(this)
    try {
        phones.test()
    } finally {
        phones.close()
    }
}

internal fun unreachable(): Nothing = throw SyncTransportFailure.Unreachable("offline")

internal fun Phone.App.assertSynced() {
    val state = engineState
    assertEquals(true, state is SyncEngineState.Idle && state.lastSync != null, "not in sync: ${this.state}")
}
