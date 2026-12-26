package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.git.GitSyncBusyException
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.util.UUID

/**
 * [SyncController] that syncs nothing. A fresh one is "not set up"; tests and the debug launch
 * switch it to any state with [setStatus] or [connect].
 */
class FakeSyncController(
    private val controls: FakeControls = FakeControls(),
    private val now: () -> Double = AppleTime::now,
    offersChoice: Boolean = false,
) : SyncController {
    private val current = MutableStateFlow(SyncStatus(offersChoice = offersChoice))

    /** What the next manual round ends in instead of `Idle(now)`; consumed by that round. */
    @Volatile var nextRoundState: SyncState? = null

    /** Number of manual rounds started, for assertions. */
    @Volatile var manualRounds: Int = 0
        private set

    /** Recovery actions performed, oldest first. */
    val performedRecoveries: MutableList<SyncRecoveryAction> = ArrayList()

    /** The next recovery changes nothing and fails; consumed by it. */
    @Volatile var failNextRecovery = false

    /** Providers switched to, oldest first, also when the switch failed. */
    val switches: MutableList<SyncProviderKind> = ArrayList()

    /** What the next switch ends in instead of `Idle(now)`; consumed by it. The provider has changed then. */
    @Volatile var nextSwitchState: SyncState? = null

    /** False: a switch that says nothing about its phases. */
    @Volatile var reportsPhases = true

    /** Sync cannot be stopped: another change is running. */
    @Volatile var isBusy = false
    @Volatile var hasUnfinishedSwitch = false

    /** What the setups have saved. */
    @Volatile var readConnections: () -> SyncConnections? = { null }

    override val status: StateFlow<SyncStatus> = current.asStateFlow()

    fun setStatus(status: SyncStatus) {
        // A provider is always one the device is connected to.
        val connections = if (status.connections == SyncConnections()) connectionsOf(status.provider) else status.connections
        current.value = status.copy(connections = connections)
    }

    /** A provider is set up; [enabled] turns `Sync This Library` on with a finished first round. */
    fun connect(provider: SyncProvider, enabled: Boolean = true) {
        val connections = current.value.connections.with(provider)
        val offersChoice = current.value.offersChoice
        current.value = if (enabled) {
            SyncStatus(
                isEnabled = true, provider = provider, state = SyncState.Idle(now()), hasFetchedLibrary = true, connections = connections,
                offersChoice = offersChoice,
            )
        } else {
            SyncStatus(isEnabled = false, provider = provider, state = SyncState.Off, connections = connections, offersChoice = offersChoice)
        }
    }

    override suspend fun syncNow(): Outcome<Unit, SyncError> {
        val before = current.value
        if (!before.isEnabled || before.provider == null) return Outcome.Failure(SyncError.NotEnabled)
        manualRounds += 1
        current.update { it.copy(state = SyncState.Syncing) }
        controls.pause()
        val end = nextRoundState ?: SyncState.Idle(now())
        nextRoundState = null
        return end(end)
    }

    private fun end(end: SyncState): Outcome<Unit, SyncError> {
        current.update {
            it.copy(state = end, hasFetchedLibrary = it.hasFetchedLibrary || (end is SyncState.Idle && end.lastSyncedAt != null))
        }
        return if (end is SyncState.Idle) Outcome.Success(Unit) else Outcome.Failure(SyncError.RoundFailed)
    }

    override suspend fun performRecovery(action: SyncRecoveryAction): Outcome<Unit, SyncError> {
        if (current.value.recoveryAction != action) return Outcome.Failure(SyncError.ActionUnavailable)
        controls.pause()
        performedRecoveries += action
        if (failNextRecovery) {
            failNextRecovery = false
            return Outcome.Failure(SyncError.RoundFailed)
        }
        current.update { it.copy(state = SyncState.Idle(now()), recoveryAction = null, hasFetchedLibrary = true) }
        return Outcome.Success(Unit)
    }

    override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> {
        val before = current.value
        if (!enabled) {
            current.value = before.copy(isEnabled = false, state = SyncState.Off, recoveryAction = null)
            return Outcome.Success(Unit)
        }
        if (before.provider == null) return Outcome.Failure(SyncError.NotEnabled)
        current.value = before.copy(isEnabled = true, state = SyncState.Starting)
        return syncNow()
    }

    override suspend fun switchTo(kind: SyncProviderKind, onPhase: (SyncSwitchPhase) -> Unit): Outcome<Unit, SyncError> {
        switches += kind
        if (isBusy) return Outcome.Failure(SyncError.Busy)
        val provider = current.value.connections.of(kind) ?: return Outcome.Failure(SyncError.NotEnabled)
        for (phase in SyncSwitchPhase.entries) {
            if (reportsPhases) onPhase(phase)
            controls.pause()
        }
        current.update { it.copy(isEnabled = true, provider = provider, recoveryAction = null) }
        val end = nextSwitchState ?: SyncState.Idle(now())
        nextSwitchState = null
        return end(end)
    }

    override suspend fun connectionsChanged() {
        val connections = readConnections() ?: return
        current.update { status ->
            // A provider in use stays the provider; its connection may have changed. Else what is connected is.
            val provider = status.provider?.let { connections.of(it.kind) }
                ?: SyncProviderKind.entries.firstNotNullOfOrNull(connections::of)
            status.copy(connections = connections, provider = provider, isEnabled = status.isEnabled && provider != null)
        }
    }

    override val gitCoordination: GitSyncCoordination = object : GitSyncCoordination {
        override val isGitActive: Boolean get() = current.value.isActive(SyncProviderKind.Git)
        override val isGitSelected: Boolean get() = current.value.provider?.kind == SyncProviderKind.Git
        override val hasUnfinishedProviderSwitch: Boolean get() = hasUnfinishedSwitch
        override fun mayMoveGitTo(syncStateFolderKey: String): Boolean = !hasUnfinishedSwitch
        override fun mayRemoveGit(): Boolean = !isGitActive && !hasUnfinishedSwitch
        override val isWaitingForVault: Boolean get() = current.value.state is SyncState.WaitingForVault
        override val heldRecords: Map<UUID, SyncHoldReason> get() = emptyMap()
        override val attentionDetail: String? get() = (current.value.state as? SyncState.NeedsAttention)?.code?.value

        override suspend fun syncNow(): GitSyncRoundResult =
            if (this@FakeSyncController.syncNow() is Outcome.Success) GitSyncRoundResult.SYNCED else GitSyncRoundResult.NOT_SYNCED

        override suspend fun <T> withSyncStopped(block: suspend () -> T): T {
            if (isBusy) throw GitSyncBusyException()
            return block()
        }

        override suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor? = null
    }

    private fun connectionsOf(provider: SyncProvider?): SyncConnections = SyncConnections().with(provider)

    private fun SyncConnections.with(provider: SyncProvider?): SyncConnections = when (provider) {
        SyncProvider.ICloud -> copy(iCloud = SyncProvider.ICloud)
        is SyncProvider.Git -> copy(git = provider)
        is SyncProvider.SnippetsCloud -> copy(snippetsCloud = provider)
        null -> this
    }
}
