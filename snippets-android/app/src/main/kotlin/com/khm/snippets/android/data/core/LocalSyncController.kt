package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.UnsyncedRecovery
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import kotlinx.coroutines.ExperimentalForInheritanceCoroutinesApi
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.UUID

/**
 * [SyncController] of an app that runs no sync: until the coordinator takes its place, a device
 * can be connected to a library and nothing is ever sent. What it does have is the stop of a
 * quarantined library, with `Check Again` as its way out (the local recovery engine of
 * `SyncCoordinator.swift`, which is there with sync off as well).
 *
 * @param readConnections What the device is connected to. Asked off the main thread.
 */
class LocalSyncController(
    private val store: LibraryStore,
    locations: StorageLocations,
    private val offersChoice: Boolean = false,
    private val readConnections: suspend () -> SyncConnections = { SyncConnections() },
) : SyncController {
    private val recovery = UnsyncedRecovery(store, locations)
    private val connections = MutableStateFlow(SyncConnections())

    /** A view of the store's state: right at every moment, without a coroutine that has to run first. */
    @OptIn(ExperimentalForInheritanceCoroutinesApi::class)
    override val status: StateFlow<SyncStatus> = object : StateFlow<SyncStatus> {
        override val value: SyncStatus get() = statusOf(store.state.value.phase, connections.value)
        override val replayCache: List<SyncStatus> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<SyncStatus>): Nothing {
            combine(store.state, connections) { state, connected -> statusOf(state.phase, connected) }.distinctUntilChanged().collect(collector)
            error("a state flow never completes")
        }
    }

    override suspend fun syncNow(): Outcome<Unit, SyncError> = Outcome.Failure(SyncError.NotEnabled)

    override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> =
        if (enabled) Outcome.Failure(SyncError.NotEnabled) else Outcome.Success(Unit)

    override suspend fun switchTo(kind: SyncProviderKind, onPhase: (SyncSwitchPhase) -> Unit): Outcome<Unit, SyncError> =
        Outcome.Failure(SyncError.NotEnabled)

    override suspend fun connectionsChanged() {
        connections.value = readConnections()
    }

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

    /** Nothing syncs, so nothing has to be stopped, and no provider is ever being switched. */
    override val gitCoordination: GitSyncCoordination = object : GitSyncCoordination {
        override val isGitActive: Boolean get() = false
        override val isGitSelected: Boolean get() = false
        override val hasUnfinishedProviderSwitch: Boolean get() = false
        override fun mayMoveGitTo(syncStateFolderKey: String): Boolean = true
        override fun mayRemoveGit(): Boolean = true
        override val isWaitingForVault: Boolean get() = false
        override val heldRecords: Map<UUID, SyncHoldReason> get() = emptyMap()
        override val attentionDetail: String? get() = null
        override suspend fun syncNow(): GitSyncRoundResult = GitSyncRoundResult.NOT_SYNCED
        override suspend fun <T> withSyncStopped(block: suspend () -> T): T = block()
        override suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor? = null
    }

    private fun statusOf(phase: LibraryPhase, connections: SyncConnections): SyncStatus {
        val status = SyncStatus(
            provider = SyncProviderKind.entries.firstNotNullOfOrNull(connections::of),
            connections = connections,
            offersChoice = offersChoice,
        )
        if (phase != LibraryPhase.QUARANTINED) return status
        return status.copy(
            state = SyncState.Halted(SyncHaltReason.LocalLibraryQuarantined),
            recoveryAction = SyncRecoveryAction.CheckAgain,
        )
    }
}
