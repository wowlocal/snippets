package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.merge.MergeFailure
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CoroutineDispatcher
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
    val base: SyncBase get() = store.base
    val journal: SyncJournal get() = store.journal

    /** Pure work on immutable values. Cancelling it loses nothing. */
    suspend fun <T> compute(work: () -> T): T = withContext(background) { work() }

    /** [compute] on the conflict graph: a contradiction stops sync before anything is applied. */
    suspend fun <T> computeGraph(code: SyncHaltCode = SyncHaltCode.CONFLICT_GRAPH_CONTRADICTED, work: () -> T): T = compute {
        graph(code, work)
    }

    /** The library as it is now, projected against everything the journal knows. */
    suspend fun readLibrary(): SyncLibrarySnapshot = library.snapshot(store.knowledge())

    /** The conflict graph brought up to date with [reading]. Every reading goes through here before anything is concluded from it. */
    fun SyncJournal.graphReconciledWith(reading: SyncLibrarySnapshot, acceptedSources: Set<UUID> = emptySet()): SyncJournal =
        notingCopiesInLibrary(reading.departedConflictCopyIds)
            .reconcileDependencies(reading.envelopes, base, acceptedSources, library.supportsSecureConflictMaterialization)

    /** [graphReconciledWith], and then ordinary intent. */
    fun SyncJournal.reconciledWith(
        reading: SyncLibrarySnapshot,
        acceptedSources: Set<UUID> = emptySet(),
        deletionIntents: Set<UUID> = emptySet(),
    ): SyncJournal = graphReconciledWith(reading, acceptedSources).reconcile(reading.envelopes, base, deviceId, now(), deletionIntents)

    /** Reads the library and folds it into [from], which becomes the durable journal. */
    suspend fun reconcileJournal(from: SyncJournal = journal, acceptedSources: Set<UUID> = emptySet()): SyncLibrarySnapshot {
        val reading = readLibrary()
        store.persist(computeGraph { from.reconciledWith(reading, acceptedSources) })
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
     * The stop [deletion] was approved for. It stays on disk until the whole round is
     * durable; otherwise a crash halfway would leave a smaller rest that no longer stops.
     */
    var deletionInFlight: Halt? = null

    /** An old stop without exact facts is being looked at again. This allows no deletion at all. */
    var deletionRefresh: Halt? = null

    /** The deletion stop that belongs to the round now running, whatever is allowed about it. */
    val deletionReview: Halt? get() = deletionInFlight ?: deletionRefresh

    fun clear() {
        reset = null
        deletion = null
        deletionInFlight = null
        deletionRefresh = null
    }
}
