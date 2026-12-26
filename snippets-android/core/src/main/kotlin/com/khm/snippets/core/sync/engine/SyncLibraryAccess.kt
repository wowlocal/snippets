package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.projection.PrimaryState
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/**
 * The library as the engine reads and writes it (`SyncLibraryAccess` in `SyncEngine.swift`).
 * The engine never touches `snippets.json` or `vault.json` itself, so the whole loop also
 * runs over plain values in tests.
 *
 * ## Threads and time
 *
 * The engine calls every method on its confined dispatcher ([SyncEngineDispatchers]), the
 * one on which the app changes its library. A method suspends only to move blocking or
 * CPU-bound work elsewhere, and returns to the caller's dispatcher as any main-safe
 * suspending function does.
 *
 * ## Changing the library
 *
 * [applyRemote], [resolveConflictCarriers], [materializeConflictPrerequisites] and
 * [retainConflictPrerequisiteInstallReceipts] each change the library in **one**
 * transaction, durable when they return, or not at all when they throw. They are called
 * where the round cannot be cancelled. A failure says that nothing changed; if a write
 * failed so that this is not known, that is still the right answer, because the engine
 * treats both like a process that died there.
 *
 * The projection sidecar is a file of its own. Write it **after** the library, in the same
 * call, from what was applied (`ProjectionSidecar.afterApplying`), and in [snapshot] whenever
 * the projection changed it. Never before: it would describe records that are not there. The
 * process may die between the two writes; the engine then finds the missing half in the
 * journal ([SyncJournal.arrivals]), in [SyncLibrarySnapshot.departedConflictCopyIds] and in
 * [SyncLibrarySnapshot.departed].
 *
 * What an apply writes is not a local change: it must not reach the coordinator as one, or
 * every round would start the next.
 *
 * ## Failures
 *
 * `LibrarySyncFailure` stops sync until the user looks at it. Anything else (the library
 * lock is taken, a file cannot be written) ends the round, and the next one tries again.
 */
interface SyncLibraryAccess {

    /**
     * Whether this library can turn a sealed losing version inside a record into a record
     * of its own. The app's can. A value-only library cannot: the engine then leaves such
     * versions where they are.
     */
    val supportsSecureConflictMaterialization: Boolean get() = false

    /**
     * Everything syncable, ordinary and secure, with what primary storage holds for it.
     *
     * **The library must be read before the first suspension.** The result is the library
     * at the moment of the call: the engine notes which deletions the user has asked for
     * just before it, and a read that happens later would show a deletion whose request it
     * does not know. `withContext(io) { store.read() }` breaks this; take the values
     * first, then move the projection of them to another thread. A library that is not
     * confined to the caller's thread cannot promise this. It reads the requested deletions in
     * the same instant instead, and returns them as [SyncLibrarySnapshot.userDeletions].
     *
     * @param agreedBase the confirmed base overlaid with the journal. Use it instead of
     *   reading `base.json`: it holds what the running engine knows was accepted.
     */
    suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot

    /**
     * Verifies and adopts a primary library that was restored while the damaged one is
     * quarantined, and returns its projection. Only the user's Check Again gets here; an
     * ordinary [snapshot] of a quarantined library must fail.
     */
    suspend fun reviewRecoveredLibrary(agreedBase: SyncBase): Map<UUID, SyncEnvelope> = snapshot(agreedBase).envelopes

    /** The review is durable and its marker gone: the library may be edited again. */
    suspend fun finalizeRecoveredLibraryReview() {}

    /**
     * Partitions a merged batch by what this device can file, before the deletion guard
     * counts it. Changes nothing, so the engine may ask again for a batch it did not apply.
     *
     * A record may be larger than one that can be sent ([SyncHoldReason]); it is filed as any other.
     */
    suspend fun prepareRemote(envelopes: List<SyncEnvelope>): RemoteClassification

    /**
     * Seals the copies of the losing versions [envelopes] carry. The engine makes these
     * exact bytes durable in the journal before it asks for them to be installed. Empty
     * while the vault is locked.
     */
    suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>): List<SyncEnvelope> = emptyList()

    /** Applies [batch] if the library still holds what [RemoteBatch.expectedPrimary] says. */
    suspend fun applyRemote(batch: RemoteBatch): ApplyOutcome

    /**
     * Removes exactly the named losing versions from the latest state of their records and
     * leaves everything else. A resolution whose record no longer holds them does nothing.
     */
    suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>): ApplyOutcome =
        applyRemote(RemoteBatch(resolutions.map { it.resolvedEnvelope }))

    /**
     * Installs sealed copies the journal holds and the library lacks, and what the user has
     * done to them since. The sources are not applied.
     */
    suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery): ApplyOutcome =
        ApplyOutcome(deferredIds = recovery.sources.map { it.id })

    /**
     * Drops the install receipts of every copy that is not in [ids]. Called only after the
     * journal that keeps exactly these was made durable. A receipt that stays longer is
     * harmless; one that goes too early turns a deletion into a copy to install again.
     */
    suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) {}
}

/** One reading of the library (`SyncLibrarySnapshot`). */
class SyncLibrarySnapshot(
    /** Every live record, by id. */
    val envelopes: Map<UUID, SyncEnvelope>,
    /**
     * Copy id to the envelope hash of the sealed conflict copy that reached this device's
     * vault file. Empty for a library without a vault.
     */
    val installedConflictPrerequisiteHashes: Map<UUID, String> = emptyMap(),
    /**
     * Ordinary conflict copies that were in this library once and are gone. The projection
     * sidecar remembers them (`ProjectionSidecar.replacedBy`); its tombstones are these. When
     * the process died right after a merge was applied, nothing else can tell a copy the user
     * has deleted since from one that never arrived.
     */
    val departedConflictCopyIds: Set<UUID> = emptySet(),
    /**
     * The records the projection sidecar still holds alive and the library does not, as they were
     * last. The next reading does not have them any more. They prove which version the user has
     * deleted when the process died before the base knew it.
     */
    val departed: Map<UUID, SyncEnvelope> = emptyMap(),
    /**
     * The deletions the user had asked for when this was read, or `null` when the reading was
     * made before the first suspension and the engine's own note is exact.
     */
    val userDeletions: Set<UUID>? = null,
    /**
     * The `kid` of the vault this reading found, open or locked; `null` when this device has
     * none. The engine keeps a sealed losing version for later only if it is of this vault, so
     * there is no default: a library that forgot to say would lose those of a locked vault.
     */
    val vaultKeyId: String?,
    private val primaryStates: (UUID) -> PrimaryState,
) {
    /** What primary storage holds for [id]: the token an apply compares again. */
    fun primaryState(id: UUID): PrimaryState = primaryStates(id)

    override fun toString(): String = "SyncLibrarySnapshot(envelopes=${envelopes.size})"

    companion object {
        /** For a library that has nothing but envelopes. */
        fun ofValues(envelopes: Map<UUID, SyncEnvelope>): SyncLibrarySnapshot =
            SyncLibrarySnapshot(envelopes, vaultKeyId = null) { id -> envelopes[id]?.let(PrimaryState::Projected) ?: PrimaryState.Absent }
    }
}

/** A batch partitioned by what this device can file (`RemoteClassification`). */
class RemoteClassification(
    val applicable: List<SyncEnvelope>,
    /** They wait, for a vault or for its key. The engine offers them again. */
    val deferredIds: List<UUID> = emptyList(),
    /** Sealed for another vault. Waiting cannot help; the engine applies the rest and stops. */
    val incompatibleVaultIds: List<UUID> = emptyList(),
) {
    override fun toString(): String =
        "RemoteClassification(applicable=${applicable.size}, deferred=${deferredIds.size}, incompatible=${incompatibleVaultIds.size})"
}

/** What [SyncLibraryAccess.applyRemote] has to file in one transaction. */
class RemoteBatch(
    /** The applicable part of a classified batch, tombstones included. */
    val envelopes: List<SyncEnvelope>,
    /**
     * What the library held, when the merge was made, for every record the batch can touch:
     * its own ids and the ids of the conflict copies it brings. If any of them holds
     * something else now, nothing is applied and every id is reported to be tried again.
     */
    val expectedPrimary: Map<UUID, PrimaryState> = emptyMap(),
    /**
     * What the user has done to a conflict copy whose first version still has to be
     * published. Applied right after that first version is installed; never confirmation.
     */
    val heldConflictCopyIntents: Map<UUID, SyncEnvelope> = emptyMap(),
    /** The frozen copies of the losing versions in [envelopes]. */
    val preparedConflictCopyEvidence: List<SyncEnvelope> = emptyList(),
) {
    override fun toString(): String = "RemoteBatch(${envelopes.size})"
}

/** What an apply managed to do (`ApplyOutcome`). */
class ApplyOutcome(
    /** Records that changed on this device. */
    val changedIds: List<UUID> = emptyList(),
    /** Records that could not be filed yet and have to be offered again. */
    val deferredIds: List<UUID> = emptyList(),
    val incompatibleVaultIds: List<UUID> = emptyList(),
    /** The library changed since the merge was made. Nothing was applied; merge again. */
    val retryIds: List<UUID> = emptyList(),
) {
    /** Whether everything that was asked for is in the library. */
    val isComplete: Boolean get() = deferredIds.isEmpty() && incompatibleVaultIds.isEmpty() && retryIds.isEmpty()

    override fun toString(): String =
        "ApplyOutcome(changed=${changedIds.size}, deferred=${deferredIds.size}, incompatible=${incompatibleVaultIds.size}, " +
            "retry=${retryIds.size})"

    companion object {
        val NOTHING: ApplyOutcome = ApplyOutcome()
    }
}
