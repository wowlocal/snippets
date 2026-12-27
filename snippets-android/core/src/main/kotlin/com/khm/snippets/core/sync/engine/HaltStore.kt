package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.HaltUpdateResult
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.state.RecoveryContext
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateLoad
import com.khm.snippets.core.sync.engine.SyncEngineEvents.StorageArea
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext

/**
 * The engine's state, and the safety stop behind it in `state.json`.
 *
 * [durable] is the exact stop this engine last read or wrote. It is a compare-and-swap
 * token: recovery replaces or clears only that one, never a newer stop another engine wrote.
 *
 * Confined to the engine's dispatcher; [state] and [durable] may be read from anywhere.
 */
internal class HaltStore(
    private val files: SyncEngineFiles,
    private val background: CoroutineDispatcher,
    private val events: SyncEngineEvents,
    private val owners: RecoveryClaimOwners,
    private val deviceId: String,
    private val now: () -> Double,
) {
    val state = MutableStateFlow<SyncEngineState>(SyncEngineState.Disabled)

    val ownerId = owners.register()

    @Volatile
    var durable: Halt? = null
        private set

    /** Another engine finished a recovery this one was watching; its transport may have been reset under this one. */
    @Volatile
    var requiresTransportRestart = false
        private set

    fun show(next: SyncEngineState) {
        state.value = next
    }

    private fun show(halt: Halt, problem: HaltProblem? = null) = show(SyncEngineState.Halted(halt.reason, halt.detail, problem))

    /** Shows the stop on disk again. */
    fun showDurable(problem: HaltProblem? = null) {
        durable?.let { show(it, problem) }
    }

    /** Reads the stop an earlier launch, or another engine, left. */
    suspend fun load() {
        when (val loaded = withContext(background) { files.state.load() }) {
            is SyncStateLoad.Loaded -> loaded.state.halt?.let {
                durable = it
                show(it)
            }
            is SyncStateLoad.Unsupported -> showUnsupported(loaded.version)
            is SyncStateLoad.Fresh ->
                // The file may have held a stop. It is rebuilt from whatever caused it.
                if (loaded.cause != SyncStateLoad.Fresh.Cause.Missing) events.storageFailed(StorageArea.STATE, null)
        }
    }

    private fun showUnsupported(version: Long) {
        durable = null
        show(SyncEngineState.Halted(HaltReason.SCHEMA_TOO_NEW, SyncHaltCode.STATE_SCHEMA_UNSUPPORTED.detail("version" to version)))
    }

    /** The one action that may be offered now. */
    val recoveryAction: SyncRecoveryAction?
        get() {
            val halted = state.value as? SyncEngineState.Halted ?: return null
            val halt = durable
            // A stop that is only shown (an unreadable protocol file, the damaged library over
            // another stop) has the action of its reason.
            if (halt == null || halt.reason != halted.reason) {
                return if (halted.reason == HaltReason.MASS_DELETION) SyncRecoveryAction.REFRESH_DELETION_REVIEW else halted.reason.recoveryAction
            }
            return halt.recoveryAction { owners.disposition(it, ownerId) }
        }

    /** [halt] as an attempt that this engine owns. */
    fun claimed(halt: Halt): Halt = halt.claimedBy(owners.newClaim(ownerId))

    // Changing the stop on disk

    /** What became of a [replace]. Everything but [Done] and [Cleared] is already shown. */
    enum class Replaced { DONE, CLEARED, REFUSED }

    /**
     * Replaces [expecting] by [halt] on disk, and [durable] with it.
     *
     * @param problem what to show when the file could not be changed; the shown reason and
     *   detail stay.
     */
    suspend fun replace(expecting: Halt?, halt: Halt?, problem: HaltProblem): Replaced =
        when (val result = write(expecting, halt)) {
            is HaltUpdateResult.Written -> {
                durable = result.halt
                Replaced.DONE
            }
            is HaltUpdateResult.Cleared -> {
                durable = null
                Replaced.CLEARED
            }
            is HaltUpdateResult.Superseded -> {
                durable = result.newer
                show(result.newer)
                Replaced.REFUSED
            }
            is HaltUpdateResult.Unsupported -> {
                showUnsupported(result.version)
                Replaced.REFUSED
            }
            is HaltUpdateResult.Failed -> {
                val shown = state.value as? SyncEngineState.Halted
                if (shown != null) show(shown.copy(problem = problem)) else expecting?.let { show(it, problem) }
                Replaced.REFUSED
            }
        }

    private suspend fun write(expecting: Halt?, halt: Halt?): HaltUpdateResult = withContext(NonCancellable) {
        withContext(background) {
            files.state.updateHalt(files.lockTimeoutMillis, halt, expecting) { SyncState.fresh(deviceId) }
        }.also { if (it is HaltUpdateResult.Failed) events.storageFailed(StorageArea.STATE, null) }
    }

    /**
     * Stops sync, durably. If the stop cannot be saved it holds in this process, and the app
     * is told to switch sync off by its own means.
     */
    suspend fun enter(reason: HaltReason, detail: HaltDetail, context: RecoveryContext? = null) {
        val halt = Halt(reason, detail, now(), context)
        var result = write(durable, halt)
        if (result is HaltUpdateResult.Cleared) {
            // Somebody finished the recovery of the old stop meanwhile. This one is news all
            // the same. (Swift drops it here and finds it again in the next round.)
            durable = null
            result = write(null, halt)
        }
        when (result) {
            is HaltUpdateResult.Written -> {
                durable = halt
                show(halt)
            }
            is HaltUpdateResult.Superseded -> {
                durable = result.newer
                show(result.newer)
            }
            is HaltUpdateResult.Unsupported -> showUnsupported(result.version)
            is HaltUpdateResult.Cleared, is HaltUpdateResult.Failed -> {
                events.safetyHaltNotSaved()
                show(halt, HaltProblem.NOT_SAVED)
            }
        }
    }

    /**
     * Clears [reviewed], the stop whose recovery is now complete and durable.
     *
     * @return `false` when another stop is shown instead: a newer one, or the same one because
     *   it could not be cleared.
     */
    suspend fun finish(reviewed: Halt): Boolean = when (val result = write(reviewed, null)) {
        is HaltUpdateResult.Written, is HaltUpdateResult.Cleared -> {
            durable = null
            true
        }
        is HaltUpdateResult.Superseded -> {
            durable = result.newer
            show(result.newer)
            false
        }
        is HaltUpdateResult.Unsupported -> {
            showUnsupported(result.version)
            false
        }
        is HaltUpdateResult.Failed -> {
            events.safetyHaltNotSaved()
            show(reviewed, HaltProblem.NOT_CLEARED_AFTER_RECOVERY)
            false
        }
    }

    /**
     * A stop another live engine is working on: looks whether it is done. Nothing is written
     * unless the stop on disk is still the one this engine knows.
     */
    suspend fun watchClaimed() {
        val watched = durable ?: return
        when (val result = write(watched, watched)) {
            is HaltUpdateResult.Written, is HaltUpdateResult.Failed -> Unit
            is HaltUpdateResult.Superseded -> {
                durable = result.newer
                show(result.newer)
            }
            is HaltUpdateResult.Cleared -> requireTransportRestart()
            is HaltUpdateResult.Unsupported -> showUnsupported(result.version)
        }
    }

    fun requireTransportRestart() {
        durable = null
        requiresTransportRestart = true
        show(SyncEngineState.NeedsAttention(SyncEngineState.NeedsAttention.Cause.TransportRestartRequired))
    }

    fun close() = owners.deregister(ownerId)
}
