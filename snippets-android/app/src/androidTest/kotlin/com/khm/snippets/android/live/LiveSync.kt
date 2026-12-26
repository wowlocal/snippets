package com.khm.snippets.android.live

import com.khm.snippets.android.app.SyncProviders
import com.khm.snippets.android.app.SyncSeams
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitPlainCodec
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.git.GitSyncTransport
import com.khm.snippets.core.git.OkHttpGitHttpEngine
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreSyncDelegate
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.SecureSyncBookkeeping
import com.khm.snippets.core.vault.VaultProviderPolicy
import com.khm.snippets.core.wire.SyncKeyMaterial
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.UUID

/**
 * Stands in for the coordinator: rounds over the real transport and the saved connection that
 * fetch and send nothing. Enough for what the setup asks of it, and for a library that was
 * replaced to be noticed. The engine is not here yet.
 */
internal class LiveSync(private val scratch: File) : SyncSeams, SyncController {
    private lateinit var providers: SyncProviders
    private val current = MutableStateFlow(SyncStatus())
    private val cursors = HashMap<String, SyncCursor>()
    private val round = Mutex()

    override val status: StateFlow<SyncStatus> = current.asStateFlow()

    override val policy: VaultProviderPolicy = object : VaultProviderPolicy {
        override val libraryOwnsVault: Boolean get() = current.value.isActive(SyncProviderKind.Git)
        override val syncIsEnabled: Boolean get() = current.value.isEnabled
        override fun holdSyncOff(): AutoCloseable? = if (round.isLocked) null else AutoCloseable {}
    }

    override fun bookkeeping(locations: StorageLocations): SecureSyncBookkeeping = SecureSyncBookkeeping.None
    override fun delegate(store: LibraryStore): StoreSyncDelegate? = null
    override fun controller(store: LibraryStore, locations: StorageLocations, providers: SyncProviders): SyncController = apply { this.providers = providers }

    override suspend fun connectionsChanged() {
        val connections = providers.connections()
        current.update { it.copy(connections = connections, provider = connections.git, isEnabled = it.isEnabled && connections.git != null) }
    }

    override suspend fun syncNow(): Outcome<Unit, SyncError> = round.withLock { runRound() }

    override suspend fun switchTo(kind: SyncProviderKind, onPhase: (SyncSwitchPhase) -> Unit): Outcome<Unit, SyncError> {
        SyncSwitchPhase.entries.forEach(onPhase)
        current.update { it.copy(isEnabled = true) }
        return syncNow()
    }

    override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> {
        current.update { it.copy(isEnabled = enabled, state = SyncState.Off) }
        return if (enabled) syncNow() else Outcome.Success(Unit)
    }

    override suspend fun performRecovery(action: SyncRecoveryAction): Outcome<Unit, SyncError> = Outcome.Failure(SyncError.ActionUnavailable)

    override val gitCoordination: GitSyncCoordination = object : GitSyncCoordination {
        override val isGitActive: Boolean get() = current.value.isActive(SyncProviderKind.Git)
        override val isGitSelected: Boolean get() = current.value.provider?.kind == SyncProviderKind.Git
        override val hasUnfinishedProviderSwitch: Boolean get() = false
        override fun mayMoveGitTo(syncStateFolderKey: String): Boolean = true
        override fun mayRemoveGit(): Boolean = !isGitActive
        override val isWaitingForVault: Boolean get() = false
        override val heldRecords: Map<UUID, SyncHoldReason> get() = emptyMap()
        override val attentionDetail: String? get() = (current.value.state as? SyncState.NeedsAttention)?.code?.value
        override suspend fun syncNow(): GitSyncRoundResult =
            if (this@LiveSync.syncNow() is Outcome.Success) GitSyncRoundResult.SYNCED else GitSyncRoundResult.NOT_SYNCED

        override suspend fun <T> withSyncStopped(block: suspend () -> T): T =
            round.withLock { block().also { current.update { it.copy(state = SyncState.Idle(null)) } } }

        override suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor? = cursors[syncStateFolderKey]
    }

    private suspend fun runRound(): Outcome<Unit, SyncError> {
        if (!current.value.isEnabled) return Outcome.Failure(SyncError.NotEnabled)
        current.update { it.copy(state = SyncState.Syncing) }
        val end = try {
            fetch()
            SyncState.Idle(AppleTime.now())
        } catch (failure: SyncTransportFailure) {
            when (val rejection = (failure as? SyncTransportFailure.Rejected)?.rejection) {
                is SyncRejection.AuthenticationRequired -> SyncState.NeedsAuthentication(SyncFailureCode(rejection.detail))
                is SyncRejection.Permanent -> SyncState.NeedsAttention(SyncFailureCode(rejection.detail))
                else -> SyncState.Offline(AppleTime.now() + 60)
            }
        }
        current.update { it.copy(state = end, hasFetchedLibrary = it.hasFetchedLibrary || end is SyncState.Idle) }
        return if (end is SyncState.Idle) Outcome.Success(Unit) else Outcome.Failure(SyncError.RoundFailed)
    }

    private suspend fun fetch() {
        val connection = providers.git.connection
        val coordinates = connection.coordinates() ?: throw SyncTransportFailure.Rejected(SyncRejection.Permanent("git_configuration_required"))
        val material = connection.keys.material(coordinates.keyScope) ?: throw SyncTransportFailure.Rejected(SyncRejection.Permanent("git_key_required"))
        val transport = GitSyncTransport(
            GitSyncTransport.Configuration(
                connection.remote(coordinates, connection.token(coordinates)), File(scratch, coordinates.syncStateFolderKey), coordinates.datasetId,
                providers.git.ssh.connector,
                if (coordinates.mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(SyncKeyMaterial.sealer(material)) else null, coordinates.mode,
            ),
            httpEngine = if (coordinates.usesSsh) null else OkHttpGitHttpEngine(allowsInsecureLoopback = true),
            timeSource = providers.git.timeSource,
        )
        transport.preflightScope()
        transport.fetchChanges(cursors[coordinates.syncStateFolderKey]).cursor?.let { cursors[coordinates.syncStateFolderKey] = it }
        transport.shutdown()
    }
}
