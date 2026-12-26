package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.HlcGenerator
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.library.LibraryTransaction
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.ProjectedLibrary
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.DeletionToken
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreFixture
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.store.VaultRows
import com.khm.snippets.core.store.saved
import com.khm.snippets.core.store.value
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.ApplyOutcome
import com.khm.snippets.core.sync.engine.ProcessDeath
import com.khm.snippets.core.sync.engine.RemoteBatch
import com.khm.snippets.core.sync.engine.SyncEngine
import com.khm.snippets.core.sync.engine.SyncLibrarySnapshot
import com.khm.snippets.core.sync.engine.TestDisk
import com.khm.snippets.core.sync.engine.UserLibrary
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.FakeClock
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.LinkedVault
import com.khm.snippets.core.vault.MutablePolicy
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultScope
import com.khm.snippets.core.vault.VaultSession
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext

/**
 * The library the app has: [LibraryStore], [SecureSnippetStore] and [SyncBookkeeping] with
 * [StoreLibraryBridge] in front of them, over the files of a [TestDisk]. Every write of the
 * bridge is a step the process can die at; then everything but the files is built again.
 */
internal class StoreLibrary(
    private val disk: TestDisk,
    private val storage: StorageLocations,
    private val deviceId: String,
    vault: TestVault?,
    private val dispatcher: CoroutineDispatcher,
    private val provider: ProtocolLocations,
    private val now: () -> Double,
) : UserLibrary {

    override var vault: TestVault? = vault
        private set

    private val keys = InMemoryVaultKeyStore()

    init {
        disk.put(storage.syncStateFile, SyncStateCodec.encode(SyncState.fresh(deviceId)))
        if (vault != null) {
            disk.put(storage.vaultFile, VaultFile.encode(vault.document()))
            keys.store(vault.libraryKey, vault.kid)
        }
    }

    inner class Process {
        private val scope = CoroutineScope(
            dispatcher + SupervisorJob() + CoroutineExceptionHandler { _, failure -> if (failure !is ProcessDeath) throw failure },
        )
        val session = VaultSession(keys, FakeAuthenticator(), FakeClock(), keyStoreContext = EmptyCoroutineContext)
        val metadata = ProjectionMetadata(storage, disk)
        val ledger = DeletionLedger()
        val origins = ArrayList<ChangeOrigin>()
        val vault = SecureSnippetStore(
            session, keys, storage, deviceId, MutablePolicy(libraryOwnsVault = true, syncIsEnabled = true),
            SyncBookkeeping(storage, metadata, { deviceId }, disk) { provider }, disk, disk, now,
        )
        val store = LibraryStore(storage, scope, dispatcher, disk, StoreFixture.PATIENT, now)
        val bridge = StoreLibraryBridge(store, vault, storage, metadata, ledger, disk, disk, dispatcher)

        suspend fun open() {
            vault.clock = HlcGenerator(deviceId) { AppleTime.hlcMillis(now()) }
            store.syncDelegate = StoreChangeListener(ledger, origins::add)
            store.load { VaultRows(vault) }
        }

        suspend fun matchLock() {
            if (isUnlocked == session.isUnlocked || this@StoreLibrary.vault == null) return
            if (isUnlocked) session.unlock(VaultAuthenticationReason.Reveal("a snippet")).fill(0) else session.lock()
        }

        fun end() = scope.cancel()
    }

    private var running: Process? = null

    suspend fun process(): Process {
        val process = running ?: Process().also {
            running = it
            quietly { it.open() }
            engine?.let(it.ledger::attach)
        }
        process.matchLock()
        return process
    }

    override suspend fun restart() {
        engine = null
        running?.end()
        running = null
    }

    private var engine: SyncEngine? = null

    override fun attach(engine: SyncEngine) {
        this.engine = engine
        running?.ledger?.attach(engine)
    }

    override fun deletionsConsumed(ids: Set<UUID>) {
        running?.ledger?.consumed(ids)
    }

    override var isUnlocked = true
    override var beforeApply: suspend () -> Unit = {}
    override var onApplied: (List<SyncEnvelope>) -> Unit = {}

    // The files

    override val ordinary: List<Snippet>
        get() = disk.bytes(storage.snippetsFile)?.let { SnippetLibraryCodec.decode(it) }.orEmpty()
    val vaultDocument: VaultDocument? get() = disk.bytes(storage.vaultFile)?.let(VaultFile::decode)
    override val sidecar: ProjectionSidecar? get() = ProjectionMetadata(storage, disk).load()
    override val files: LibrarySnapshot get() = LibrarySnapshot(ordinary, vaultDocument)
    override val liveIds: Set<UUID> get() = files.liveIds

    override fun isSecure(id: UUID): Boolean = vaultDocument?.record(id) != null
    override fun body(id: UUID): String =
        vaultDocument?.record(id)?.let(vault!!::reveal) ?: ordinary.single { it.id == id }.content

    override fun snippet(id: UUID): Snippet = vaultDocument?.record(id)?.shell ?: ordinary.single { it.id == id }

    override fun projected(agreed: Map<UUID, SyncEnvelope>): Map<UUID, SyncEnvelope> =
        ProjectedLibrary.project(files, vault != null, sidecar, agreed, deviceId).envelopes

    // The user

    private suspend fun <T> quietly(action: suspend () -> T): T {
        val wasQuiet = disk.isQuiet
        disk.isQuiet = true
        try {
            return action()
        } finally {
            disk.isQuiet = wasQuiet
        }
    }

    /** Not part of the round it happens in: a round that is cancelled takes no edit with it. */
    private suspend fun <T> user(action: suspend Process.() -> T): T = withContext(NonCancellable) {
        process().let { app -> quietly { app.action().also { app.store.saved() } } }
    }

    override suspend fun add(id: UUID, body: String, name: String, keyword: String, tags: List<String>, secure: Boolean) = user {
        store.importSnippets(listOf(Snippet(id, name, keyword, body, tags = tags, createdAt = now(), updatedAt = now()))).value()
        if (secure) move { promote(id, notifyChange = false) }
    }

    override suspend fun edit(id: UUID, body: String?, name: String?, tags: List<String>?, isPinned: Boolean?) = user {
        val plainBody = body?.takeUnless { isSecure(id) }
        if (body != null && plainBody == null) vault.setContent(body, id)
        if (plainBody != null || name != null || tags != null || isPinned != null) {
            store.update(id, SnippetChanges(name = name, content = plainBody, tags = tags, isPinned = isPinned)).value()
        }
    }

    override suspend fun delete(id: UUID): Any? = user { store.delete(id).value().undo }

    override suspend fun restore(deleted: Any): Boolean = user { store.restore(deleted as DeletionToken) is StoreResult.Success }

    /** As when the phone is linked to a library that has one. */
    override suspend fun join(vault: TestVault) {
        val document = vault.document()
        val scope = VaultScope(document.kid, document.vaultSalt, document.kdf, document.wrapRecovery)
        user { LinkedVault(scope, vault.libraryKey).use { check(this.vault.adoptLinkedVault(it) == SecureSnippetStore.LibraryVaultAvailability.READY) } }
        this.vault = vault
    }

    override suspend fun promote(id: UUID) = user { move { promote(id, notifyChange = false) } }
    override suspend fun demote(id: UUID) = user { move { demote(id, notifyChange = false) } }

    private suspend fun Process.move(change: SecureSnippetStore.() -> Unit) =
        store.changeOnDisk(ChangeOrigin.LOCAL) { vault.change() }.value()

    override suspend fun replaceSnippets(snippets: List<Snippet>) {
        disk.put(storage.snippetsFile, SnippetLibraryCodec.encode(snippets))
        restart()
    }

    // The engine

    override val supportsSecureConflictMaterialization: Boolean get() = true
    override suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot = process().bridge.snapshot(agreedBase)
    override suspend fun reviewRecoveredLibrary(agreedBase: SyncBase) = process().bridge.reviewRecoveredLibrary(agreedBase)
    override suspend fun finalizeRecoveredLibraryReview() = process().bridge.finalizeRecoveredLibraryReview()
    override suspend fun prepareRemote(envelopes: List<SyncEnvelope>) = process().bridge.prepareRemote(envelopes)
    override suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>) = process().bridge.prepareConflictCopyEvidence(envelopes)
    override suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>) =
        process().bridge.resolveConflictCarriers(resolutions)

    override suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) =
        process().bridge.retainConflictPrerequisiteInstallReceipts(ids)

    override suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery): ApplyOutcome =
        observing(recovery.evidence + recovery.heldIntents.values) { process().bridge.materializeConflictPrerequisites(recovery) }

    override suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome {
        beforeApply()
        return observing(batch.preparedConflictCopyEvidence + batch.heldConflictCopyIntents.values + batch.envelopes) {
            process().bridge.applyRemote(batch)
        }
    }

    /** Reports each of [candidates] at the write after which a launch would find it. */
    private suspend fun observing(candidates: List<SyncEnvelope>, apply: suspend () -> ApplyOutcome): ApplyOutcome {
        val before = files.primaryStates()
        val told = HashSet<UUID>()
        disk.observer = { step ->
            if (step in FILE_WRITES) {
                val now = files
                val states = now.primaryStates()
                val demoting = (LibraryTransaction(storage, disk, disk).pendingMarker() as? LibraryTransaction.CrashMarker.Demoting)?.id
                val landed = candidates.filter { envelope ->
                    val id = envelope.id
                    val inVault = now.vault?.record(id) != null && id != demoting
                    val inLibrary = now.snippets.any { it.id == id }
                    id !in told && states[id] != before[id] && when {
                        envelope.deleted -> !inVault && !inLibrary
                        envelope.secure -> inVault
                        else -> inLibrary && !inVault
                    }
                }
                told += landed.map { it.id }
                if (landed.isNotEmpty()) onApplied(landed)
            }
        }
        try {
            val outcome = apply()
            // What the library had like that already changed nothing. The phone has taken it in as well.
            val left = outcome.run { deferredIds + incompatibleVaultIds + retryIds }.toSet()
            val unchanged = candidates.filter { it.id !in told && it.id !in left }
            if (unchanged.isNotEmpty()) onApplied(unchanged)
            return outcome
        } finally {
            disk.observer = {}
        }
    }

    private companion object {
        val FILE_WRITES = setOf("write:snippets.json", "write:vault.json", "write:state.json")
    }
}
