package com.khm.snippets.core.sync.app

import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.library.LibraryTransaction
import com.khm.snippets.core.library.LibraryWriter
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.projection.LibrarySyncFailure.Problem
import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.projection.ProjectedLibrary
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.RemoteApplication
import com.khm.snippets.core.projection.VaultKey
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.DurableLibrary
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreFailure
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.ApplyOutcome
import com.khm.snippets.core.sync.engine.RemoteBatch
import com.khm.snippets.core.sync.engine.RemoteClassification
import com.khm.snippets.core.sync.engine.SyncLibraryAccess
import com.khm.snippets.core.sync.engine.SyncLibrarySnapshot
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultFileIo
import com.khm.snippets.core.vault.VaultLoadOutcome
import com.khm.snippets.core.vault.VaultSession
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.IOException
import java.util.UUID

/**
 * The app's library as the engine reads and changes it (`SnippetLibraryBridge.swift`): the
 * real [LibraryStore] and [SecureSnippetStore], both files in one transaction, and the
 * projection sidecar after them.
 *
 * **One instant.** Unlike Swift's stores these change on any thread. So a reading takes both
 * files, the sidecar and the deletions the user has asked for while the store is locked, and
 * decodes and projects them afterwards. A key stroke waits for the bytes, never for the
 * projection.
 *
 * **Lock order.** The vault key is asked for before anything is locked: its session may be
 * closing at that moment, and what runs before it closes writes the vault.
 *
 * What cannot be repaired by trying again is a [LibrarySyncFailure]; a busy or failing file is
 * an [IOException], and the next round tries again. (Swift stops sync for some of those.)
 */
class StoreLibraryBridge(
    private val store: LibraryStore,
    private val vault: SecureSnippetStore,
    private val locations: StorageLocations,
    private val metadata: ProjectionMetadata,
    private val deletions: DeletionLedger,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val vaultIo: VaultFileIo = VaultFileIo.Default,
    private val background: CoroutineDispatcher = Dispatchers.IO,
    private val lockTimeoutMillis: Long = 2_000,
    /** Runs when the user has accepted a restored library, before it may be edited. See [RecoveryFences]. */
    private val onRecoveredLibraryReviewed: suspend (Map<UUID, SyncEnvelope>) -> Unit = {},
) : SyncLibraryAccess {

    private val transaction = LibraryTransaction(locations, io, vaultIo)
    private val vaultFile = VaultFile(locations, vaultIo)

    @Volatile private var decodedLibrary: Pair<ByteArray, LibraryWriter.Snapshot>? = null

    @Volatile private var decodedVault: Pair<ByteArray, VaultDocument>? = null

    override val supportsSecureConflictMaterialization: Boolean get() = true

    // Reading

    /** The bytes of one instant. */
    private class Reading(
        val library: FileRead,
        val vault: FileRead,
        val sidecar: FileRead,
        /** The vault store holds a vault: without a file it has vanished. */
        val vaultLoaded: Boolean,
        val deletions: Set<UUID>,
    )

    private suspend fun read(inReview: Boolean): Reading {
        val reading = store.readForSync(inReview) { library ->
            locations.guard.withLock(lockTimeoutMillis) {
                putBackVanishedLibrary(library)
                Reading(
                    io.read(locations.snippetsFile), vaultIo.read(locations.vaultFile), metadata.read(),
                    vaultLoaded = vault.document != null, deletions = deletions.pending,
                )
            }
        }
        return value(reading)
    }

    /** Nobody deleted what the store still shows. An apply on the empty file would. */
    private fun putBackVanishedLibrary(library: DurableLibrary) {
        if (library.snippets.isEmpty() || io.read(locations.snippetsFile) !is FileRead.Missing) return
        try {
            io.writeAtomically(SnippetLibraryCodec.encode(library.snippets), locations.snippetsFile, locations.tmpFolder)
        } catch (failure: SnippetLibraryCodec.NotEncodable) {
            throw IOException("the library cannot be written back", failure)
        }
    }

    /** Hashing and decoding a whole library is work for [background]; most rounds find both files unchanged. */
    private fun decode(reading: Reading): LibrarySnapshot = LibrarySnapshot(decodeLibrary(reading.library), decodeVault(reading.vault))

    private fun decodeLibrary(read: FileRead): List<Snippet> {
        val data = (read as? FileRead.Bytes)?.data
        decodedLibrary?.let { (bytes, snapshot) -> if (data != null && bytes.contentEquals(data)) return snapshot.snippets }
        val snapshot = try {
            LibraryWriter.snapshotOf(read, vault::nowSeconds)
        } catch (failure: LibraryWriter.Failure.Unreadable) {
            throw unreadableLibrary(failure.reason, failure)
        }
        if (data != null) decodedLibrary = data to snapshot
        return snapshot.snippets
    }

    private fun decodeVault(read: FileRead): VaultDocument? {
        val data = when (read) {
            is FileRead.Missing -> return null
            is FileRead.Unreadable -> throw LibrarySyncFailure(Problem.VAULT_UNREADABLE, read.cause)
            is FileRead.Bytes -> read.data
        }
        decodedVault?.let { (bytes, document) -> if (bytes.contentEquals(data)) return document }
        return when (val load = vaultFile.decode(read)) {
            is VaultLoadOutcome.Loaded -> load.value.also { decodedVault = data to it }
            is VaultLoadOutcome.Missing -> null
            is VaultLoadOutcome.TooNew, is VaultLoadOutcome.Unreadable, is VaultLoadOutcome.Corrupt ->
                throw LibrarySyncFailure(Problem.VAULT_UNREADABLE, load.failure)
        }
    }

    private fun unreadableLibrary(reason: LibraryWriter.Failure.Unreadable.Reason, cause: Throwable): Exception = when (reason) {
        LibraryWriter.Failure.Unreadable.Reason.IO -> IOException("the library could not be read", cause)
        LibraryWriter.Failure.Unreadable.Reason.UNDECODABLE -> LibrarySyncFailure(Problem.LIBRARY_UNREADABLE, cause)
    }

    private fun <T> value(result: StoreResult<T>): T = when (result) {
        is StoreResult.Success -> result.value
        is StoreResult.Failure -> throw when (val reason = result.reason) {
            is StoreFailure.RecoveryRequired -> LibrarySyncFailure(Problem.LIBRARY_QUARANTINED)
            is StoreFailure.WriteFailed -> IOException("the library could not be saved: ${reason.failure.cause}")
            else -> IOException("the library is not available")
        }
    }

    override suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot = project(agreedBase.envelopes, inReview = false)

    /** Projects the library for something else than a round, such as a change of the transport key. */
    suspend fun project(agreed: Map<UUID, SyncEnvelope>, inReview: Boolean): SyncLibrarySnapshot {
        repeat(PROJECTION_ATTEMPTS) {
            val reading = read(inReview)
            val current = withContext(background) {
                val sidecar = metadata.decode(reading.sidecar)
                val library = decode(reading)
                val projected = ProjectedLibrary.project(library, reading.vaultLoaded, sidecar, agreed, store.deviceId)
                val isCurrent = reading.sidecar is FileRead.Bytes && projected.sidecar == sidecar
                // A move between the files writes the sidecar as well. Then this reading is old.
                (projected to library.vault?.kid).takeIf { isCurrent || metadata.publish(reading.sidecar, projected.sidecar) }
            }
            if (current != null) {
                val (projected, vaultKeyId) = current
                return SyncLibrarySnapshot(
                    projected.envelopes, projected.installedConflictPrerequisiteHashes,
                    projected.sidecar.envelopes.filterValues { it.deleted }.keys, projected.lastSeen, reading.deletions,
                    vaultKeyId, primaryStates = projected::primaryState,
                )
            }
        }
        throw IOException("the library keeps changing")
    }

    // After a quarantine

    override suspend fun reviewRecoveredLibrary(agreedBase: SyncBase): Map<UUID, SyncEnvelope> {
        if (!store.adoptRecoveredLibrary()) throw LibrarySyncFailure(Problem.LIBRARY_UNREADABLE)
        val reviewed = project(agreedBase.envelopes, inReview = true).envelopes
        onRecoveredLibraryReviewed(reviewed)
        return reviewed
    }

    override suspend fun finalizeRecoveredLibraryReview() {
        if (!store.finishRecovery()) throw IOException("the recovered library is still under review")
    }

    // Changing

    override suspend fun prepareRemote(envelopes: List<SyncEnvelope>): RemoteClassification = withVaultKey { key ->
        val reading = read(inReview = false)
        withContext(background) {
            RemoteApplication.prepare(envelopes, decode(reading), key)
                .let { RemoteClassification(it.applicable, it.deferredIds, it.incompatibleVaultIds) }
        }
    }

    override suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>): List<SyncEnvelope> = withVaultKey { key ->
        val reading = read(inReview = false)
        withContext(background) { RemoteApplication.prepareEvidence(envelopes, decode(reading), key) }
    }

    override suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome = file { library, key ->
        RemoteApplication.apply(
            batch.envelopes, library, key, batch.expectedPrimary, batch.heldConflictCopyIntents, batch.preparedConflictCopyEvidence,
        )
    }

    override suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery): ApplyOutcome =
        file { library, key ->
            RemoteApplication.materializePrerequisites(
                recovery.sources, library, key, recovery.expectedAbsentIds.associateWith { PrimaryState.Absent },
                recovery.heldIntents, recovery.evidence,
            )
        }

    private suspend fun file(decide: (LibrarySnapshot, VaultKey) -> RemoteApplication.Applied): ApplyOutcome = withVaultKey { key ->
        val applied = change {
            val applied = transact { library ->
                val applied = decide(library, key)
                val marker = applied.writeLibraryFirstFor?.let { LibraryTransaction.CrashMarker.Demoting(it) }
                Decision(applied.library, applied, marker ?: LibraryTransaction.CrashMarker.None)
            }
            if (applied.appliedEnvelopes.isNotEmpty()) metadata.update { it.afterApplying(applied.appliedEnvelopes) }
            applied
        }
        // A keyword that came with it turned another snippet off. Nobody typed that, and it has to be sent.
        val shown = store.state.value.ordinary.associateBy { it.id }
        val turnedOff = applied.library.snippets.filter { it.isEnabled && shown[it.id]?.isEnabled == false }.map { it.id }
        val changed = applied.changedIds.union(applied.installedIds).union(turnedOff).toList()
        ApplyOutcome(changed, applied.deferredIds, applied.incompatibleVaultIds, applied.retryIds)
    }

    override suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>): ApplyOutcome = change {
        val expected = resolutions.map { RemoteApplication.CarrierResolution(it.sourceId, it.expected) }
        val resolved = transact { library ->
            val resolved = RemoteApplication.resolveCarriers(
                expected, library, metadata.load() ?: ProjectionSidecar.EMPTY, store.deviceId,
            )
            Decision(resolved.library, resolved.resolved)
        }
        // Before this is reported: an ordinary source keeps its losing versions only there.
        if (resolved.isNotEmpty()) metadata.update { it.recording(resolved) }
        ApplyOutcome(changedIds = resolved.map { it.id })
    }

    override suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) {
        fun pruned(document: VaultDocument) = try {
            document.retainingLocalConflictInstallReceipts(ids)
        } catch (failure: VaultDocument.MalformedConflictReceipts) {
            throw LibrarySyncFailure(Problem.CONFLICT_RECEIPTS_MALFORMED, failure)
        }
        // Called after every journal write; there is nearly never anything to do.
        val known = vault.document ?: return
        if (pruned(known) == known) return
        change { transact { library -> Decision(library.copy(vault = library.vault?.let(::pruned)), Unit) } }
    }

    // Plumbing

    private class Decision<T>(
        val library: LibrarySnapshot,
        val value: T,
        val marker: LibraryTransaction.CrashMarker = LibraryTransaction.CrashMarker.None,
    )

    private suspend fun <T> change(change: () -> T): T = value(store.changeOnDisk(ChangeOrigin.REMOTE_SYNC, change))

    /** Requires the store's lock. The vault store shows the result before anybody else can write the file. */
    private fun <T> transact(decide: (LibrarySnapshot) -> Decision<T>): T {
        val outcome = try {
            transaction.perform(lockTimeoutMillis, adopt = { if (it?.kid == vault.document?.kid) vault.adopt(it) }) { contents ->
                if (!contents.libraryExisted && store.state.value.ordinary.isNotEmpty()) throw IOException("the library file is gone")
                if (contents.vault == null && vault.document != null) throw LibrarySyncFailure(Problem.VAULT_MISSING)
                val decision = decide(LibrarySnapshot(contents.snippets, contents.vault))
                contents.change(decision.value, decision.library.snippets, decision.library.vault, decision.marker)
            }
        } catch (failure: LibraryTransaction.Failure) {
            throw when (failure) {
                is LibraryTransaction.Failure.LibraryUnreadable -> unreadableLibrary(failure.reason, failure)
                is LibraryTransaction.Failure.VaultUnreadable -> LibrarySyncFailure(Problem.VAULT_UNREADABLE, failure)
                is LibraryTransaction.Failure.Busy, is LibraryTransaction.Failure.WriteFailed ->
                    IOException("the library could not be changed", failure)
            }
        }
        // Still under the store's lock, which reads the vault again afterwards: this is no edit of the user.
        if (outcome.vault?.kid != vault.document?.kid) vault.reload() else if (outcome.wroteVault) vault.coordinatedMoveDidFinish()
        return outcome.value
    }

    private suspend fun <T> withVaultKey(use: suspend (VaultKey) -> T): T {
        val key = withContext(background) { vaultKey() }
        try {
            return use(key)
        } finally {
            (key as? VaultKey.Open)?.keyring?.close()
        }
    }

    private fun vaultKey(): VaultKey {
        val document = vault.document ?: return VaultKey.Locked
        val keyring = try {
            vault.unlockedKeyringForSync()
        } catch (_: VaultSession.Failure.KeyStore) {
            return VaultKey.Unusable
        } catch (_: VaultSession.Failure) {
            return VaultKey.Locked
        } catch (_: SecureSnippetStore.Failure.VaultUnreadable) {
            return VaultKey.Unusable
        } catch (_: SecureSnippetStore.Failure) {
            return VaultKey.Locked
        }
        val now = vault.document
        if (now?.kid == document.kid && now.vaultSalt == document.vaultSalt) return VaultKey.Open(keyring, document.kid, document.vaultSalt)
        // Another vault was put in its place meanwhile: whose key this is, nobody can say.
        keyring.close()
        return VaultKey.Locked
    }

    private companion object {
        /** How often the sidecar may change under a projection before the round gives up. */
        const val PROJECTION_ATTEMPTS = 5
    }
}
