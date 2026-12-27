package com.khm.snippets.android.data.core

import com.khm.snippets.android.app.AppDispatchers
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.platform.sync.SyncSchedule
import com.khm.snippets.android.platform.sync.SyncTask
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.sync.app.DeletionLedger
import com.khm.snippets.core.sync.app.ProjectionMetadata
import com.khm.snippets.core.sync.app.SelectionStore
import com.khm.snippets.core.sync.app.StoreChangeListener
import com.khm.snippets.core.sync.app.SyncActionResult
import com.khm.snippets.core.sync.app.SyncBackend
import com.khm.snippets.core.sync.app.SyncBookkeeping
import com.khm.snippets.core.sync.app.SyncCoordinator
import com.khm.snippets.core.sync.app.SyncCoordinatorStatus
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.app.SyncRunState
import com.khm.snippets.core.sync.engine.SyncEngineDispatchers
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.SecureSyncBookkeeping
import com.khm.snippets.core.vault.VaultProviderPolicy
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * [SyncController] on the [SyncCoordinator], and everything sync takes part in while the library is
 * built, opened and left.
 *
 * The coordinator needs the open library, and the library needs sync before that: it asks who owns
 * the vault, and it reports every change from the first one on. So this exists from the start and
 * [open] completes it. Whoever asks for something before that waits.
 *
 * A round never waits for a function of `SecureVault`: the setup of a Git library runs rounds while
 * it holds the vault's turn ([CoreSecureVault.withOwnerOnce]). Only `:core` is used here.
 *
 * @param backends Every provider this build can sync with.
 * @param readConnections What the device is connected to. Main-safe.
 */
class CoreSync(
    private val store: LibraryStore,
    private val locations: StorageLocations,
    private val backends: List<SyncBackend>,
    private val offersChoice: Boolean,
    private val schedule: SyncSchedule,
    private val scope: CoroutineScope,
    private val dispatchers: AppDispatchers,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val readConnections: suspend () -> SyncConnections,
) : SyncController {
    private val metadata = ProjectionMetadata(locations, io)
    private val ledger = DeletionLedger()
    private val changes = StoreChangeListener(ledger)

    @OptIn(ExperimentalCoroutinesApi::class)
    private val engineDispatchers = SyncEngineDispatchers(dispatchers.default.limitedParallelism(1), dispatchers.io)

    /** Reads a file, so it is made by whoever may block. */
    private val selecting = lazy { SelectionStore(locations, io) }
    private val opened = CompletableDeferred<SyncCoordinator>()
    private val isInForeground = MutableStateFlow(false)

    @Volatile private var connections = SyncConnections()
    private val publishing = Any()
    private val published = MutableStateFlow(SyncStatus(offersChoice = offersChoice))
    private val publishedOwner = MutableStateFlow(VaultOwner.Device)

    override val status: StateFlow<SyncStatus> = published.asStateFlow()

    /** Whose vault this device's secure snippets are in. */
    val vaultOwner: StateFlow<VaultOwner> = publishedOwner.asStateFlow()

    init {
        store.syncDelegate = changes
    }

    // region While the library opens

    /** Before the selection is known, a library owns the vault and sync is on: nothing is made or removed. */
    val policy: VaultProviderPolicy = object : VaultProviderPolicy {
        private val known: VaultProviderPolicy? get() = if (selecting.isInitialized()) selecting.value.policy else null
        override val libraryOwnsVault: Boolean get() = known?.libraryOwnsVault ?: true
        override val isLibraryVaultUndecided: Boolean get() = known?.isLibraryVaultUndecided ?: false
        override val syncIsEnabled: Boolean get() = known?.syncIsEnabled ?: true
        override fun holdSyncOff(): AutoCloseable? = known?.holdSyncOff()
    }

    /** Whether sync was left on. Main-safe, and there before the library is. */
    suspend fun isLeftOn(): Boolean = withContext(dispatchers.io) { selecting.value.current.isEnabled }

    /** The projection sidecar, base and journal a move in or out of the vault has to respect. Blocks. */
    fun bookkeeping(): SecureSyncBookkeeping {
        val selection = selecting.value
        // The library shows sync as it was left, from its first frame on.
        publish()
        return SyncBookkeeping(locations, metadata, { store.deviceId }, io) { selection.activeLocations }
    }

    /**
     * The library and its vault are open, and no edit has been accepted yet.
     *
     * @return what the setup of a Git library asks of sync.
     */
    suspend fun open(vault: SecureSnippetStore, session: VaultSession): GitSyncCoordination {
        if (!opened.isCompleted) {
            connections = readConnections()
            val coordinator = withContext(dispatchers.io) {
                SyncCoordinator(
                    store, vault, session, locations, selecting.value, metadata, ledger, changes, backends, scope, engineDispatchers, io,
                )
            }
            opened.complete(coordinator)
            scope.launch(dispatchers.default) { coordinator.status.collect { publish() } }
        }
        return opened.await()
    }

    /** Sync begins, if it is on. Once, when everything else that [open] was needed for is there. */
    suspend fun start() {
        val coordinator = opened.await()
        coordinator.start(isInForeground.value)
        // In order and one at a time: what leaving started never overtakes a return.
        scope.launch(dispatchers.default) { isInForeground.collect(coordinator::setForeground) }
        scope.launch(dispatchers.io) { status.map { it.isEnabled }.distinctUntilChanged().collect(schedule::setOn) }
    }

    // endregion

    // region The app comes and goes

    fun setForeground(isForeground: Boolean) {
        isInForeground.value = isForeground
    }

    /** Everything is saved and nobody sees the app: a change that waits for its pace is sent now. */
    suspend fun pushSoon() {
        if (status.value.isEnabled) withContext(dispatchers.io) { schedule.pushSoon() }
    }

    /** @return `false` when trying again later may help. */
    suspend fun run(task: SyncTask): Boolean {
        // A library that does not open now may open in another process.
        val coordinator = withTimeoutOrNull(OPENING_MILLIS) { opened.await() } ?: return false
        return when (task) {
            SyncTask.PushChanges -> coordinator.pushWaitingChange()
            SyncTask.CheckForChanges -> coordinator.checkForChanges()
        }
    }

    // endregion

    // region What the user asks for

    override suspend fun syncNow(): Outcome<Unit, SyncError> = perform { it.syncByHand() }

    override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> {
        if (!enabled) {
            // What is off uses no key and no session any more: an unlink that follows takes them away.
            return perform { coordinator -> coordinator.setEnabled(false).also { if (it == SyncActionResult.Done) coordinator.awaitStopped() } }
        }
        val coordinator = opened.await()
        val provider = status.value.provider ?: return Outcome.Failure(SyncError.NotEnabled)
        // One that is connected but was never selected has to be selected first.
        return perform(SyncStates.idOf(provider.kind)) { coordinator.switchTo(SyncStates.idOf(provider.kind)) }
    }

    override suspend fun switchTo(kind: SyncProviderKind, onPhase: (SyncSwitchPhase) -> Unit): Outcome<Unit, SyncError> {
        val target = SyncStates.idOf(kind)
        return perform(target) { coordinator -> coordinator.switchTo(target) { onPhase(SyncStates.phaseOf(it)) } }
    }

    override suspend fun performRecovery(action: SyncRecoveryAction): Outcome<Unit, SyncError> = perform { coordinator ->
        val now = coordinator.status.value
        val offered = now.recoveryAction?.takeIf { SyncStates.actionOf(it, now.selection.provider) == action }
        if (offered == null) SyncActionResult.ActionUnavailable else coordinator.performRecovery(offered)
    }

    override suspend fun connectionsChanged() {
        val coordinator = opened.await()
        connections = readConnections()
        publish()
        coordinator.connectionsChanged()
        publish()
    }

    /** What [action] ended with, once [status] says so too. */
    private suspend fun perform(target: SyncProviderId? = null, action: suspend (SyncCoordinator) -> SyncActionResult): Outcome<Unit, SyncError> {
        val result = action(opened.await())
        publish()
        return SyncStates.outcomeOf(result, status.value.isEnabled, target)
    }

    // endregion

    /** Always from everything as it is now, so the order in which two of these run does not matter. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private fun publish() = synchronized(publishing) {
        val selection = selecting.value
        val core = if (opened.isCompleted) {
            opened.getCompleted().status.value
        } else {
            SyncCoordinatorStatus(selection.current, if (selection.current.isEnabled) SyncRunState.Starting else SyncRunState.Off)
        }
        published.value = SyncStates.statusOf(core, connections, offersChoice)
        publishedOwner.value = when {
            core.selection.provider == SyncProviderId.ICLOUD -> VaultOwner.ICloudLibrary
            selection.policy.libraryOwnsVault -> VaultOwner.GitLibrary
            else -> VaultOwner.Device
        }
    }

    private companion object {
        const val OPENING_MILLIS = 60_000L
    }
}
