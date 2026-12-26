package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.SyncEngineState.NeedsAttention.Cause
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.BlobSealer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import kotlin.math.min

/**
 * Keeps one library and one backend in step (`SyncEngine` in `SyncEngine.swift`).
 *
 * The engine knows no provider and no file format of the library; it owns the provider's
 * confirmed base and journal and the device's safety stop, and drives rounds in an order in
 * which any step may be the last. The parts:
 *
 * | | |
 * |---|---|
 * | [RoundRunner] | one round: push, fetch, merge, apply, confirm |
 * | [RemoteMerge] | the merge of a fetched batch; pure |
 * | [OwedCopies] | conflict copies an interrupted round left unfinished |
 * | [ScopeReconciler] | account and dataset, and the resets that change them |
 * | [ProtocolStore] | base and journal: durable first, then in memory |
 * | [HaltStore] | the state, and the stop in `state.json` |
 * | [RecoveryController] | the user's way out of a stop |
 *
 * ## Use
 *
 * Every function may be called from any thread; the engine moves to its confined dispatcher
 * itself. There is one round at a time: [sync] during a round returns at once.
 *
 * Cancelling the caller of [sync] ends the round at its next suspension and throws, as usual.
 * What the round has on disk by then is a state the next one goes on from. Call [close] when
 * the engine is replaced: it waits until the round has stopped touching the library. Only
 * then may the transport be shut down and another engine be opened on the same files.
 *
 * No text for the user comes from here; see [SyncEngineState].
 */
class SyncEngine private constructor(
    private val context: EngineContext,
    private val dispatchers: SyncEngineDispatchers,
    private val events: SyncEngineEvents,
    private val followUpRounds: Int,
    files: SyncEngineFiles,
    keyAdopted: (suspend () -> Unit)?,
) {
    private val halts = context.halts
    private val approvals = context.approvals
    private val deletionIntents = DeletionIntents(events)
    private val owedCopies = OwedCopies(context)
    private val rounds = RoundRunner(context, ScopeReconciler(context, owedCopies), owedCopies, deletionIntents, keyAdopted)
    private val recovery = RecoveryController(context, files.libraryQuarantineMarker, onReviewed = { consecutiveFailures = 0 })

    private val turn = Mutex()
    private var consecutiveFailures = 0
    private var runningRound: Job? = null
    private var isClosed = false

    val state: StateFlow<SyncEngineState> = halts.state.asStateFlow()

    /** The one thing the user can do about the stop shown now; `null` when there is none, or another engine is at it. */
    val recoveryAction: SyncRecoveryAction? get() = halts.recoveryAction

    /**
     * Another engine finished a recovery and may have replaced the transport's private state.
     * This engine does nothing any more; build a new one, with a new transport.
     */
    val requiresTransportRestart: Boolean get() = halts.requiresTransportRestart

    /**
     * The records the last round could not send as they are, for a screen to name. Sync goes on
     * without them and says [SyncEngineState.Idle]. Usually a snippet of this library; not when
     * the backend has a record that is too large. Empty until a round got as far as merging.
     */
    val heldRecords: StateFlow<Map<UUID, SyncHoldReason>> = context.held.asStateFlow()

    /** What the backend is known to hold, for diagnostics and tests. */
    val confirmedBase: SyncBase get() = context.base

    // The user's deletions

    /**
     * The user deleted [ids] in this app. Call it together with the change of the library: a
     * round that reads the library without knowing this publishes the deletion without the
     * user's mark, and other devices may then stop and ask. Any thread will do for a library
     * that fills in [SyncLibrarySnapshot.userDeletions]; for any other, only the confined
     * dispatcher, before anything can suspend.
     */
    fun noteUserDeletions(ids: Set<UUID>) = deletionIntents.note(ids)

    /** The user took deletions back. */
    fun cancelUserDeletions(ids: Set<UUID>) = deletionIntents.cancel(ids)

    // Rounds

    /**
     * Runs a round, and what directly follows from it: one more when the library changed
     * under the merge, and up to [Companion.PRODUCTION_FOLLOW_UP_ROUNDS] more while a round settled
     * something that newer changes were waiting behind.
     *
     * Does nothing while sync is stopped, while a round is running, or before the time of a
     * back-off, unless [bypassingBackoff] (the user asked).
     *
     * @return the state afterwards.
     */
    suspend fun sync(bypassingBackoff: Boolean = false): SyncEngineState = withContext(dispatchers.confined) {
        if (isClosed || state.value == SyncEngineState.Syncing) return@withContext state.value
        turn.withLock {
            if (!mayRun(bypassingBackoff)) return@withLock state.value
            val round = Job(currentCoroutineContext().job)
            runningRound = round
            try {
                withContext(round) { runRounds() }
            } catch (failure: CancellationException) {
                // Either the caller was cancelled, or `close` stopped the round for it.
                currentCoroutineContext().ensureActive()
            } finally {
                runningRound = null
                round.cancel()
            }
            state.value
        }
    }

    private suspend fun mayRun(bypassingBackoff: Boolean): Boolean {
        if (isClosed || halts.requiresTransportRestart) return false
        val current = state.value
        if (current is SyncEngineState.Halted) {
            // Another engine is recovering from this stop. Nothing else would tell when it is done.
            if (halts.durable?.recoveryClaim != null) halts.watchClaimed()
            return false
        }
        return bypassingBackoff || current !is SyncEngineState.Offline || context.now() >= current.retryAfter
    }

    private suspend fun runRounds() {
        halts.show(SyncEngineState.Syncing)
        var report = SyncRoundReport()
        try {
            var last = rounds.run().also { report += it }
            // Once: somebody who types without a pause must not keep the engine busy. The
            // scheduler comes back for the rest.
            if (last.retryNeeded) last = rounds.run().also { report += it }
            // The user's newest edit, or a conflict copy, may have waited behind an offer that is
            // settled only now. Leaving it for the next poll while saying "synced" would let the
            // other devices go on from the old version.
            var followUps = 0
            while (followUps < followUpRounds && last.settledOffers > 0 && last.retryableRejections == 0 &&
                last.waiting.isEmpty() && !last.retryNeeded && hasPendingChanges()
            ) {
                followUps += 1
                last = rounds.run().also { report += it }
            }
            // A reviewed deletion is over only now that all of it is durable.
            if (approvals.deletionReview?.let { halts.finish(it) } != false) {
                consecutiveFailures = 0
                halts.show(
                    if (last.waiting.isEmpty()) SyncEngineState.Idle(context.now()) else SyncEngineState.WaitingForVault(last.waiting.size),
                )
            }
        } catch (failure: Exception) {
            if (currentCoroutineContext().isActive) {
                // Also a stray `CancellationException`, such as a timeout inside the transport:
                // nobody cancelled this round, so it failed like any other.
                withContext(NonCancellable) { handle(failure) }
            } else {
                // Not a failure and no reason to back off. A stop that is still on disk stays in sight.
                halts.show(halts.durable?.let(::halted) ?: SyncEngineState.Disabled)
                currentCoroutineContext().ensureActive()
            }
        } finally {
            approvals.clear()
            events.roundFinished(report)
        }
    }

    private suspend fun hasPendingChanges(): Boolean = context.sendable().isNotEmpty()

    /**
     * Whether the journal holds something the backend has not accepted, also what cannot be sent
     * yet: the winner of a conflict waits until the copy of the other version has arrived. The
     * [heldRecords] do not count, since no round sends them, and neither does what the user did
     * after the last reading of the library. Waits for a running round.
     */
    suspend fun hasUnsentChanges(): Boolean = withContext(dispatchers.confined) { turn.withLock { context.hasUnsentChanges() } }

    private operator fun SyncRoundReport.plus(round: RoundOutcome) = SyncRoundReport(
        rounds = rounds + 1,
        uploaded = uploaded + round.uploaded,
        downloaded = downloaded + round.downloaded,
        merged = merged + round.merged,
        deferred = round.waiting.size,
        quarantined = quarantined + round.quarantined,
        fullResync = fullResync || round.fullResync,
        held = context.held.value.size,
    )

    private fun halted(halt: Halt) = SyncEngineState.Halted(halt.reason, halt.detail)

    // How a round ends that did not finish

    private suspend fun handle(failure: Exception) {
        val stop = when (failure) {
            is AlreadyHalted -> return
            is SafetyStop -> failure
            is LibrarySyncFailure -> failure.asStop()
            is SyncTransportFailure.AccountChanged -> SafetyStop(HaltReason.ACCOUNT_CHANGED, SyncHaltCode.ACCOUNT_CHANGED_DURING_ROUND)
            is SyncTransportFailure.CheckpointUnreadable ->
                SafetyStop(HaltReason.CHECKPOINT_UNREADABLE, SyncHaltCode.CHECKPOINT_UNREADABLE.detail("detail" to failure.detail))
            is SyncTransportFailure.RemoteDataReset ->
                SafetyStop(HaltReason.REMOTE_DATA_RESET, SyncHaltCode.REMOTE_DATA_RESET.detail("detail" to failure.detail))
            else -> null
        }
        if (stop != null) return halts.enter(stop.reason, stop.detail, stop.context)

        // The deletion the user is reviewing is still undecided, whatever else happened.
        approvals.deletionReview?.let { return halts.show(halted(it)) }
        when (failure) {
            is BackendRefusal -> halts.show(SyncEngineState.NeedsAttention(Cause.BackendRefused(failure.detail)))
            is SyncTransportFailure.PushUnsupported -> halts.show(SyncEngineState.NeedsAttention(Cause.PushUnsupported))
            is SyncTransportFailure.Rejected -> when (val rejection = failure.rejection) {
                is SyncRejection.AuthenticationRequired -> halts.show(SyncEngineState.NeedsAuthentication(rejection.detail))
                is SyncRejection.Permanent -> halts.show(SyncEngineState.NeedsAttention(Cause.BackendRefused(rejection.detail)))
                is SyncRejection.Conflict, is SyncRejection.RateLimited -> backOff()
            }
            else -> {
                if (failure !is SyncTransportFailure.Unreachable && failure !is ProtocolFileBusy) events.roundFailedUnexpectedly(failure)
                backOff()
            }
        }
    }

    /** 2, 4, 8 … seconds and never more than five minutes: mostly the network is back when the user is. */
    private fun backOff() {
        consecutiveFailures += 1
        var delay = 1.0
        repeat(min(consecutiveFailures, 30)) { delay *= 2 }
        halts.show(SyncEngineState.Offline(context.now() + min(delay, MAXIMUM_BACKOFF_SECONDS)))
    }

    // Stops

    /**
     * Performs [action] if it is the [recoveryAction] of the stop shown now, and otherwise
     * nothing. Waits for a running round. An action that replaces or deletes something allows
     * one attempt in the next [sync], which should follow at once.
     *
     * @return the state afterwards.
     */
    suspend fun performRecovery(action: SyncRecoveryAction): SyncEngineState = withContext(dispatchers.confined) {
        turn.withLock {
            if (!isClosed) recovery.perform(action)
            state.value
        }
    }

    /** Stops sync until the user looks at it. For the owner of the engine, which may know a reason the engine cannot see. */
    suspend fun halt(reason: HaltReason, detail: HaltDetail): SyncEngineState = withContext(dispatchers.confined) {
        turn.withLock {
            // The user agreed to something else, in another situation.
            approvals.clear()
            withContext(NonCancellable) { halts.enter(reason, detail) }
            state.value
        }
    }

    /**
     * Stops a running round and returns when it no longer touches anything. The engine cannot
     * be used afterwards. Harmless to repeat, and complete even when the caller is cancelled.
     */
    suspend fun close() {
        withContext(NonCancellable) {
            withContext(dispatchers.confined) {
                isClosed = true
                runningRound?.cancel()
                turn.withLock { halts.close() }
            }
        }
    }

    companion object {

        /** The longest ordinary chain: a conflict copy, and then the record it was split from. */
        const val PRODUCTION_FOLLOW_UP_ROUNDS = 2

        private const val MAXIMUM_BACKOFF_SECONDS = 300.0

        /**
         * Reads the provider's files and the stop an earlier launch left, and returns the
         * engine for them. A damaged file is not an error here: the engine starts stopped.
         *
         * @param claimOwners the one instance of this process launch.
         * @param followUpRounds see [sync]; a test that looks at single rounds passes 0.
         * @param keyAdopted given when [sealer] has another key than the last engine on these
         *   files. The first round that gets so far stages everything to be sealed again, and then
         *   calls this to have it written down.
         * @param now seconds since 2001.
         */
        suspend fun open(
            transport: SyncTransport,
            library: SyncLibraryAccess,
            sealer: BlobSealer,
            files: SyncEngineFiles,
            deviceId: String,
            claimOwners: RecoveryClaimOwners,
            dispatchers: SyncEngineDispatchers,
            events: SyncEngineEvents = SyncEngineEvents.None,
            followUpRounds: Int = PRODUCTION_FOLLOW_UP_ROUNDS,
            keyAdopted: (suspend () -> Unit)? = null,
            now: () -> Double = AppleTime::now,
        ): SyncEngine = withContext(dispatchers.confined) {
            val store = ProtocolStore(files, dispatchers.background, events, library::retainConflictPrerequisiteInstallReceipts)
            val halts = HaltStore(files, dispatchers.background, events, claimOwners, deviceId, now)
            val context = EngineContext(
                transport, library, sealer, deviceId, now, dispatchers.background, store, halts, Approvals(),
            )
            val engine = SyncEngine(context, dispatchers, events, followUpRounds, files, keyAdopted)
            val pair = store.load()
            if (pair is ProtocolStore.Pair.Broken) halts.show(SyncEngineState.Halted(pair.reason, pair.detail))
            halts.load()
            engine.recovery.reassertLibraryQuarantine()
            engine
        }
    }
}
