package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.BodyPurpose
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.PendingRecoveryKey
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.platform.DeviceAuthenticator
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.security.diagnosticFailure
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageOperation
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.StoreFailure
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultKeyStore
import com.khm.snippets.core.vault.VaultProviderPolicy
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import com.khm.snippets.android.data.BodyVersion
import com.khm.snippets.android.data.BodyBase

/**
 * [SecureVault] over `core.vault`: the session, the vault file and the moves between the two
 * halves of the library.
 *
 * The session blocks on files and on the Keystore under its own lock, so nothing here touches it
 * on the main thread. Three things are added to it:
 *
 * - **Locking saves first.** The hooks of open editors run on the main thread and save through
 *   [updateBody]; then every save that is under way ends, and only then the session closes. The
 *   timer that ends a session at its deadline is therefore here and not the session's own.
 * - **One operation at a time.** Anything that may prompt waits its turn, so prompts are never
 *   stacked. [lock] does not wait: it has to work while a prompt is up.
 * - **A half-finished move is repaired at once,** not at the next launch.
 *
 * @param showLibrary Publishes the library after a move, before the function that made it returns.
 */
class CoreSecureVault(
    private val store: LibraryStore,
    keyStore: VaultKeyStore,
    private val prompt: DeviceVaultAuthenticator,
    private val device: DeviceAuthenticator,
    private val clock: MonotonicClock,
    private val scope: CoroutineScope,
    private val main: CoroutineDispatcher,
    private val io: CoroutineDispatcher,
    private val policy: VaultProviderPolicy = VaultProviderPolicy.LocalOnly,
    private val owner: StateFlow<VaultOwner> = MutableStateFlow(VaultOwner.Device),
    private val diagnostics: Diagnostics = Diagnostics.None,
    idleWindowMillis: Long = VaultSession.DEFAULT_IDLE_WINDOW_MILLIS,
    private val showLibrary: suspend () -> Unit = {},
) : SecureVault {
    val session = VaultSession(keyStore, prompt, clock, idleWindowMillis, expiryScope = null, keyStoreContext = io)

    private val opened = CompletableDeferred<SecureSnippetStore>()
    private val turn = Mutex()

    /** Held while a body is written, and to close the session. */
    private val bodies = Mutex()
    private val hooks = CopyOnWriteArrayList<suspend () -> Unit>()
    private var expiry: Job? = null

    private val published = MutableStateFlow<VaultState>(VaultState.NoVault)
    private val sequence = AtomicLong()
    private var publishedSequence = 0L

    @Volatile private var secure: SecureSnippetStore? = null
    @Volatile private var isDeviceSecure = true

    /** The session is open for one operation. Nobody else may see or use that. */
    @Volatile private var isOneUse = false
    @Volatile private var isOpen = false
    @Volatile private var openedAt = 0L
    @Volatile private var closing: VaultLockCause? = null
    @Volatile private var lastLock: VaultLockCause? = null

    // Under `turn`: what the user is being shown and has not acknowledged.
    private var creation: Pair<PendingRecoveryKey, SecureSnippetStore.PendingVaultCreation>? = null
    private var addition: Pair<PendingRecoveryKey, SecureSnippetStore.PendingRecoveryKeyAddition>? = null

    override val state: StateFlow<VaultState> = published.asStateFlow()

    init {
        session.addStateListener(::onSessionState)
    }

    /** The library is loaded and [secureStore] is its vault. Blocks. */
    internal fun open(secureStore: SecureSnippetStore) {
        secure = secureStore
        isDeviceSecure = device.isDeviceSecure
        publish()
        opened.complete(secureStore)
        // The vault can appear, change its key or become readable through any path of the store.
        scope.launch(io) { secureStore.revision.collect { publish() } }
        scope.launch(io) { owner.collect { publish() } }
    }

    /** Asks the device again: the screen lock may have been set or removed, and the key with it. */
    suspend fun refresh() {
        val secureStore = secure ?: return
        withContext(io) {
            isDeviceSecure = device.isDeviceSecure
            if (secureStore.isUnreadable) {
                secureStore.reload()
            } else {
                secureStore.document?.kid?.let(session::adopt)
            }
            publish()
        }
    }

    // region State

    /** Runs under the session's lock, on the thread that changed it. */
    private fun onSessionState(state: VaultSession.State) {
        when (state) {
            VaultSession.State.UNLOCKED -> if (!isOneUse) {
                openedAt = clock.nowMillis()
                lastLock = null
                isOpen = true
                expiry?.cancel()
                expiry = scope.launch(io) { lockAtDeadline() }
            }
            VaultSession.State.LOCKED, VaultSession.State.NO_KEY -> if (isOpen) {
                isOpen = false
                lastLock = closing ?: expiryCause()
                expiry?.cancel()
            }
        }
        publish()
    }

    private suspend fun lockAtDeadline() {
        while (true) {
            val remaining = (session.deadlineMillis ?: return) - clock.nowMillis()
            // Reads and saves move the deadline without a word: look again when it was due.
            if (remaining > 0) {
                delay(remaining)
                continue
            }
            // Not in this job, which the lock cancels.
            scope.launch { lock(expiryCause()) }
            return
        }
    }

    private fun expiryCause(): VaultLockCause =
        if (clock.nowMillis() >= openedAt + VaultSession.MAXIMUM_WINDOW_MILLIS) VaultLockCause.SessionExpired else VaultLockCause.IdleTimeout

    /** The number is taken before anything is read, so an older picture never replaces a newer one. */
    private fun publish() {
        val number = sequence.incrementAndGet()
        val next = current()
        synchronized(sequence) {
            if (number < publishedSequence) return
            publishedSequence = number
            published.value = next
        }
    }

    private fun current(): VaultState {
        val secureStore = secure ?: return VaultState.NoVault
        if (secureStore.isUnreadable) return VaultState.Unavailable(VaultUnavailableCause.Unreadable, owner.value)
        if (!secureStore.hasVault) return VaultState.NoVault
        if (!isDeviceSecure) return VaultState.Unavailable(VaultUnavailableCause.NoScreenLock, owner.value)
        val owner = owner.value
        val details = VaultDetails(owner, hasRecoveryKey = secureStore.hasRecoveryKey)
        if (session.state.value == VaultSession.State.NO_KEY) return VaultState.KeyMissing(owner)
        val deadline = if (isOneUse) null else session.deadlineMillis
        return if (deadline == null) VaultState.Locked(details, lastLock) else VaultState.Unlocked(details, deadline)
    }

    // endregion

    // region Bodies

    override suspend fun reveal(id: UUID): VaultResult<String> = operation { secureStore ->
        val record = secureStore.record(id) ?: return@operation VaultResult.Failure(VaultError.SnippetMissing)
        unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
        session.unlock(VaultAuthenticationReason.Reveal(record.shell.displayName)).fill(0)
        VaultResult.Success(secureStore.content(id))
    }

    override suspend fun unlock(name: String): VaultResult<Unit> = operation { secureStore ->
        unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
        session.unlock(VaultAuthenticationReason.Reveal(name)).fill(0)
        VaultResult.Success(Unit)
    }

    override suspend fun <T> withBodyOnce(id: UUID, purpose: BodyPurpose, use: suspend (body: String) -> T): VaultResult<T> {
        // Ends an open session, so a revealed body hides and its last edit is saved.
        lock(VaultLockCause.OneUseAuthentication)
        val leased = operation { secureStore ->
            val record = secureStore.record(id) ?: return@operation VaultResult.Failure(VaultError.SnippetMissing)
            unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
            val name = record.shell.displayName
            val reason = if (purpose == BodyPurpose.Copy) VaultAuthenticationReason.Copy(name) else VaultAuthenticationReason.Insert(name)
            VaultResult.Success(oneUse { secureStore.leaseContent(id, reason) })
        }
        return when (leased) {
            VaultResult.Cancelled -> VaultResult.Cancelled
            is VaultResult.Failure -> leased
            is VaultResult.Success -> leased.value.use { lease ->
                // The one copy that cannot be wiped is made at the last moment.
                val body = lease.makeUtf8String() ?: return@use VaultResult.Failure(VaultError.InvalidText)
                VaultResult.Success(use(body))
            }
        }
    }

    override fun bodyVersion(id: UUID): BodyVersion? {
        if (!opened.isCompleted) return null
        return opened.getCompleted().record(id)?.let { BodyVersion(it.contentHash) }
    }

    /** Never waits for a prompt: [lock] waits for it. */
    override suspend fun updateBody(id: UUID, body: String, base: BodyBase?): VaultResult<BodyVersion> {
        val secureStore = opened.await()
        return bodies.withLock {
            withContext(io) {
                if (!session.isUnlocked || isOneUse) return@withContext VaultResult.Failure(VaultError.Locked)
                try {
                    val hash = if (base != null) {
                        secureStore.setContent(body, id, SecureSnippetStore.BodyBase(base.version.contentHash, base.shell))
                    } else {
                        secureStore.setContent(body, id)
                        secureStore.record(id)?.contentHash ?: return@withContext VaultResult.Failure(VaultError.SnippetMissing)
                    }
                    VaultResult.Success(BodyVersion(hash))
                } catch (_: VaultSession.Failure.Locked) {
                    VaultResult.Failure(VaultError.Locked)
                } catch (failure: Exception) {
                    failed(failure, DiagnosticStorageOperation.WRITE)
                }
            }
        }.also { if (it is VaultResult.Success) showLibrary() }
    }

    /**
     * For [LibraryStore.update]: the text typed for [id], which is secure now, as a secure copy
     * beside it. False when no session is open for the user. Blocks.
     *
     * @throws SecureSnippetStore.Failure when the vault is open and did not take it.
     */
    internal fun keepIfOpen(id: UUID, typed: Snippet): Boolean {
        val secureStore = secure ?: return false
        if (!session.isUnlocked || isOneUse) return false
        return try {
            secureStore.addTypedCopy(id, typed) { copy -> store.state.value.ordinary.any { it.id == copy } }
            true
        } catch (_: VaultSession.Failure) {
            false
        }
    }

    // endregion

    // region Moves

    override suspend fun makeSecure(id: UUID): VaultResult<Unit> = operation { secureStore ->
        unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
        if (!secureStore.hasVault) {
            return@operation VaultResult.Failure(
                setupMissing() ?: if (policy.isLibraryVaultUndecided) VaultError.CloudVaultUndecided else VaultError.NoKey,
            )
        }
        if (store.state.value.ordinary.none { it.id == id }) return@operation VaultResult.Failure(VaultError.SnippetMissing)
        session.unlock(VaultAuthenticationReason.MakeSecure).fill(0)
        move(secureStore) { secureStore.promote(id, notifyChange = false) }
    }

    override suspend fun makeOrdinary(id: UUID): VaultResult<Unit> {
        lock(VaultLockCause.OneUseAuthentication)
        return operation { secureStore ->
            if (!secureStore.isSecure(id)) return@operation VaultResult.Failure(VaultError.SnippetMissing)
            unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
            oneUse {
                try {
                    session.unlock(VaultAuthenticationReason.MakeOrdinary).fill(0)
                    move(secureStore) { secureStore.demote(id, notifyChange = false) }
                } finally {
                    session.lock()
                }
            }
        }
    }

    /**
     * Runs [change] with the store's writes held back, so the two files and what is on screen
     * change together. If it fails, its first half may be on disk: that is put right now.
     */
    private suspend fun move(secureStore: SecureSnippetStore, change: () -> Unit): VaultResult<Unit> {
        val result = try {
            store.changeOnDisk(ChangeOrigin.LOCAL, change)
        } catch (failure: Exception) {
            if (failure !is CancellationException) {
                store.changeOnDisk(ChangeOrigin.LOCAL) { secureStore.reconcileInterruptedMove() }
                showLibrary()
            }
            throw failure
        }
        showLibrary()
        return when (result) {
            is StoreResult.Success -> VaultResult.Success(Unit)
            is StoreResult.Failure ->
                VaultResult.Failure(if (result.reason is StoreFailure.WriteFailed) VaultError.WriteFailed else VaultError.Unknown)
        }
    }

    // endregion

    // region Setup and recovery

    override suspend fun prepareVaultSetup(): VaultResult<PendingRecoveryKey?> = operation { secureStore ->
        if (!isDeviceSecure) return@operation VaultResult.Failure(VaultError.ScreenLockRequired)
        val ticket = secureStore.prepareVaultCreationIfNeeded() ?: return@operation VaultResult.Success(null)
        creation?.second?.cancel()
        VaultResult.Success(shown(ticket.recoveryKeyText).also { creation = it to ticket })
    }

    override suspend fun commitVaultSetup(pending: PendingRecoveryKey): VaultResult<Unit> = operation { secureStore ->
        val ticket = creation?.takeIf { it.first === pending }?.second ?: return@operation VaultResult.Failure(VaultError.SetupChanged)
        if (!isDeviceSecure) return@operation VaultResult.Failure(VaultError.ScreenLockRequired)
        secureStore.commitVaultCreation(ticket)
        creation = null
        VaultResult.Success(Unit)
    }

    override suspend fun prepareRecoveryKey(): VaultResult<PendingRecoveryKey> {
        lock(VaultLockCause.OneUseAuthentication)
        return operation { secureStore ->
            unusable(secureStore)?.let { return@operation VaultResult.Failure(it) }
            if (!secureStore.hasVault) return@operation VaultResult.Failure(VaultError.NoKey)
            val ticket = oneUse {
                session.withOneUseAuthentication(VaultAuthenticationReason.CreateRecoveryKey) { secureStore.prepareRecoveryKeyAddition() }
            } ?: return@operation VaultResult.Failure(VaultError.SetupChanged)
            addition?.second?.cancel()
            VaultResult.Success(shown(ticket.recoveryKeyText).also { addition = it to ticket })
        }
    }

    override suspend fun commitRecoveryKey(pending: PendingRecoveryKey): VaultResult<Unit> = operation { secureStore ->
        val ticket = addition?.takeIf { it.first === pending }?.second ?: return@operation VaultResult.Failure(VaultError.SetupChanged)
        val isAdded = secureStore.commitRecoveryKeyAddition(ticket)
        addition = null
        if (isAdded) VaultResult.Success(Unit) else VaultResult.Failure(VaultError.SetupChanged)
    }

    override fun discard(pending: PendingRecoveryKey) {
        scope.launch {
            turn.withLock {
                creation?.takeIf { it.first === pending }?.let {
                    it.second.cancel()
                    creation = null
                }
                addition?.takeIf { it.first === pending }?.let {
                    it.second.cancel()
                    addition = null
                }
            }
        }
    }

    private fun shown(text: String) = PendingRecoveryKey(RecoveryKey.normalized(text))

    override suspend fun restoreKey(recoveryKey: String): VaultResult<Unit> = operation { secureStore ->
        if (!secureStore.hasVault) return@operation VaultResult.Failure(VaultError.NoKey)
        if (!isDeviceSecure) return@operation VaultResult.Failure(VaultError.ScreenLockRequired)
        secureStore.restoreKey(recoveryKey)
        VaultResult.Success(Unit)
    }

    override suspend fun removeVault(): VaultResult<Unit> {
        if (policy.syncIsEnabled) return VaultResult.Failure(VaultError.SyncIsOn)
        lock(VaultLockCause.Manual)
        return operation { secureStore ->
            move(secureStore) { secureStore.forgetEverything() }.also { lastLock = null }
        }
    }

    // endregion

    // region Locking

    override suspend fun lock(cause: VaultLockCause) = withContext(NonCancellable) {
        if (!session.isUnlocked) {
            // Nothing to save. Leaving the app also withdraws a prompt that is still up.
            if (cause == VaultLockCause.LeftApp) withContext(io) { session.lock() }
            return@withContext
        }
        if (!isOneUse) {
            withContext(main) {
                for (hook in hooks) {
                    try {
                        hook()
                    } catch (_: Exception) {
                        // A failing editor must not keep the vault open.
                    }
                }
            }
        }
        bodies.withLock {
            withContext(io) {
                closing = cause
                try {
                    session.lock()
                } finally {
                    closing = null
                }
            }
        }
    }

    override fun addPreLockHook(hook: suspend () -> Unit): AutoCloseable {
        hooks += hook
        return AutoCloseable { hooks -= hook }
    }

    // endregion

    // region Plumbing

    /** For the backup, which authenticates through [session] itself: its turn, and nobody sees the session open. */
    internal suspend fun <T> withOwnerOnce(block: suspend () -> T): T {
        lock(VaultLockCause.OneUseAuthentication)
        return turn.withLock {
            withContext(io) { isDeviceSecure = device.isDeviceSecure }
            oneUse(block)
        }
    }

    /** What went wrong inside [withOwnerOnce]; null for what the vault does not know. */
    internal fun failureOf(failure: Exception): VaultResult<Nothing>? = vaultFailureOf(failure, prompt.lastResult, keyMissing())

    private suspend fun <T> oneUse(block: suspend () -> T): T {
        isOneUse = true
        try {
            return block()
        } finally {
            isOneUse = false
            publish()
        }
    }

    private suspend fun <T> operation(block: suspend (SecureSnippetStore) -> VaultResult<T>): VaultResult<T> {
        val secureStore = opened.await()
        return turn.withLock {
            withContext(io) {
                isDeviceSecure = device.isDeviceSecure
                try {
                    block(secureStore)
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (failure: Exception) {
                    failed(failure, DiagnosticStorageOperation.READ)
                } finally {
                    publish()
                }
            }
        }
    }

    private fun failed(failure: Exception, operation: DiagnosticStorageOperation): VaultResult<Nothing> {
        val result = vaultFailureOf(failure, prompt.lastResult, keyMissing()) ?: VaultResult.Failure(VaultError.Unknown)
        val error = (result as? VaultResult.Failure)?.error
        if (error == VaultError.Unknown || error == VaultError.WriteFailed) {
            diagnostics.record(DiagnosticEvent.StorageFailure(DiagnosticStorageArea.VAULT, operation, diagnosticFailure(failure)))
        }
        return result
    }

    private fun unusable(secureStore: SecureSnippetStore): VaultError? = when {
        secureStore.isUnreadable -> VaultError.Unknown
        !isDeviceSecure -> VaultError.ScreenLockRequired
        secureStore.hasVault && session.state.value == VaultSession.State.NO_KEY -> keyMissing()
        else -> null
    }

    private fun keyMissing(): VaultError = setupMissing() ?: VaultError.KeyNotOnDevice

    /** The vault is a library's, and only its setup can bring it here. Null for a local one. */
    private fun setupMissing(): VaultError? = when (owner.value) {
        VaultOwner.Device -> null
        VaultOwner.GitLibrary -> VaultError.GitVaultSetupRequired
        VaultOwner.ICloudLibrary -> VaultError.ICloudVaultSetupRequired
    }

    // endregion
}
