package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.UnsyncedRecovery
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * [SyncController] of a device without a sync provider: sync is not set up. What it does have is
 * the stop of a quarantined library, with `Check Again` as its way out (the local recovery engine
 * of `SyncCoordinator.swift`, which is there with sync off as well).
 */
class LocalSyncController(private val store: LibraryStore, locations: StorageLocations) : SyncController {
    private val recovery = UnsyncedRecovery(store, locations)

    /** A view of the store's state: right at every moment, without a coroutine that has to run first. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val status: StateFlow<SyncStatus> = object : StateFlow<SyncStatus> {
        override val value: SyncStatus get() = statusOf(store.state.value.phase)
        override val replayCache: List<SyncStatus> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<SyncStatus>): Nothing {
            store.state.map { statusOf(it.phase) }.distinctUntilChanged().collect(collector)
            error("a state flow never completes")
        }
    }

    override suspend fun syncNow(): Outcome<Unit, SyncError> = Outcome.Failure(SyncError.NotEnabled)

    override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> =
        if (enabled) Outcome.Failure(SyncError.NotEnabled) else Outcome.Success(Unit)

    override suspend fun performRecovery(action: SyncRecoveryAction): Outcome<Unit, SyncError> {
        if (action != status.value.recoveryAction) return Outcome.Failure(SyncError.ActionUnavailable)
        return when (recovery.checkAgain()) {
            UnsyncedRecovery.Result.FINISHED -> Outcome.Success(Unit)
            UnsyncedRecovery.Result.STILL_UNREADABLE,
            UnsyncedRecovery.Result.NOT_FINISHED,
            UnsyncedRecovery.Result.NEEDS_SYNC,
            -> Outcome.Failure(SyncError.RoundFailed)
        }
    }

    private companion object {
        val NotSetUp = SyncStatus()
        val Quarantined = SyncStatus(
            state = SyncState.Halted(SyncHaltReason.LocalLibraryQuarantined),
            recoveryAction = SyncRecoveryAction.CheckAgain,
        )

        fun statusOf(phase: LibraryPhase): SyncStatus = if (phase == LibraryPhase.QUARANTINED) Quarantined else NotSetUp
    }
}
