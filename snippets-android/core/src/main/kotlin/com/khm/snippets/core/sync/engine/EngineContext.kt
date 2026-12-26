package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.sameVersion
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import java.util.UUID

/** What the parts of one engine share. Confined to the engine's dispatcher. */
internal class EngineContext(
    val transport: SyncTransport,
    val library: SyncLibraryAccess,
    val sealer: BlobSealer,
    val deviceId: String,
    val now: () -> Double,
    val background: CoroutineDispatcher,
    val store: ProtocolStore,
    val halts: HaltStore,
    val approvals: Approvals,
) {
    /** See [SyncEngine.heldRecords]. */
    val held = MutableStateFlow<Map<UUID, SyncHoldReason>>(emptyMap())

    val base: SyncBase get() = store.base
    val journal: SyncJournal get() = store.journal

    /** Pure work on immutable values. Cancelling it loses nothing. */
    suspend fun <T> compute(work: () -> T): T = withContext(background) { work() }

    /** [compute] on the conflict graph: a contradiction stops sync before anything is applied. */
    suspend fun <T> computeGraph(code: SyncHaltCode = SyncHaltCode.CONFLICT_GRAPH_CONTRADICTED, work: () -> T): T = compute {
        graph(code, work)
    }

    /** What the journal wants to publish and a backend may take. */
    suspend fun sendable(): List<SyncEnvelope> =
        compute { journal.pending(base).filterNot(ConflictCopies::exceedsWireBudget) }

    /**
     * The records this device has something to send of and cannot.
     *
     * @param known what the round holds back for another reason. More can wait behind it.
     */
    suspend fun heldBack(known: Map<UUID, SyncHoldReason> = emptyMap()): Map<UUID, SyncHoldReason> = compute {
        val unsent = journal.entries.values.map { it.desired }.filter { !it.deleted && !sameVersion(it, base.envelope(it.id)) }
        val held = HashMap(known)
        for (envelope in unsent) if (RemoteMerge.isTooLargeToSend(envelope)) held.putIfAbsent(envelope.id, SyncHoldReason.RECORD_TOO_LARGE)
        if (held.isEmpty()) return@compute held

        // First the copies of a conflict go out, then its source, and then what became of the
        // copies since. One that is too large keeps the others back, also over several conflicts.
        val unsentIds = unsent.mapTo(HashSet()) { it.id }
        do {
            val before = held.size
            for ((sourceId, edge) in journal.conflictDependencies) {
                val copies = edge.requirements.values
                if (sourceId !in held && copies.none { !it.isAccepted && it.copyId in held }) continue
                for (id in copies.map { it.copyId } + sourceId) if (id in unsentIds) held.putIfAbsent(id, SyncHoldReason.CONFLICT_TOO_LARGE)
            }
        } while (held.size > before)
        held
    }

    /** Whether the journal has something for the backend that is not [heldBack], and nothing held is in front of it. */
    suspend fun hasUnsentChanges(): Boolean {
        val held = heldNow()
        return compute { journal.entries.keys.any { it !in held } || journal.conflictDependencies.keys.any { it !in held } }
    }

    /** [heldBack] and what the backend refused for its size, with every record that is behind one of them. */
    private suspend fun heldNow(): Set<UUID> {
        val held = HashSet(heldBack().keys + held.value.keys)
        do {
            val before = held.size
            for ((sourceId, edge) in journal.conflictDependencies) {
                val copies = edge.requirements.values
                // The source also when it is confirmed as it is and only goes out once more, without the losing version.
                if (copies.any { !it.isAccepted && it.copyId in held }) held += sourceId
                // What became of a copy since, also its deletion, goes out after the source.
                if (sourceId in held) copies.filter { it.isAccepted }.mapTo(held) { it.copyId }
            }
        } while (held.size > before)
        return held
    }

    /**
     * Whether something [round] knew of, or made of what it fetched, is neither confirmed nor held,
     * whatever the backend answered. What the user did since is not meant: the next round has its
     * own time.
     */
    suspend fun isLeftOver(round: RoundOutcome): Boolean {
        val held = heldNow()
        return compute {
            journal.entries.values.map { it.desired }.any {
                it.id !in held && (it.id in round.refused || it.id in round.changed || sameVersion(it, round.known[it.id]))
            } || journal.conflictDependencies.any { (sourceId, edge) -> sourceId !in held && isUnfinished(sourceId, edge) }
        }
    }

    /**
     * Whether a copy of the conflict has not arrived, or its source still goes out without the losing
     * version. An edge whose source nobody has any more waits for nothing this device could send.
     */
    private fun isUnfinished(sourceId: UUID, edge: SyncJournal.ConflictDependency): Boolean =
        !edge.copiesAccepted || journal.entry(sourceId) != null || base.envelope(sourceId) != null

    /** The library as it is now, projected against everything the journal knows. */
    suspend fun readLibrary(): SyncLibrarySnapshot = library.snapshot(store.knowledge()).also { noteChangedArrivals(it) }

    /** Writes down what only [reading] can tell. An incomplete library proves nothing. */
    suspend fun noteChangedArrivals(reading: SyncLibrarySnapshot) {
        if (journal.arrivals.isEmpty() || base.requiresNonDestructiveLibraryMerge) return
        val noted = computeGraph { journal.notingChangedArrivals(reading.envelopes, reading.lastSeen, base, deviceId, now()) }
        if (noted !== journal) store.persist(noted)
    }

    /** The conflict graph brought up to date with [reading]. Every reading goes through here before anything is concluded from it. */
    fun SyncJournal.graphReconciledWith(reading: SyncLibrarySnapshot, acceptedSources: Set<UUID> = emptySet()): SyncJournal =
        releasingUnsealableVersions(reading.vaultKeyId)
            .notingCopiesInLibrary(reading.departedConflictCopyIds)
            .reconcileDependencies(reading.envelopes, base, acceptedSources, library.supportsSecureConflictMaterialization)

    /** [graphReconciledWith], and then ordinary intent. */
    fun SyncJournal.reconciledWith(
        reading: SyncLibrarySnapshot,
        acceptedSources: Set<UUID> = emptySet(),
        deletionIntents: Set<UUID> = emptySet(),
    ): SyncJournal = graphReconciledWith(reading, acceptedSources).reconcile(reading.envelopes, base, deviceId, now(), deletionIntents)

    /** Reads the library and folds it into the journal as [change] leaves it, which becomes the durable one. */
    suspend fun reconcileJournal(acceptedSources: Set<UUID> = emptySet(), change: (SyncJournal) -> SyncJournal = { it }): SyncLibrarySnapshot {
        val reading = readLibrary()
        store.persist(computeGraph { change(journal).reconciledWith(reading, acceptedSources) })
        return reading
    }
}

internal inline fun <T> graph(code: SyncHaltCode, work: () -> T): T = try {
    work()
} catch (failure: MergeFailure) {
    throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, code, failure)
} catch (failure: CanonicalJson.Failure) {
    throw SafetyStop(HaltReason.LOCAL_LIBRARY_QUARANTINED, code, failure)
}

/**
 * What the user has just allowed. Each is good for the one round that follows and lives in
 * memory only: after a crash the stop is still on disk and asks again.
 */
internal class Approvals {

    enum class Reset(val reason: HaltReason, val notFinished: SyncHaltCode) {
        ACCOUNT(HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_RESET_NOT_FINISHED),
        CHECKPOINT(HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.CHECKPOINT_RESET_NOT_FINISHED),
        REMOTE_DATA(HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_RESET_NOT_FINISHED),
    }

    /** Taken before the reset begins, so a reset that fails has to be reviewed again. */
    var reset: Reset? = null

    /** The exact deletion batch that may be applied. Taken before the apply. */
    var deletion: RecoveryContext.MassDeletion? = null

    /**
     * The stop [deletion] was approved for. It stays on disk until all that was fetched is
     * applied and durable; otherwise a crash halfway would leave a smaller rest that no longer stops.
     */
    var deletionInFlight: Halt? = null

    /** An old stop without exact facts is being looked at again. This allows no deletion at all. */
    var deletionRefresh: Halt? = null

    /** The deletion stop that belongs to the round now running, whatever is allowed about it. */
    val deletionReview: Halt? get() = deletionInFlight ?: deletionRefresh

    fun finishDeletion() {
        deletion = null
        deletionInFlight = null
        deletionRefresh = null
    }

    fun clear() {
        reset = null
        finishDeletion()
    }
}
