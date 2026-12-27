package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.git.GitSyncBusyException
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticSyncState
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.library.LibraryQuarantine
import com.khm.snippets.core.projection.LibrarySyncFailure
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.state.SyncRecoveryAction
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.UnsyncedRecovery
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.engine.SyncEngine
import com.khm.snippets.core.sync.engine.SyncEngineDispatchers
import com.khm.snippets.core.sync.engine.SyncEngineEvents
import com.khm.snippets.core.sync.engine.SyncEngineFiles
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.engine.SyncHaltCode
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.engine.SyncRoundReport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultFileIo
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.UUID

/**
 * Runs sync for the app (`SyncCoordinator.swift` with the provider switch of
 * `SyncBackendSelectionStore.swift`): which provider, when a round runs, and what the user can do
 * when it stops.
 *
 * There is at most one [SyncSession], so one engine and one transport. Whatever replaces it (the
 * switch, a changed connection, a repair) takes [lifecycle] first, waits until the old engine
 * touches nothing any more, and only then opens the next one. The user's snippets are in the
 * library all the time and never wait for any of this.
 *
 * Every function may be called from any thread. Create one per process, after the store has
 * loaded, and call [start] once.
 *
 * @param changes the delegate the store was built with.
 * @param scope lives as long as the app.
 * @param dispatchers its `confined` one runs one thing at a time; the coordinator's state is
 *   confined to it.
 */
class SyncCoordinator(
    private val store: LibraryStore,
    private val vault: SecureSnippetStore,
    private val vaultSession: VaultSession,
    private val storage: StorageLocations,
    private val selection: SelectionStore,
    metadata: ProjectionMetadata,
    private val ledger: DeletionLedger,
    private val changes: StoreChangeListener,
    backends: Collection<SyncBackend>,
    private val scope: CoroutineScope,
    private val dispatchers: SyncEngineDispatchers,
    private val io: DurableFileIo = DurableFileIo.Default,
    vaultIo: VaultFileIo = VaultFileIo.Default,
    private val now: () -> Double = AppleTime::now,
    private val claimOwners: RecoveryClaimOwners = RecoveryClaimOwners(UUID.randomUUID()),
    private val lockTimeoutMillis: Long = 2_000,
    private val diagnostics: Diagnostics = Diagnostics.None,
) : GitSyncCoordination {

    private val backends = backends.associateBy { it.id }
    private val background = dispatchers.background
    private val fences = RecoveryFences(storage, io, background)
    private val library = StoreLibraryBridge(
        store, vault, storage, metadata, ledger, io, vaultIo, background, lockTimeoutMillis,
        onRecoveredLibraryReviewed = { fences.raise(it, except = session?.locations) },
    )

    /** Held by whoever replaces the session. */
    private val lifecycle = Mutex()

    private var session: SyncSession? = null
    private var sessionJob: Job? = null

    /** Counts [session] as being at work until its last round has returned. */
    private var sessionWork: AutoCloseable? = null

    /** The provider of [session], also while it is winding down. */
    @Volatile private var working: SyncProviderId? = null

    /** An engine that did not stop in time. No other one may be opened before it has. */
    private var closing: Job? = null
    private var issue: SyncStartIssue? = null
    private var isStarting = false
    private var isInForeground = false
    private var hasFetchedLibrary = false
    private var retryStart: Job? = null

    /** A stop that could be saved neither by the engine nor with the selection. Nothing starts by itself after it. */
    private var unsavedHalt: SyncEngineState.Halted? = null
    private var savingOff: Job? = null

    /** A connection was changed and [session] was not opened again since. */
    private var hasNewConnection = false
    private var reconnecting: Job? = null

    private var lastRecorded: DiagnosticEvent.SyncState? = null

    /** What a switch that has not been committed yet is going to. */
    @Volatile private var switchingTo: SyncProviderId? = null

    private val mutableStatus = MutableStateFlow(
        SyncCoordinatorStatus(selection.current, if (selection.current.isEnabled) SyncRunState.Starting else SyncRunState.Off),
    )
    val status: StateFlow<SyncCoordinatorStatus> = mutableStatus.asStateFlow()

    // Status

    private fun publish() {
        val engine = session?.engine
        val selected = selection.current
        val halted = unsavedHalt ?: selected.switchedOffBy
        val state = when {
            // A failed Check Again leaves its engine, which only knows that there is no readable library.
            engine != null && isLibraryMissing(engine.state.value) -> SyncRunState.Engine(LIBRARY_MISSING)
            engine != null -> SyncRunState.Engine(engine.state.value)
            store.state.value.phase == LibraryPhase.QUARANTINED ->
                SyncRunState.Engine(if (store.state.value.isMissing) LIBRARY_MISSING else LIBRARY_QUARANTINED)
            halted != null -> SyncRunState.Engine(halted)
            isStarting -> SyncRunState.Starting
            issue != null -> SyncRunState.CannotStart(issue!!)
            !selected.isEnabled -> SyncRunState.Off
            else -> SyncRunState.Starting
        }
        mutableStatus.value = SyncCoordinatorStatus(
            selected, state, recoveryAction(state), vaultWait(state), hasFetchedLibrary, engine?.heldRecords?.value.orEmpty(),
        )
        val event = DiagnosticEvent.SyncState(diagnosticState(state), haltReason(state))
        if (event != lastRecorded) diagnostics.record(event)
        lastRecorded = event
    }

    private fun isLibraryMissing(state: SyncEngineState): Boolean =
        store.state.value.isMissing && state is SyncEngineState.Halted && state.reason == HaltReason.LOCAL_LIBRARY_QUARANTINED

    private fun diagnosticState(state: SyncRunState): DiagnosticSyncState = when (state) {
        is SyncRunState.Off -> DiagnosticSyncState.DISABLED
        is SyncRunState.Starting -> DiagnosticSyncState.WAITING
        is SyncRunState.CannotStart -> DiagnosticSyncState.FAILED
        is SyncRunState.Engine -> when (state.state) {
            is SyncEngineState.Disabled -> DiagnosticSyncState.DISABLED
            is SyncEngineState.Idle -> DiagnosticSyncState.IDLE
            is SyncEngineState.Syncing -> DiagnosticSyncState.SYNCING
            is SyncEngineState.Offline, is SyncEngineState.WaitingForVault -> DiagnosticSyncState.WAITING
            is SyncEngineState.NeedsAuthentication, is SyncEngineState.NeedsAttention -> DiagnosticSyncState.FAILED
            is SyncEngineState.Halted -> DiagnosticSyncState.HALTED
        }
    }

    /** The reason alone: a detail may hold counts or names of what is stopped. */
    private fun haltReason(state: SyncRunState): String? =
        ((state as? SyncRunState.Engine)?.state as? SyncEngineState.Halted)?.reason?.name?.lowercase(Locale.ROOT)

    private fun recoveryAction(state: SyncRunState): SyncRecoveryAction? = session?.engine.let { engine ->
        when {
            engine != null -> engine.recoveryAction
            state == SyncRunState.Engine(LIBRARY_QUARANTINED) || state == SyncRunState.Engine(LIBRARY_MISSING) -> SyncRecoveryAction.CHECK_AGAIN
            state is SyncRunState.CannotStart -> when (state.issue) {
                SyncStartIssue.CHECKPOINT_UNREADABLE -> SyncRecoveryAction.REPAIR_CHECKPOINT
                SyncStartIssue.KEY_UNREADABLE -> SyncRecoveryAction.CHECK_AGAIN
                SyncStartIssue.TEMPORARY -> SyncRecoveryAction.RETRY_SYNC
                SyncStartIssue.SELECTION_UNREADABLE, SyncStartIssue.NEWER_LOCAL_STATE, SyncStartIssue.NOT_CONNECTED,
                SyncStartIssue.CREDENTIAL_REQUIRED, SyncStartIssue.KEY_REQUIRED,
                -> null
            }
            else -> null
        }
    }

    private fun vaultWait(state: SyncRunState): SyncVaultWait? = when {
        (state as? SyncRunState.Engine)?.state !is SyncEngineState.WaitingForVault -> null
        vault.document == null -> SyncVaultWait.NO_VAULT
        !vaultSession.isUnlocked -> SyncVaultWait.LOCKED
        else -> SyncVaultWait.OTHER
    }

    // Opening and closing. Everything here requires [lifecycle].

    /** An open connection no engine uses yet. */
    private class Prepared(val provider: SyncProviderId, val locations: ProtocolLocations, val connection: SyncConnection)

    /** @throws SyncStartFailure when the provider cannot be used now. */
    private suspend fun prepare(provider: SyncProviderId, mayBeBroken: Boolean): Prepared {
        val backend = backends[provider] ?: throw SyncStartFailure(SyncStartIssue.NOT_CONNECTED)
        try {
            val locations = backend.locationKey()?.let(storage::protocolLocations)
                ?: throw SyncStartFailure(SyncStartIssue.NOT_CONNECTED)
            withContext(background) {
                locations.createDirectories()
                when (ProviderFiles(storage, locations, io).load()) {
                    is ProviderFiles.Pair.TooNew -> throw SyncStartFailure(SyncStartIssue.NEWER_LOCAL_STATE)
                    is ProviderFiles.Pair.Broken -> if (!mayBeBroken) throw SyncStartFailure(SyncStartIssue.CHECKPOINT_UNREADABLE)
                    is ProviderFiles.Pair.Usable -> Unit
                }
            }
            return Prepared(provider, locations, backend.open(locations))
        } catch (failure: IOException) {
            throw failure.cause as? SyncStartFailure ?: SyncStartFailure(SyncStartIssue.TEMPORARY, failure)
        }
    }

    /**
     * Opens the selected provider, if sync is on.
     *
     * @param prepared its connection, when a switch has opened it already.
     */
    private suspend fun open(prepared: Prepared? = null, phases: SwitchPhases? = null) {
        check(session == null) { "one engine at a time" }
        retryStart?.cancel()
        retryStart = null
        issue = null
        hasFetchedLibrary = false
        var unused = prepared
        try {
            if (!selection.isReadable) throw SyncStartFailure(SyncStartIssue.SELECTION_UNREADABLE)
            // Only the user goes past a stop, also past one that could not be written down.
            if (unsavedHalt != null) return
            val provider = selection.current.takeIf { it.isEnabled }?.provider ?: return
            isStarting = true
            publish()
            closing?.let { withTimeoutOrNull(STOP_LIMIT_MILLIS) { it.join() } ?: throw SyncStartFailure(SyncStartIssue.TEMPORARY) }
            closing = null
            val ready = prepared ?: prepare(provider, mayBeBroken = false).also { unused = it }
            connect(ready, phases)
            unused = null
        } catch (failure: SyncStartFailure) {
            issue = failure.issue
        } catch (_: IOException) {
            issue = SyncStartIssue.TEMPORARY
        } finally {
            withContext(NonCancellable) { unused?.connection?.transport?.shutdown() }
            isStarting = false
            publish()
        }
        if (issue?.mayPass == true) retryStart = scope.launch(dispatchers.confined) {
            delay(START_RETRY_MILLIS)
            retryStart = null
            startIfNeeded()
        }
    }

    private suspend fun connect(ready: Prepared, phases: SwitchPhases?) {
        val key = ready.locations.locationKey
        // Also after a switch, whose files may be damaged: repairing them is offered from here.
        val pair = withContext(background) { ProviderFiles(storage, ready.locations, io).load() }
        if (pair is ProviderFiles.Pair.Broken) throw SyncStartFailure(SyncStartIssue.CHECKPOINT_UNREADABLE)
        if (pair is ProviderFiles.Pair.Usable && store.state.value.phase == LibraryPhase.READY && fences.isOwedTo(ready.locations)) {
            try {
                fences.settle(ready.locations, pair.base, library.project(emptyMap(), inReview = false).envelopes)
            } catch (failure: LibrarySyncFailure) {
                throw SyncStartFailure(SyncStartIssue.TEMPORARY, failure)
            }
        }
        if (selection.current.location != key) withContext(background) { selection.change { it.copy(location = key) } }

        val keyFile = File(ready.locations.folder, KEY_FINGERPRINT_FILE)
        val fingerprint = Utf8.encode(ready.connection.keyFingerprint)
        val isSameKey = withContext(background) { (io.read(keyFile) as? FileRead.Bytes)?.data.contentEquals(fingerprint) }
        val adopted: suspend () -> Unit = {
            withContext(background) { io.writeAtomically(fingerprint, keyFile, storage.tmpFolder) }
        }
        val transport = phases?.watching(ready.connection.transport) ?: ready.connection.transport
        val events = Events()
        val engine = SyncEngine.open(
            transport, library, ready.connection.sealer, SyncEngineFiles(storage, ready.locations, io, lockTimeoutMillis),
            store.deviceId, claimOwners, dispatchers, events, keyAdopted = adopted.takeUnless { isSameKey }, now = now,
        )
        sessionWork = selection.activity.begin()
        working = ready.provider
        val job = SupervisorJob(scope.coroutineContext.job)
        val running = CoroutineScope(scope.coroutineContext + dispatchers.confined + job)
        val opened = SyncSession(ready.provider, ready.locations, engine, transport, running, now) { afterRound(it) }
        events.session = opened
        session = opened
        sessionJob = job
        hasFetchedLibrary = engine.confirmedBase.cursor != null
        ledger.attach(engine)
        running.launch { engine.state.collect { publish() } }
        running.launch { engine.heldRecords.collect { publish() } }
        running.launch { transport.events.collect(opened::hear) }
        opened.setPolling(isInForeground)
    }

    /**
     * Stops sync and waits until nothing of it runs any more, but not for ever: the round may be
     * in a call that cannot be interrupted.
     *
     * @return `false` when it is still winding down. Nothing new can be opened until it has.
     */
    private suspend fun close(): Boolean {
        retryStart?.cancel()
        retryStart = null
        val old = session
        val oldJob = sessionJob
        val oldWork = sessionWork
        session = null
        sessionJob = null
        sessionWork = null
        if (old != null) {
            ledger.detach()
            closing = scope.launch(dispatchers.confined + NonCancellable) {
                try {
                    old.close()
                } finally {
                    oldJob?.cancel()
                    working = null
                    oldWork?.close()
                }
            }
        }
        val isClosed = closing?.let { withTimeoutOrNull(STOP_LIMIT_MILLIS) { it.join() } != null } ?: true
        if (isClosed) closing = null
        publish()
        return isClosed
    }

    /** A new session reads everything afresh, so it always begins with a round. */
    private suspend fun openAndSync(): Deferred<SyncSession.RoundEnd>? {
        open()
        return session?.request()
    }

    /** What one engine reports. Runs on the confined dispatcher, in the middle of a round. */
    private inner class Events : SyncEngineEvents {
        var session: SyncSession? = null

        override fun userDeletionIntentsConsumed(ids: Set<UUID>) = ledger.consumed(ids)
        override fun safetyHaltNotSaved() {
            session?.isHaltUnsaved = true
        }

        override fun roundFinished(report: SyncRoundReport) {
            session?.report = report
        }
    }

    private suspend fun afterRound(end: SyncSession.RoundEnd) {
        val current = session ?: return
        val state = end.state
        if (current.isHaltUnsaved && state is SyncEngineState.Halted) {
            // The next launch would go past it. So there must be no next launch with sync on.
            scope.launch(dispatchers.confined) { switchOffFor(state, current) }
        } else if (current.engine.requiresTransportRestart) {
            scope.launch(dispatchers.confined) { exclusively { if (session === current) reopen() } }
        }
        if (state is SyncEngineState.Idle && state.lastSync != null) {
            hasFetchedLibrary = true
            if (selection.current.unfinishedSwitch != null) {
                try {
                    withContext(background) { selection.change { it.copy(unfinishedSwitch = null) } }
                } catch (_: IOException) {
                    // It is finished all the same; the next round writes it down.
                }
            }
            publish()
        }
    }

    private suspend fun switchOffFor(halted: SyncEngineState.Halted, halting: SyncSession) = exclusively {
        if (session === halting) {
            unsavedHalt = halted
            close()
            if (!saveOff()) savingOff = scope.launch(dispatchers.confined) {
                // The next launch would go past the stop. The disk may only be full for a moment.
                while (true) {
                    delay(START_RETRY_MILLIS)
                    if (exclusively { saveOff() } == true) break
                }
            }
            publish()
        }
    }

    /** Sync is off from now on, and why it is is saved with it. Requires [lifecycle]. */
    private suspend fun saveOff(): Boolean {
        val halted = unsavedHalt ?: return true
        val isSaved = save { it.copy(isEnabled = false, unfinishedSwitch = null, switchedOffBy = halted.copy(problem = null)) }
        if (isSaved) unsavedHalt = null
        publish()
        return isSaved
    }

    /** The stop is saved, or the user goes on after one nobody could save. What caused it stops the next round again. */
    private fun passUnsavedHalt() {
        unsavedHalt = null
        savingOff?.cancel()
        savingOff = null
    }

    private suspend fun reopen(): Deferred<SyncSession.RoundEnd>? {
        close()
        return openAndSync()
    }

    private suspend fun save(change: (SyncSelection) -> SyncSelection): Boolean = try {
        withContext(background) { selection.change(change) }
        true
    } catch (_: IOException) {
        false
    }

    /** Runs [block] when no other change of the session does. It is not interrupted. `null` when that takes too long. */
    private suspend fun <T : Any> exclusively(isAtWork: Boolean = true, block: suspend () -> T): T? = withContext(dispatchers.confined) {
        withLifecycle(isAtWork, onBusy = { null }) { withContext(NonCancellable) { block() } }
    }

    /**
     * Whoever is cancelled or timed out at the moment it gets the lock gives it back as well.
     *
     * @param isAtWork `false` for what touches neither the sync files nor the library.
     */
    private suspend fun <T> withLifecycle(isAtWork: Boolean = true, onBusy: () -> T, block: suspend () -> T): T {
        var isHeld = false
        var work: AutoCloseable? = null
        var isReady = false
        try {
            withTimeoutOrNull(BUSY_LIMIT_MILLIS) {
                lifecycle.lock()
                isHeld = true
                if (isAtWork) work = selection.activity.begin()
                isReady = true
            }
            return if (isReady) block() else onBusy()
        } finally {
            work?.close()
            if (isHeld) lifecycle.unlock()
        }
    }

    // The app's life

    /**
     * The library is open. Sync begins, if it is on.
     *
     * @param isForeground as for [setForeground], which would begin a second round after this one.
     */
    suspend fun start(isForeground: Boolean = false) {
        withContext(dispatchers.confined) { isInForeground = isForeground }
        changes.onChange = { origin ->
            // Under the store's lock: only a message to the confined dispatcher.
            if (origin != ChangeOrigin.REMOTE_SYNC) scope.launch(dispatchers.confined) { session?.libraryChanged() }
        }
        scope.launch(dispatchers.confined) {
            store.state.map { it.phase to it.isMissing }.distinctUntilChanged().drop(1).collect { publish() }
        }
        scope.launch(dispatchers.confined) {
            vaultSession.state.map { it == VaultSession.State.UNLOCKED }.distinctUntilChanged().drop(1).collect { vaultChanged() }
        }
        scope.launch(dispatchers.confined) {
            vault.revision.map { vault.document?.kid }.distinctUntilChanged().drop(1).collect { vaultChanged() }
        }
        exclusively { leaveRemovedProvider() }
        startIfNeeded()
    }

    /** What waited for the vault may go on now. */
    private suspend fun vaultChanged() {
        publish()
        if (session?.engine?.state?.value is SyncEngineState.WaitingForVault) session?.request()
        if (selection.current.provider != null && !selection.current.isEnabled) {
            // Not work of sync: locking the vault leads here, right before the vault is removed.
            exclusively(isAtWork = false) { leaveRemovedProvider() }
        }
    }

    /**
     * Selects no provider any more when sync is off and the connection is gone: nobody's library
     * owns the vault of this device then, and it may make one. Its files stay, for a return. A
     * vault that still needs that library keeps the provider selected. Requires [lifecycle].
     *
     * In Swift another provider is always selected; here there may be none.
     */
    private suspend fun leaveRemovedProvider() {
        val provider = selection.current.provider ?: return
        if (selection.current.isEnabled) return
        try {
            if (backends[provider]?.locationKey() != null) return
        } catch (_: IOException) {
            return
        }
        if (withContext(background) { vault.canLeaveLibrary() }) save { it.copy(provider = null, unfinishedSwitch = null, switchedOffBy = null) }
        publish()
    }

    /** @return the round it began with, or `null` when sync runs already, is off or cannot start. */
    private suspend fun startIfNeeded(): Deferred<SyncSession.RoundEnd>? {
        var round: Deferred<SyncSession.RoundEnd>? = null
        exclusively {
            if (session == null) {
                withContext(background) { selection.reload() }
                round = openAndSync()
            }
        }
        return round
    }

    /** The app is in front of the user, or no longer. Nothing polls in the background. */
    suspend fun setForeground(isForeground: Boolean): Unit = withContext(dispatchers.confined) {
        if (isInForeground == isForeground) return@withContext
        isInForeground = isForeground
        session?.setPolling(isForeground)
        if (unsavedHalt != null) exclusively { saveOff() }
        if (isForeground) session?.activated() ?: startIfNeeded()
    }

    /**
     * The app goes to the background with everything saved: a change that is still waiting for its
     * pace is sent now. A round that runs already is waited for, and so is a start.
     *
     * @return `false` when something may be unsent and trying again later may help. A stop only
     *   the user can end is no reason to try. Cancelling the caller does not stop the round.
     */
    suspend fun pushWaitingChange(): Boolean = withContext(dispatchers.confined) {
        if (session == null) startIfNeeded()?.await()
        val current = session ?: return@withContext !selection.current.isEnabled || isSettled(issue)
        // The one that runs may have read the library before the last change. And a round may end in
        // sync with something left for the next: what was typed while it ran.
        current.finishRunning()
        if (current.hasWaitingChange) current.request().await()
        for (attempt in 1 until SETTLING_ROUNDS) {
            if (current.engine.state.value !is SyncEngineState.Idle || !current.engine.hasUnsentChanges()) break
            current.request().await()
        }
        when (current.engine.state.value) {
            // It may have failed before it read the library, so the journal says nothing.
            is SyncEngineState.Offline, is SyncEngineState.Syncing, is SyncEngineState.Disabled -> false
            is SyncEngineState.Idle -> !current.engine.hasUnsentChanges()
            else -> true
        }
    }

    /**
     * The check for what no push or poll has brought, from the background.
     *
     * @return whether sync is off or this ended in sync; `false` means that trying again later may help.
     */
    suspend fun checkForChanges(): Boolean = withContext(dispatchers.confined) {
        val round = startIfNeeded() ?: session?.request() ?: return@withContext !selection.current.isEnabled || isSettled(issue)
        round.await().state.let { it !is SyncEngineState.Offline && it !is SyncEngineState.Disabled }
    }

    /** Sync did not start, and trying again changes nothing. No issue: somebody is still at it. */
    private fun isSettled(issue: SyncStartIssue?): Boolean = unsavedHalt != null || issue != null && !issue.mayPass

    /** It goes away by itself: the disk is free again, or the key store of the system answers. */
    private val SyncStartIssue.mayPass: Boolean get() = this == SyncStartIssue.TEMPORARY || this == SyncStartIssue.KEY_UNREADABLE

    // What the user asks for

    /** One round now, whatever was waiting. */
    suspend fun syncByHand(): SyncActionResult = withContext(dispatchers.confined) {
        // What starts now begins with a round, and that is the one.
        val first = if (session == null) startIfNeeded() else null
        answer(first ?: session?.request(bypassesBackoff = true) ?: return@withContext SyncActionResult.NotRunning)
    }

    /** What [round] ends with, once [status] says so too. */
    private suspend fun answer(round: Deferred<SyncSession.RoundEnd>): SyncActionResult {
        val end = round.await()
        publish()
        return resultOf(end)
    }

    private fun resultOf(end: SyncSession.RoundEnd): SyncActionResult =
        if (end.state is SyncEngineState.Idle && end.state.lastSync != null) SyncActionResult.Done else SyncActionResult.NotSynced

    /** Turning sync on merges this library with the provider's. Turning it off changes neither. */
    suspend fun setEnabled(isEnabled: Boolean): SyncActionResult = turn(isEnabled) {}

    /** @param onOpened given the round sync begins with, if it was not on already. */
    private suspend fun turn(isEnabled: Boolean, onOpened: (Deferred<SyncSession.RoundEnd>?) -> Unit): SyncActionResult = exclusively {
        val current = selection.current
        when {
            isEnabled && (current.provider == null || !selection.isReadable) -> SyncActionResult.NotRunning
            isEnabled == current.isEnabled && (session != null || !isEnabled) -> SyncActionResult.Done
            // A provider that is off is not in the middle of anything.
            !save {
                it.copy(
                    isEnabled = isEnabled, unfinishedSwitch = it.unfinishedSwitch.takeIf { isEnabled },
                    switchedOffBy = (unsavedHalt?.copy(problem = null) ?: it.switchedOffBy).takeUnless { isEnabled },
                )
            } -> SyncActionResult.NotSaved
            else -> {
                passUnsavedHalt()
                close()
                onOpened(openAndSync())
                SyncActionResult.Done
            }
        }
    } ?: SyncActionResult.Busy

    /**
     * Returns when nothing of a sync that was stopped runs any more. [setEnabled] waits for that only
     * so long; whoever takes the key or the session away afterwards has to wait to the end.
     */
    suspend fun awaitStopped(): Unit = withContext(dispatchers.confined) { closing?.join() }

    /**
     * Syncs with [target] from now on, and with nothing else. Also starts sync that was off.
     *
     * The destination is opened and asked for its account before anything here changes; when that
     * fails, sync goes on as it was. Then the old provider is stopped, the new one is selected
     * with a single write, and its first round merges both libraries. The old provider keeps its
     * records, its base and its connection. A round that fails after that is an ordinary failed
     * round of the new provider: it is tried again, and nothing was deleted anywhere.
     *
     * It never answers a stop: a library, an account or deletions that wait for a review still do.
     *
     * @param onPhase called when a phase begins, on the confined dispatcher.
     */
    suspend fun switchTo(target: SyncProviderId, onPhase: (SyncSwitchPhase) -> Unit = {}): SyncActionResult = withContext(dispatchers.confined) {
        if (selection.isReadable && selection.current.provider == target) {
            var first: Deferred<SyncSession.RoundEnd>? = null
            turn(isEnabled = true) { first = it }.let { if (it != SyncActionResult.Done) return@withContext it }
            return@withContext first?.let { answer(it) } ?: syncByHand()
        }
        val phases = SwitchPhases(onPhase)
        try {
            var round: Deferred<SyncSession.RoundEnd>? = null
            val refused = change(target, phases) { round = session?.request(bypassesBackoff = true) }
            if (refused != null) return@withContext refused
            answer(round ?: return@withContext SyncActionResult.NotRunning)
        } finally {
            phases.isOver = true
        }
    }

    /** @return why it was not done, or `null`. */
    private suspend fun change(target: SyncProviderId, phases: SwitchPhases, onOpened: () -> Unit): SyncActionResult? =
        withLifecycle(onBusy = { SyncActionResult.Busy }) { changeAlone(target, phases, onOpened) }

    private suspend fun changeAlone(target: SyncProviderId, phases: SwitchPhases, onOpened: () -> Unit): SyncActionResult? {
        switchingTo = target
        try {
            phases.enter(SyncSwitchPhase.CHECKING_DESTINATION)
            val prepared = try {
                prepare(target, mayBeBroken = true)
            } catch (failure: SyncStartFailure) {
                return SyncActionResult.DestinationRefused(issue = failure.issue)
            }
            var isTaken = false
            try {
                // Cancelling is possible until here.
                prepared.connection.transport.preflightScope()
                return withContext(NonCancellable) {
                    if (!close()) return@withContext SyncActionResult.Busy.also { openAndSync() }
                    val source = selection.current.provider
                    val location = prepared.locations.locationKey
                    val isSaved = save {
                        SyncSelection(
                            target, isEnabled = true, location = location,
                            unfinishedSwitch = source?.let { from -> ProviderSwitch(from, target, location) },
                        )
                    }
                    if (!isSaved) return@withContext SyncActionResult.NotSaved.also { openAndSync() }
                    passUnsavedHalt()
                    phases.enter(SyncSwitchPhase.COMPARING_LIBRARIES)
                    isTaken = true
                    open(prepared, phases)
                    onOpened()
                    null
                }
            } catch (failure: SyncTransportFailure) {
                return SyncActionResult.DestinationRefused(failure = failure)
            } finally {
                if (!isTaken) withContext(NonCancellable) { prepared.connection.transport.shutdown() }
            }
        } finally {
            switchingTo = null
        }
    }

    /** Performs [action] if it is the one [status] offers. A stop never ends in any other way. */
    suspend fun performRecovery(action: SyncRecoveryAction): SyncActionResult = withContext(dispatchers.confined) {
        publish()
        if (status.value.recoveryAction != action) return@withContext SyncActionResult.ActionUnavailable
        val current = session
        if (current != null) {
            current.engine.performRecovery(action)
            // A stop that is still there, or another one, is what the user sees next.
            publish()
            if (current.engine.state.value.isHalted) return@withContext SyncActionResult.NotSynced
            return@withContext answer(current.request(bypassesBackoff = true))
        }
        var round: Deferred<SyncSession.RoundEnd>? = null
        val result = exclusively {
            if (session != null) return@exclusively SyncActionResult.ActionUnavailable
            // An engine that is still winding down writes the same files.
            if (!close()) return@exclusively SyncActionResult.Busy
            val isDone = when {
                store.state.value.phase == LibraryPhase.QUARANTINED -> recoverLibrary()
                issue == SyncStartIssue.CHECKPOINT_UNREADABLE -> repairCheckpoint()
                else -> true
            }
            if (isDone) {
                passUnsavedHalt()
                round = openAndSync()
            }
            publish()
            if (isDone) SyncActionResult.Done else SyncActionResult.NotSynced
        } ?: SyncActionResult.Busy
        if (result != SyncActionResult.Done || !selection.current.isEnabled) return@withContext result
        answer(round ?: return@withContext SyncActionResult.NotRunning)
    }

    /** Check Again without an engine: sync is off, or cannot start. */
    private suspend fun recoverLibrary(): Boolean {
        val recovery = UnsyncedRecovery(store, storage, io, background, lockTimeoutMillis) {
            fences.raise(library.project(emptyMap(), inReview = true).envelopes, except = null)
        }
        return recovery.checkAgain() == UnsyncedRecovery.Result.FINISHED
    }

    private suspend fun repairCheckpoint(): Boolean {
        val provider = selection.current.provider ?: return false
        return try {
            val locations = backends[provider]?.locationKey()?.let(storage::protocolLocations) ?: return false
            CheckpointRepair(storage, locations, library, fences, store.deviceId, io, background, now).run()
            true
        } catch (failure: SyncStartFailure) {
            issue = failure.issue
            false
        } catch (_: LibrarySyncFailure) {
            false
        } catch (_: IOException) {
            false
        }
    }

    /**
     * A connection was made, renewed, changed or removed while sync ran, was off, or could not
     * start. An open one is opened again also at the same location: it has the old credentials.
     * That begins with a round. While something else has the session for long, it is done afterwards,
     * and also when the caller is cancelled while it waits: a screen may be gone by then.
     */
    suspend fun connectionsChanged(): Unit = withContext(dispatchers.confined) {
        hasNewConnection = true
        scope.launch(dispatchers.confined) {
            if (useNewConnection() || reconnecting?.isActive == true) return@launch
            reconnecting = scope.launch(dispatchers.confined) {
                while (hasNewConnection) useNewConnection()
            }
        }.join()
    }

    /** @return `false` when something else had the session all the time. */
    private suspend fun useNewConnection(): Boolean = exclusively {
        if (hasNewConnection) {
            hasNewConnection = false
            leaveRemovedProvider()
            reopen()
            publish()
        }
        true
    } == true

    // The setup of a Git library

    /**
     * Git is what sync runs with, or what its last round still runs with. Not while sync is off:
     * nothing then depends on the connection, and a device that knows no other provider could
     * otherwise never change its repository. (In Swift the selection alone counts, and the way
     * out is another provider.)
     */
    override val isGitActive: Boolean
        get() = working == SyncProviderId.GIT || selection.current.let { it.isEnabled && it.provider == SyncProviderId.GIT }

    override val isGitSelected: Boolean get() = selection.current.provider == SyncProviderId.GIT

    override val hasUnfinishedProviderSwitch: Boolean get() = switchingTo != null || selection.current.unfinishedSwitch != null

    override fun mayMoveGitTo(syncStateFolderKey: String): Boolean {
        if (switchingTo == SyncProviderId.GIT) return false
        val switch = selection.current.unfinishedSwitch?.takeIf { it.target == SyncProviderId.GIT } ?: return true
        return switch.targetLocation == syncStateFolderKey
    }

    override fun mayRemoveGit(): Boolean =
        selection.isReadable && !isGitActive && switchingTo != SyncProviderId.GIT &&
            selection.current.unfinishedSwitch?.target != SyncProviderId.GIT

    override val isWaitingForVault: Boolean
        get() = (status.value.state as? SyncRunState.Engine)?.state is SyncEngineState.WaitingForVault

    override val heldRecords: Map<UUID, SyncHoldReason> get() = status.value.heldRecords

    override val attentionDetail: String?
        get() {
            val state = (status.value.state as? SyncRunState.Engine)?.state as? SyncEngineState.NeedsAttention
            return (state?.cause as? SyncEngineState.NeedsAttention.Cause.BackendRefused)?.detail
        }

    override suspend fun syncNow(): GitSyncRoundResult = withContext(dispatchers.confined) {
        val current = session ?: return@withContext GitSyncRoundResult.NOT_SYNCED
        // A conflict takes more than one: its copy, then the winner, then the proof that both are there.
        repeat(SETTLING_ROUNDS) {
            val end = current.request(bypassesBackoff = true).await()
            val isSynced = resultOf(end) == SyncActionResult.Done && end.report.quarantined == 0 && end.report.deferred == 0
            if (!isSynced) return@withContext GitSyncRoundResult.NOT_SYNCED
            if (!current.engine.hasUnsentChanges()) {
                if (current.engine.heldRecords.value.isEmpty()) return@withContext GitSyncRoundResult.SYNCED
                // Whoever is told so reads [heldRecords] next.
                publish()
                return@withContext GitSyncRoundResult.HELD_BACK
            }
        }
        GitSyncRoundResult.NOT_SYNCED
    }

    override suspend fun <T> withSyncStopped(block: suspend () -> T): T = withLifecycle(onBusy = { throw GitSyncBusyException() }) {
        try {
            if (!withContext(dispatchers.confined + NonCancellable) { close() }) throw GitSyncBusyException()
            block()
        } finally {
            withContext(dispatchers.confined + NonCancellable) { openAndSync() }
        }
    }

    override suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor? = withContext(background) {
        val locations = storage.protocolLocations(syncStateFolderKey) ?: return@withContext null
        val pair = ProviderFiles(storage, locations, io).load()
        (pair as? ProviderFiles.Pair.Usable)?.base?.let(SyncBase::cursor)
    }

    private companion object {
        /** Beside base and journal. Names the key their records are sealed with. */
        const val KEY_FINGERPRINT_FILE = "key-fingerprint"

        const val START_RETRY_MILLIS = 60_000L

        /** How many rounds may follow each other until everything of this device is sent. */
        const val SETTLING_ROUNDS = 3

        /** A round that does not answer its cancellation for this long is in a call that cannot be interrupted. */
        const val STOP_LIMIT_MILLIS = 15_000L
        const val BUSY_LIMIT_MILLIS = 10_000L

        val LIBRARY_QUARANTINED =
            SyncEngineState.Halted(HaltReason.LOCAL_LIBRARY_QUARANTINED, SyncHaltCode.LIBRARY_QUARANTINED.detail())

        /** The same when there was no file: the code its halt has on the disk, too. */
        val LIBRARY_MISSING =
            SyncEngineState.Halted(HaltReason.LOCAL_LIBRARY_QUARANTINED, HaltDetail.of(LibraryQuarantine.MISSING_CODE))
    }
}
