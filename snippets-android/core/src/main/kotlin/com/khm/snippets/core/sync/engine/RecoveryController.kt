package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * The user's way out of a stop (`SyncEngine.performRecovery`).
 *
 * An action is accepted only while it is the action of the exact stop on disk, so a stale
 * button can never clear a newer one. Actions that destroy or replace something do nothing
 * here: they leave the stop on disk, claimed by this engine, and allow exactly one attempt
 * in the next round.
 */
internal class RecoveryController(
    private val context: EngineContext,
    private val marker: LibraryQuarantineMarker,
    private val onReviewed: () -> Unit,
) {
    private val halts get() = context.halts
    private val store get() = context.store
    private val approvals get() = context.approvals

    suspend fun perform(action: SyncRecoveryAction) {
        val shown = halts.state.value as? SyncEngineState.Halted ?: return
        if (halts.recoveryAction != action) return
        if (action == SyncRecoveryAction.RECLAIM_RECOVERY) return reclaim()

        // Damage that happened since the engine was built counts too, so both files are read
        // whatever the stop was about.
        val pair = store.load()
        if (pair is ProtocolStore.Pair.Broken) return halts.show(SyncEngineState.Halted(pair.reason, pair.detail))

        if (action == SyncRecoveryAction.CHECK_AGAIN &&
            (halts.durable?.recoveryContext == RecoveryContext.LocalLibraryQuarantine || isMarked())
        ) {
            return recoverLibrary(isSyncEstablished = pair is ProtocolStore.Pair.Present)
        }

        val halt = halts.durable
        if (halt != null && halt.reason != shown.reason) {
            // What was reviewed is repaired. The stop on disk is another one. (Swift clears it.)
            return halts.showDurable()
        }
        when (action) {
            SyncRecoveryAction.APPLY_REMOTE_DELETIONS -> {
                val facts = halt?.recoveryContext as? RecoveryContext.MassDeletion ?: return halts.showDurable(HaltProblem.REVIEW_OUTDATED)
                if (!claim(halt)) return
                approvals.deletion = facts
                approvals.deletionInFlight = halts.durable
                resume()
            }
            SyncRecoveryAction.USE_CURRENT_ACCOUNT -> allowReset(halt, shown, Approvals.Reset.ACCOUNT)
            SyncRecoveryAction.REPAIR_CHECKPOINT -> allowReset(halt, shown, Approvals.Reset.CHECKPOINT)
            SyncRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE -> allowReset(halt, shown, Approvals.Reset.REMOTE_DATA)
            SyncRecoveryAction.REFRESH_DELETION_REVIEW -> refreshDeletionReview(halt)
            SyncRecoveryAction.RETRY_SYNC, SyncRecoveryAction.CHECK_AGAIN ->
                if (halts.replace(halt, null, HaltProblem.NOT_CLEARED) != HaltStore.Replaced.REFUSED) resume()
            SyncRecoveryAction.RECLAIM_RECOVERY -> Unit
        }
    }

    private fun resume() {
        onReviewed()
        halts.show(SyncEngineState.Idle(lastSync = null))
    }

    private suspend fun isMarked(): Boolean = context.compute { marker.exists() }

    /** Takes [halt] for this engine, on disk. A second engine then reads another stop and cannot allow the same thing again. */
    private suspend fun claim(halt: Halt): Boolean = when (halts.replace(halt, halts.claimed(halt), HaltProblem.NOT_CLEARED)) {
        HaltStore.Replaced.DONE -> true
        HaltStore.Replaced.REFUSED -> false
        HaltStore.Replaced.CLEARED -> {
            // Somebody else did this already, with a transport of their own.
            halts.requireTransportRestart()
            false
        }
    }

    private suspend fun allowReset(halt: Halt?, shown: SyncEngineState.Halted, reset: Approvals.Reset) {
        // The reset may only start under a stop that would survive a crash. Try once more to
        // have one; the user then reviews that. (Swift stays where it is until a restart.)
        if (halt == null) return halts.enter(shown.reason, shown.detail)
        if (!claim(halt)) return
        approvals.reset = reset
        resume()
    }

    /** A deletion stop without exact facts allows one look at the backend and nothing else. It stays on disk meanwhile. */
    private suspend fun refreshDeletionReview(halt: Halt?) {
        if (halt == null) return halts.enter(HaltReason.MASS_DELETION, SyncHaltCode.MASS_DELETION.detail())
        when (halts.replace(halt, halt, HaltProblem.NOT_CLEARED)) {
            HaltStore.Replaced.DONE -> {
                approvals.deletionRefresh = halts.durable
                resume()
            }
            HaltStore.Replaced.CLEARED -> resume()
            HaltStore.Replaced.REFUSED -> Unit
        }
    }

    /** Frees a stop whose owner died with an earlier launch. What it was about has to be confirmed again. */
    private suspend fun reclaim() {
        val claimed = halts.durable ?: return
        when (halts.replace(claimed, claimed.withoutClaim(), HaltProblem.NOT_CLEARED)) {
            HaltStore.Replaced.DONE -> halts.showDurable()
            HaltStore.Replaced.CLEARED -> halts.requireTransportRestart()
            HaltStore.Replaced.REFUSED -> Unit
        }
    }

    /**
     * Check Again after the damaged `snippets.json` was put aside and another one took its
     * place. The new library may be incomplete, so nothing it lacks may become a deletion:
     * the base gets a fence that says so, durable before the stop is cleared, and the stop is
     * cleared before the marker goes. A crash anywhere in between finds the marker, and the
     * same review goes on under the id it holds.
     */
    private suspend fun recoverLibrary(isSyncEstablished: Boolean) {
        val reviewed: Map<UUID, SyncEnvelope>
        try {
            reviewed = context.library.reviewRecoveredLibrary(store.knowledge())
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return quarantined(SyncHaltCode.LIBRARY_STILL_UNREADABLE)
        }
        try {
            // A device that never synced has no ancestor to protect, and gets no protocol files here.
            if (isSyncEstablished) {
                val resumed = context.base.resumableReviewId
                val reviewId = context.compute { marker.write(resumed) }
                store.persist(context.compute { context.base.reviewingRecoveredPrimary(reviewed, reviewId) })
            }
            val halt = halts.durable
            if (halt?.recoveryContext == RecoveryContext.LocalLibraryQuarantine &&
                halts.replace(halt, null, HaltProblem.NOT_CLEARED) == HaltStore.Replaced.REFUSED
            ) {
                // Another stop that is not about the library waits until this is done.
                val other = halts.durable
                if (other == null || other.recoveryContext == RecoveryContext.LocalLibraryQuarantine) return
            }
            context.compute { marker.removeDurably() }
            context.library.finalizeRecoveredLibraryReview()
        } catch (failure: CancellationException) {
            throw failure
        } catch (_: Exception) {
            return quarantined(SyncHaltCode.LIBRARY_RECOVERY_NOT_FINISHED)
        }
        if (halts.durable != null) halts.showDurable() else resume()
    }

    /**
     * Stops for the damaged library. Another stop on disk is only covered, never replaced: the
     * marker already makes this one survive, and the other has not been reviewed.
     */
    private suspend fun quarantined(code: SyncHaltCode) {
        val other = halts.durable
        if (other != null && other.recoveryContext != RecoveryContext.LocalLibraryQuarantine) {
            halts.show(SyncEngineState.Halted(HaltReason.LOCAL_LIBRARY_QUARANTINED, code.detail()))
        } else {
            halts.enter(HaltReason.LOCAL_LIBRARY_QUARANTINED, code.detail(), RecoveryContext.LocalLibraryQuarantine)
        }
    }

    /**
     * Shows the stop of a quarantined library again when `state.json` was lost and only the
     * marker is left (`reassertPrimaryLibraryQuarantine`).
     */
    suspend fun reassertLibraryQuarantine() {
        if (!isMarked()) return
        val shown = halts.state.value as? SyncEngineState.Halted
        if (shown?.reason == HaltReason.SCHEMA_TOO_NEW || halts.durable?.recoveryContext == RecoveryContext.LocalLibraryQuarantine) return
        quarantined(SyncHaltCode.LIBRARY_QUARANTINED)
    }
}
