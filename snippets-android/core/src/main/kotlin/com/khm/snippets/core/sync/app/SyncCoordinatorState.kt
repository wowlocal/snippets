package com.khm.snippets.core.sync.app

import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.util.UUID

/** What sync is doing. Data only; the app phrases it. */
sealed class SyncRunState {
    /** Switched off, or nothing is selected. */
    data object Off : SyncRunState()

    /** The connection is being opened, or sync is stopped for a moment while it changes. */
    data object Starting : SyncRunState()

    data class CannotStart(val issue: SyncStartIssue) : SyncRunState()

    /** Also for a quarantined library while sync is off, as `Halted`. */
    data class Engine(val state: SyncEngineState) : SyncRunState()
}

/** Why secure snippets wait ([SyncEngineState.WaitingForVault]). */
enum class SyncVaultWait {
    /** There is a vault and it is locked: unlocking it lets the next round finish. */
    LOCKED,

    /** The library has a vault, and this device has none. */
    NO_VAULT,

    /** The vault is open and still not the right one, or its key is missing. */
    OTHER,
}

/** Everything sync has to say, in one value. */
data class SyncCoordinatorStatus(
    val selection: SyncSelection = SyncSelection(),
    val state: SyncRunState = SyncRunState.Off,
    /** What the user can do about [state]; `null` for nothing. */
    val recoveryAction: SyncRecoveryAction? = null,
    val vaultWait: SyncVaultWait? = null,
    /** The library this device syncs with has been fetched completely at least once. */
    val hasFetchedLibrary: Boolean = false,
    /**
     * The snippets that stay on this device, for a screen to name, while everything else is synced
     * and [state] says so. An id need not be in the library: the backend may hold one that is too large.
     */
    val heldRecords: Map<UUID, SyncHoldReason> = emptyMap(),
)

/** How something the user asked for ended. */
sealed class SyncActionResult {
    data object Done : SyncActionResult()

    /** Sync is off, or cannot start: [SyncCoordinatorStatus.state] says why. */
    data object NotRunning : SyncActionResult()

    /** The round did not end in sync: [SyncCoordinatorStatus.state] says how it did. */
    data object NotSynced : SyncActionResult()

    /** The recovery action is not the one that is offered now. Nothing happened. */
    data object ActionUnavailable : SyncActionResult()

    /** Another change of the provider or its connection is running. Nothing happened. */
    data object Busy : SyncActionResult()

    /** The selection could not be saved. Everything is as before. */
    data object NotSaved : SyncActionResult()

    /** The provider to switch to could not be opened or reached. Everything is as before, and sync goes on. */
    data class DestinationRefused(val issue: SyncStartIssue? = null, val failure: SyncTransportFailure? = null) : SyncActionResult()
}

/** What a change of the provider is doing, in this order. A phase nothing happens in is left out. */
enum class SyncSwitchPhase { CHECKING_DESTINATION, COMPARING_LIBRARIES, UPLOADING_CHANGES, VERIFYING_SYNC }

/** Tells [onPhase] what the first round with a new provider is doing. Never goes back to an earlier phase. */
internal class SwitchPhases(private val onPhase: (SyncSwitchPhase) -> Unit) {
    private var reached: SyncSwitchPhase? = null

    @Synchronized fun enter(phase: SyncSwitchPhase) {
        if (reached.let { it != null && it >= phase }) return
        reached = phase
        onPhase(phase)
    }

    /** [transport], watched until [isOver]. */
    fun watching(transport: SyncTransport): SyncTransport = object : SyncTransport by transport {
        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            // The fetch after an upload brings back what was sent, and with it the proof.
            if (!isOver && reached == SyncSwitchPhase.UPLOADING_CHANGES) enter(SyncSwitchPhase.VERIFYING_SYNC)
            return transport.fetchChanges(since)
        }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            if (!isOver) enter(SyncSwitchPhase.UPLOADING_CHANGES)
            return transport.submit(records, at)
        }
    }

    @Volatile var isOver = false
}
