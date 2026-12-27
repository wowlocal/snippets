package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import com.khm.snippets.core.vault.VaultAuthenticator
import com.khm.snippets.core.wire.PortableKeyBundle
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * This device's Snippets Cloud account and the way to its library's key
 * (`SnippetsCloudAccountBootstrap.swift`, `SnippetsCloudAccountKeySignInFlow.swift`).
 *
 * Two things are needed to sync: a sign-in, and the key the library is encrypted with, which the
 * server never has. An empty library gets its key here. Any other key comes from a device that has
 * it, or out of the recovery envelope at the server with the kit the user has saved.
 *
 * - Operations run one at a time. Each throws [CloudAccountFailure], and has then changed nothing
 *   or left a step that the same call finishes. The process may die anywhere.
 * - A new key is never made because an answer was missing, and a step is only forgotten when the
 *   server has said that it can no longer succeed.
 * - The device owner is asked in here, by [owner], before a key, a kit or the account key leaves
 *   the device. No screen can skip that.
 * - After a change of the connection [connectionChanged] is called, so that sync takes it up.
 *
 * One per process: it can only be made from a [CloudFeature], and without one nothing in the app
 * reaches the service. Main-safe.
 */
class CloudAccount internal constructor(
    internal val http: CloudHttp,
    secrets: CloudSecretStore,
    private val owner: VaultAuthenticator,
    private val background: CoroutineDispatcher,
    private val now: () -> Long,
    private val pause: suspend (Long) -> Unit,
) : CloudAccountOperations, AutoCloseable {
    constructor(feature: CloudFeature, secrets: CloudSecretStore, owner: VaultAuthenticator, background: CoroutineDispatcher = Dispatchers.IO) :
        this(CloudHttp(feature), secrets, owner, background, { System.currentTimeMillis() / 1_000 }, { delay(it) })

    /** Set by whoever runs sync, before the first operation. Called without a lock of this class. */
    @Volatile var connectionChanged: suspend () -> Unit = {}

    private val origin = http.origin
    private val scope = CoroutineScope(SupervisorJob() + background)
    private val store = CloudStateStore(secrets, origin, background)
    private val keys = CloudKeyStore(secrets)
    private val auth = CloudAuth(http, store, scope, now)
    private val operations = Mutex()
    private val publishing = Mutex()

    // Only true of this process.
    private var isKitConfirmed = false
    private var isKitReplaced = false

    private val shown = MutableStateFlow(CloudAccountState(CloudStage.UNAVAILABLE))

    override val state: StateFlow<CloudAccountState> get() = shown

    init {
        // Sync finds out that the server has ended the sign-in, not an operation of the user.
        scope.launch {
            store.latest.filterNotNull().map { it.session?.isEnded }.distinctUntilChanged().drop(1).collect { if (!operations.isLocked) publish() }
        }
    }

    override fun close() {
        scope.cancel()
        http.close()
    }

    override fun toString(): String = "CloudAccount(redacted)"

    // The frame of every operation

    private suspend fun <T> operation(work: suspend () -> T): T {
        var before: Any? = null
        var after: Any? = null
        try {
            return operations.withLock {
                try {
                    before = connection()
                    finishErasing()
                    work()
                } finally {
                    withContext(NonCancellable) {
                        publish()
                        after = connection()
                    }
                }
            }
        } catch (failure: CloudFailure) {
            throw failure.toAccountFailure()
        } finally {
            if (before != after) withContext(NonCancellable) { connectionChanged() }
        }
    }

    /** What sync depends on; `null` when it cannot be told. */
    private suspend fun connection(): Any? = try {
        val state = store.current()
        listOf(state.library?.address(origin), state.library?.scopeBinding, state.session?.accountId, state.session?.isEnded, state.isSetupUnfinished, state.isSigningOut, hasKey(state))
    } catch (_: CloudAccountFailure) {
        null
    }

    private suspend fun publish() = publishing.withLock {
        shown.value = try {
            stateOf(store.current())
        } catch (failure: CloudAccountFailure) {
            CloudAccountState(if (failure.problem == CloudProblem.CREDENTIALS_UNREADABLE) CloudStage.UNREADABLE else CloudStage.UNAVAILABLE)
        }
    }

    private suspend fun stateOf(state: CloudState): CloudAccountState {
        val session = state.session
        val library = state.library
        val stage = when {
            state.isSigningOut -> CloudStage.SIGN_OUT_UNFINISHED
            session == null -> CloudStage.SIGNED_OUT
            library == null || state.isSetupUnfinished -> CloudStage.SETUP_UNFINISHED
            hasKey(state) -> CloudStage.READY
            pendingPairing(state) != null -> CloudStage.WAITING_FOR_APPROVAL
            else -> CloudStage.KEY_REQUIRED
        }
        if (session == null) return CloudAccountState(stage)
        return CloudAccountState(
            stage, CloudDisplayIds.account(session.accountId), library?.let { option(it.serverInstanceId, it.spaceId, it.role) },
            session.accountKey != null, session.accountKey != null && state.isAccountKeyUnsaved, session.isEnded,
            approval(state).takeIf { stage == CloudStage.READY }, kitStatus(state),
            hasUnsavedKit = state.unsavedKit != null && !isKitReplaced || state.recovery?.expectedVersion != null,
            unfinishedLibraries = library?.let { current ->
                (state.recoveries.keys - current.spaceId).map { CloudUnfinishedLibrary(it, CloudDisplayIds.library(current.serverInstanceId, it)) }
            }.orEmpty(),
        )
    }

    private fun kitStatus(state: CloudState): CloudKitStatus = when {
        state.recovery?.expectedVersion != null -> CloudKitStatus.REPLACEMENT_NOT_SAVED
        state.unsavedKit != null && isKitReplaced -> CloudKitStatus.REPLACED
        state.unsavedKit?.isReplacement == true -> CloudKitStatus.REPLACEMENT_NOT_SAVED
        state.verifiedKit == null -> CloudKitStatus.NOT_SAVED
        isKitReplaced -> CloudKitStatus.REPLACED
        isKitConfirmed -> CloudKitStatus.VERIFIED
        else -> CloudKitStatus.UNCONFIRMED
    }

    private fun approval(state: CloudState): CloudApproval? =
        pendingDeviceApproval(state)?.let { CloudApproval(CloudApproval.Kind.DEVICE_SIGN_IN, it.request.confirmationCode) }
            ?: pendingApproval(state)?.let { CloudApproval(CloudApproval.Kind.PAIRING, it.confirmationCode) }

    private fun option(instance: UUID, space: UUID, role: CloudRole) =
        CloudLibraryOption(space, CloudDisplayIds.library(instance, space), CloudLibraryRole.valueOf(role.name))

    override suspend fun refresh() = operation { store.current(); Unit }

    override suspend fun cleanUp() = operation { auth.revokeRetired() }

    // The key of the library

    private suspend fun <T> withKey(state: CloudState, use: suspend (ByteArray) -> T): T {
        val library = state.library ?: fail(CloudProblem.LIBRARY_KEY_REQUIRED)
        val material = storedKey(library.address(origin)) ?: fail(CloudProblem.LIBRARY_KEY_REQUIRED)
        try {
            return use(material)
        } finally {
            material.fill(0)
        }
    }

    private suspend fun storedKey(address: CloudLibraryAddress): ByteArray? =
        withContext(background) { CloudStateStore.storing { keys.material(address) } }

    private suspend fun hasKey(state: CloudState): Boolean = state.library?.let { storedKey(it.address(origin)) }?.fill(0) != null

    /** Not interrupted: the state that goes with it follows. */
    private suspend fun install(material: ByteArray, library: CloudLibrary, then: (CloudState) -> CloudState) = withContext(NonCancellable) {
        withContext(background) { CloudStateStore.storing { keys.install(material, library.address(origin)) } }
        store.update(then)
    }

    private fun client(library: CloudLibrary) = CloudLibraryClient(http, auth.account, library, now)

    /** The library to work with, for what needs a finished sign-in. */
    private fun chosen(state: CloudState): CloudLibrary {
        if (state.isSigningOut) fail(CloudProblem.CLEANUP_REQUIRED)
        if (state.session?.isEnded != false) fail(CloudProblem.SIGN_IN_REQUIRED)
        return state.library ?: fail(CloudProblem.LIBRARY_SELECTION_REQUIRED)
    }

    private fun setUp(state: CloudState): CloudLibrary = chosen(state).also { if (state.isSetupUnfinished) fail(CloudProblem.SETUP_INCOMPLETE) }

    private suspend fun askOwner(reason: VaultAuthenticationReason) {
        val result = try {
            owner.authenticate(reason)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            VaultAuthenticationResult.FAILED
        }
        if (result != VaultAuthenticationResult.SUCCESS) throw CloudAccountFailure(CloudProblem.OWNER_NOT_CONFIRMED, authentication = result)
    }

    // Signing in

    override suspend fun offersDeviceSignIn(): Boolean = try {
        CloudDiscovery.ask(http).supportsDeviceSignIn
    } catch (failure: CloudFailure) {
        throw failure.toAccountFailure()
    }

    override suspend fun createAccount(chooser: CloudLibraryChooser): CloudSignIn = operation {
        val discovery = beforeSignIn()
        // Whatever library the new account gets, it is another one.
        requireSafeChange(store.current(), next = null, chooser)
        auth.creatingAccount { candidate -> connect(candidate, discovery, chooser, target = null, isNew = true) }
    }

    override suspend fun signIn(typedKey: String, chooser: CloudLibraryChooser, resumesSetup: Boolean): CloudSignIn {
        val key = CloudAccountKey.typed(typedKey) ?: fail(CloudProblem.ACCOUNT_KEY_MALFORMED)
        return operation {
            val discovery = beforeSignIn()
            val target = if (resumesSetup) store.current().library else null
            auth.signingIn(key) { candidate -> connect(candidate, discovery, chooser, target, isNew = false) }
        }
    }

    private suspend fun beforeSignIn(): CloudDiscovery {
        if (store.current().isSigningOut) fail(CloudProblem.CLEANUP_REQUIRED)
        auth.revokeRetired()
        return CloudDiscovery.ask(http)
    }

    private suspend fun connect(
        candidate: CloudAuth.Candidate, discovery: CloudDiscovery, chooser: CloudLibraryChooser, target: CloudLibrary?, isNew: Boolean,
    ): CloudSignIn {
        val spaces = CloudSpaces(http, candidate, discovery.serverInstanceId)
        val before = store.current()
        val approved = candidate.approved
        val space = when {
            approved != null -> spaces.get(approved.spaceId) ?: fail(CloudProblem.DEVICE_SIGN_IN_LIBRARY_MISSING)
            target != null -> spaces.get(target.spaceId)
                ?.takeIf { it.scope.serverInstanceId == target.serverInstanceId && it.role.canWrite } ?: fail(CloudProblem.RESUME_ACCOUNT_MISMATCH)
            else -> resolve(spaces, before.library, chooser)
        }
        if (!space.role.canWrite) fail(CloudProblem.READ_ONLY_LIBRARY)
        val library = CloudLibrary(space)
        if (approved != null && before.library != null && before.library.address(origin) != library.address(origin)) {
            askToChange(chooser, before.library, listOf(space))
        }
        // A new account exists by now: whether it may was asked before.
        if (!isNew) requireSafeChange(before, library, chooser)
        val pairing = approved?.let { approvedPairing(candidate, library, it) }
        store.update { state ->
            // Renewed meanwhile, perhaps; never another account's.
            val session = state.candidate ?: fail(CloudProblem.SIGN_IN_REQUIRED)
            val sameAccount = state.session?.takeIf { it.accountId == session.accountId }
            // The device that let this one in did not send the key. An account has the same one for good.
            val known = if (session.accountKey == null) session.copy(accountKey = sameAccount?.accountKey) else session
            val isKeyUnsaved = isNew || session.accountKey == null && sameAccount != null && state.isAccountKeyUnsaved
            state.retiring(state.session).copy(session = known, candidate = null, deviceSignIn = null, isAccountKeyUnsaved = isKeyUnsaved).choosing(library)
                .let { if (pairing == null) it else it.copy(recipientPairing = pairing) }
        }
        isKitConfirmed = false
        isKitReplaced = false
        val failure = try {
            finishSetup()
            null
        } catch (failure: CloudFailure) {
            failure.toAccountFailure()
        } catch (failure: CloudAccountFailure) {
            failure
        }
        return CloudSignIn(candidate.session.accountKey.takeIf { isNew }, failure)
    }

    /**
     * This device keeps one key, and that of the library before goes when [next] is another one.
     * Whatever keeps the server from saying what has become of its kit, the kit then counts.
     */
    private suspend fun requireSafeChange(state: CloudState, next: CloudLibrary?, chooser: CloudLibraryChooser) {
        if (next != null && next.isSameLibraryAs(state.library)) return
        val loss = try {
            return requireAnotherKey(state)
        } catch (_: CloudFailure) {
            CloudAccountFailure(CloudProblem.KIT_NOT_SAVED)
        } catch (failure: CloudAccountFailure) {
            when (failure.problem) {
                CloudProblem.KIT_NOT_SAVED -> failure
                CloudProblem.SCOPE_REVIEW_REQUIRED -> CloudAccountFailure(CloudProblem.KIT_NOT_SAVED)
                else -> throw failure
            }
        }
        if (!chooser.acceptsLoss(loss)) throw loss
    }

    /**
     * The guard of everything that takes the key of the library in use off this device: signing out,
     * another library and another account. Refuses with [CloudProblem.KIT_NOT_SAVED] while the key
     * here may be the only one, for all this device knows: a kit was made here and not saved, or
     * there never was one. A kit that another device has replaced opens nothing any more, and there
     * is a newer one: the server is asked at this moment, and without its answer the kit counts.
     */
    private suspend fun requireAnotherKey(state: CloudState) {
        val library = state.library ?: return
        val isAtRisk = if (state.unsavedKit != null) !isReplacedNow(state, library, CloudProblem.KIT_NOT_SAVED) else mayHaveTheOnlyKey(state)
        if (isAtRisk) fail(CloudProblem.KIT_NOT_SAVED)
    }

    /** [isReplaced], or [unknown] when the server does not say. */
    private suspend fun isReplacedNow(state: CloudState, library: CloudLibrary, unknown: CloudProblem, gone: CloudProblem = unknown): Boolean =
        orForGood(unknown, gone) {
            try {
                isReplaced(state, library)
            } catch (failure: CloudFailure) {
                if (failure is CloudFailure.SignInRequired || failure.saysGone || failure.saysRefused) throw failure
                fail(unknown)
            }
        }

    private suspend fun resolve(spaces: CloudSpaces, current: CloudLibrary?, chooser: CloudLibraryChooser): CloudSpace {
        val all = spaces.list()
        val writable = all.filter { it.role.canWrite }
        val existing = writable.firstOrNull { current != null && it.scope.spaceId == current.spaceId && it.scope.serverInstanceId == current.serverInstanceId }
        val chosen = when {
            existing != null -> existing
            writable.isEmpty() && all.isNotEmpty() -> fail(CloudProblem.READ_ONLY_LIBRARY)
            else -> {
                val options = all.ifEmpty { listOf(spaces.createFirst()) }
                val only = options.filter { it.role.canWrite }.singleOrNull()
                if (only != null && current == null) only else askToChange(chooser, current, options)
            }
        }
        return again(spaces, chosen)
    }

    private suspend fun askToChange(chooser: CloudLibraryChooser, current: CloudLibrary?, options: List<CloudSpace>): CloudSpace {
        val answer = chooser.choose(
            current?.let { option(it.serverInstanceId, it.spaceId, it.role) },
            options.map { option(it.scope.serverInstanceId, it.scope.spaceId, it.role) },
        ) ?: fail(CloudProblem.CANCELLED)
        val chosen = options.firstOrNull { it.scope.spaceId == answer } ?: fail(CloudProblem.LIBRARY_SELECTION_REQUIRED)
        return if (chosen.role.canWrite) chosen else fail(CloudProblem.READ_ONLY_LIBRARY)
    }

    /** The list may be older than the answer of the user. */
    private suspend fun again(spaces: CloudSpaces, listed: CloudSpace): CloudSpace {
        val space = spaces.get(listed.scope.spaceId) ?: fail(CloudProblem.LIBRARY_SELECTION_REQUIRED)
        if (space.scope.scopeBinding != listed.scope.scopeBinding) fail(CloudProblem.SCOPE_REVIEW_REQUIRED)
        return if (space.role.canWrite) space else fail(CloudProblem.READ_ONLY_LIBRARY)
    }

    override suspend fun changeLibrary(chooser: CloudLibraryChooser) = operation {
        val state = store.current()
        if (state.session == null) fail(CloudProblem.SIGN_IN_REQUIRED)
        val discovery = CloudDiscovery.ask(http)
        val spaces = CloudSpaces(http, auth.account, discovery.serverInstanceId)
        val options = spaces.list()
        if (options.isEmpty()) fail(CloudProblem.LIBRARY_SELECTION_REQUIRED)
        val library = CloudLibrary(again(spaces, askToChange(chooser, state.library, options)))
        requireSafeChange(state, library, chooser)
        if (!library.isSameMembershipAs(state.library)) {
            store.update { it.choosing(library) }
            isKitConfirmed = false
            isKitReplaced = false
        } else if (library != state.library) {
            store.update { it.copy(library = library) }
        }
        finishSetup()
    }

    // Being signed in by another device

    override suspend fun beginDeviceSignIn(): CloudInvitation = operation {
        val pending = pendingDeviceSignIn(store.current())?.takeIf { it.request.expiresAt - now() > 60 } ?: run {
            if (!beforeSignIn().supportsDeviceSignIn) fail(CloudProblem.DEVICE_SIGN_IN_UNAVAILABLE)
            val created = auth.requestDevice(CloudPairingDraft.create())
            store.update { it.copy(deviceSignIn = created.toJson()) }
            created
        }
        CloudInvitation(pending.request.payload(), pending.request.confirmationCode, pending.request.expiresAt)
    }

    override suspend fun awaitDeviceSignIn(chooser: CloudLibraryChooser): CloudSignIn {
        var backoff = 2L
        while (true) {
            val seconds = try {
                claimDeviceSignIn(chooser)?.let { return it }
                backoff = 2
                2L
            } catch (failure: CloudAccountFailure) {
                when (failure.problem) {
                    CloudProblem.RATE_LIMITED -> (failure.retryAfterSeconds ?: 60).toLong().coerceIn(2, 300)
                    // The grant of a claim that came to nothing is given back before the next one.
                    CloudProblem.UNAVAILABLE, CloudProblem.CLEANUP_REQUIRED -> backoff.also { backoff = (backoff * 2).coerceAtMost(30) }
                    else -> throw failure
                }
            }
            pause(seconds * 1_000)
        }
    }

    private suspend fun claimDeviceSignIn(chooser: CloudLibraryChooser): CloudSignIn? = operation {
        val pending = pendingDeviceSignIn(store.current())
        if (pending == null || pending.request.expiresAt <= now()) {
            store.update { it.copy(deviceSignIn = null) }
            fail(CloudProblem.DEVICE_SIGN_IN_EXPIRED)
        }
        try {
            auth.revokeRetired()
            var isClaimed = false
            try {
                auth.claiming(pending) { candidate ->
                    isClaimed = true
                    connect(candidate, CloudDiscovery.ask(http), chooser, target = null, isNew = false)
                }
            } catch (failure: CloudFailure) {
                // It can be claimed again: this one's grant is given up.
                throw if (isClaimed) failure.toAccountFailure() else failure
            }
        } catch (failure: CloudAccountFailure) {
            // Whatever else went wrong, the network or the storage of this device may be better the next time.
            if (failure.problem !in PASSING) store.update { it.copy(deviceSignIn = null) }
            throw failure
        }
    }

    override suspend fun cancelDeviceSignIn() = operation { store.update { it.copy(deviceSignIn = null) }; Unit }

    private fun pendingDeviceSignIn(state: CloudState): CloudPendingDeviceSignIn? =
        state.deviceSignIn?.let { orNull { CloudPendingDeviceSignIn.parse(it, now()) } }?.takeIf { it.request.server == origin }

    /** The pairing that came with the sign-in, if it is really the answer to what this device has asked. */
    private suspend fun approvedPairing(candidate: CloudAuth.Candidate, library: CloudLibrary, approval: CloudAuth.Approval): ByteArray {
        val pending = pendingDeviceSignIn(store.current()) ?: fail(CloudProblem.DEVICE_SIGN_IN_EXPIRED)
        val pairing = CloudLibraryClient(http, candidate, library, now).pairing(approval.pairingId)
        if (!pairing.isApproved || pairing.recipient != pending.draft.recipient) CloudFailure.invalidAnswer()
        return orNull { pending.pendingPairing(library.spaceId, pairing.id, pairing.expiresAt, now()) }?.toJson() ?: fail(CloudProblem.PAIRING_EXPIRED)
    }

    // Setting up the library

    override suspend fun resumeSetup() = operation {
        chosen(store.current())
        finishSetup()
    }

    /**
     * Finds out where the library's key is, and gives an empty library one. Afterwards the setup is
     * finished, also when this device has no key.
     */
    private suspend fun finishSetup() {
        val state = store.current()
        val library = chosen(state)
        val client = client(library)
        val installed = storedKey(library.address(origin))
        val pending = state.recovery
        when {
            installed != null -> try {
                store.update { it.opened(installed) }
            } finally {
                installed.fill(0)
            }
            state.recipientPairing != null && takeAnswer(state, client) != PairingAnswer.OVER -> store.update { it.copy(isSetupUnfinished = false) }
            pending?.newMaterial != null -> upload(pending, client)
            pending != null -> reopen(pending, client)
            library.role != CloudRole.OWNER || client.recovery().envelope != null || client.hasRecords() -> store.update { it.copy(isSetupUnfinished = false) }
            else -> {
                val first = firstRecovery(library, client.recovery().keyEpoch)
                // Before it is sent: were the answer lost, only this could open the library.
                store.update { it.with(first) }
                upload(first, client)
            }
        }
    }

    /**
     * This device was replacing the kit when it changed to another library, and has lost the key by
     * that. If the replacement has arrived, it opens the library: nothing else does. If not, the kit
     * before is still good, and the key comes with it or from another device.
     */
    private suspend fun reopen(pending: CloudPendingRecovery, client: CloudLibraryClient) {
        val envelope = client.recovery().envelope
        if (envelope?.isThatOf(pending) == true) {
            val bundle = orNull { CloudKeyEnvelopes.openRecovery(pending.ciphertext, pending.kit) }
            if (bundle == null || !takeKey(bundle, client) { it.replaced(pending) }) fail(CloudProblem.KEY_NOT_VERIFIED)
        } else {
            // It may still be on its way, unless another device has replaced the envelope since.
            val isOver = envelope == null || envelope.version != pending.expectedVersion
            store.update { (if (isOver) it.withoutRecovery() else it).copy(isSetupUnfinished = false) }
        }
    }

    private fun firstRecovery(library: CloudLibrary, keyEpoch: Int): CloudPendingRecovery {
        val material = CloudKeyStore.mint()
        return recovery(library, keyEpoch, expectedVersion = null, material, material)
    }

    private fun recovery(library: CloudLibrary, keyEpoch: Int, expectedVersion: Int?, material: ByteArray, newMaterial: ByteArray?): CloudPendingRecovery {
        val kit = CloudRecoveryKit(origin, library.spaceId, keyEpoch, Bytes.random(CloudRecoveryKit.SECRET_BYTES))
        val ciphertext = PortableKeyBundle(material).use { CloudKeyEnvelopes.sealForRecovery(it, kit) }
        return CloudPendingRecovery(kit, ciphertext, expectedVersion, newMaterial)
    }

    /** Sends [pending] until the server's answer is known, over as many calls as it takes. */
    private suspend fun upload(pending: CloudPendingRecovery, client: CloudLibraryClient) {
        val isFirst = pending.newMaterial != null
        try {
            if (isFirst) client.bootstrap(pending) else withKey(store.current()) { client.replaceRecovery(pending, it) }
        } catch (failure: CloudFailure.Refused) {
            if (failure.code != CloudFailure.Code.CONFLICT) throw failure
            // Ours may have arrived the last time, without the answer.
            if (client.recovery().envelope?.isThatOf(pending) != true) {
                store.update { state -> state.withoutRecovery().copy(isSetupUnfinished = state.isSetupUnfinished && !isFirst) }
                if (isFirst) return
                isKitReplaced = store.current().let { it.verifiedKit != null || it.unsavedKit != null }
                fail(CloudProblem.KIT_CHANGED)
            }
        }
        if (isFirst) {
            if (!client.isKeyOfLibrary(pending.newMaterial!!)) CloudFailure.invalidAnswer()
            install(pending.newMaterial, client.library) { it.opened(pending.newMaterial) }
        } else {
            store.update { it.replaced(pending) }
        }
        isKitConfirmed = false
        isKitReplaced = false
    }

    // Getting the key from another device

    override suspend fun beginPairing(): CloudInvitation = operation {
        val state = store.current()
        val library = setUp(state)
        if (hasKey(state)) fail(CloudProblem.PAIRING_MISSING)
        val invitation = pendingPairing(state)?.invitation?.takeIf { it.expiresAt - now() > 30 } ?: run {
            val draft = CloudPairingDraft.create()
            val pairing = client(library).createPairing(draft.recipient, PAIRING_SECONDS)
            val pending = orNull {
                CloudPendingPairing(draft, CloudPairingInvitation.create(origin, library.spaceId, pairing.id, draft.recipient, pairing.expiresAt, now()))
            } ?: CloudFailure.invalidAnswer()
            store.update { it.copy(recipientPairing = pending.toJson()) }
            pending.invitation
        }
        CloudInvitation(invitation.payload(), invitation.confirmationCode, invitation.expiresAt)
    }

    override suspend fun checkPairing(): Boolean = operation {
        val state = store.current()
        val library = setUp(state)
        if (hasKey(state)) return@operation true
        if (state.recipientPairing == null) fail(CloudProblem.PAIRING_MISSING)
        when (takeAnswer(state, client(library))) {
            PairingAnswer.OVER -> fail(CloudProblem.PAIRING_EXPIRED)
            PairingAnswer.NONE_YET -> false
            PairingAnswer.KEY_TAKEN -> true
        }
    }

    private enum class PairingAnswer {
        /** It can no longer bring the key, and was forgotten. */
        OVER,
        NONE_YET,
        KEY_TAKEN,
    }

    private suspend fun takeAnswer(state: CloudState, client: CloudLibraryClient): PairingAnswer {
        suspend fun forget(): PairingAnswer {
            store.update { it.copy(recipientPairing = null) }
            return PairingAnswer.OVER
        }
        val pending = pendingPairing(state) ?: return forget()
        val envelope = try {
            if (!client.pairing(pending.invitation.pairingId).isApproved) return PairingAnswer.NONE_YET
            client.claimPairing(pending.invitation.pairingId)
        } catch (failure: CloudFailure.Refused) {
            if (failure.code in ENDED_PAIRING) return forget() else throw failure
        }
        val bundle = orNull { CloudKeyEnvelopes.openPairing(envelope, pending) }
        if (bundle == null || !takeKey(bundle, client)) {
            forget()
            fail(CloudProblem.KEY_NOT_VERIFIED)
        }
        return PairingAnswer.KEY_TAKEN
    }

    /** Installs the key in [bundle] if it is this library's. */
    private suspend fun takeKey(
        bundle: PortableKeyBundle, client: CloudLibraryClient, then: (CloudState) -> CloudState = { it },
    ): Boolean = bundle.use {
        val material = it.material()
        try {
            if (!client.isKeyOfLibrary(material)) return false
            install(material, client.library) { state -> then(state.opened(material)) }
            true
        } finally {
            material.fill(0)
        }
    }

    override suspend fun cancelPairing() = operation {
        val state = store.current()
        val pending = pendingPairing(state)
        store.update { it.copy(recipientPairing = null) }
        if (pending != null && state.session?.isEnded == false) state.library?.let { library ->
            try {
                client(library).deletePairing(pending.invitation.pairingId)
            } catch (_: CloudFailure) {
                // It expires by itself.
            }
        }
        Unit
    }

    private fun pendingPairing(state: CloudState): CloudPendingPairing? =
        state.recipientPairing?.let { orNull { CloudPendingPairing.parse(it, now()) } }
            ?.takeIf { it.invitation.server == origin && it.invitation.spaceId == state.library?.spaceId }

    // Giving the key to another device

    override suspend fun prepareApproval(payload: String): CloudApproval = operation {
        val state = store.current()
        val library = setUp(state)
        if (!hasKey(state)) fail(CloudProblem.LIBRARY_KEY_REQUIRED)
        if (CloudDeviceSignInRequest.isMeantBy(payload)) {
            val request = scanned(CloudProblem.DEVICE_SIGN_IN_EXPIRED) { CloudDeviceSignInRequest.parse(payload, it) }
            if (request.server != origin) fail(CloudProblem.DEVICE_SIGN_IN_WRONG_SERVER)
            store.update { it.copy(deviceApproval = CloudPendingDeviceApproval(request, null).toJson(), pairingApproval = null) }
        } else {
            val invitation = scanned(CloudProblem.PAIRING_EXPIRED) { CloudPairingInvitation.parse(payload, it) }
            if (invitation.server != origin || invitation.spaceId != library.spaceId) fail(CloudProblem.PAIRING_MISSING)
            val pairing = pairingOf(invitation, client(library))
            if (pairing.isApproved || pairing.expiresAt != invitation.expiresAt) fail(CloudProblem.PAIRING_MISSING)
            store.update { it.copy(pairingApproval = payload, deviceApproval = null) }
        }
        approval(store.current()) ?: fail(CloudProblem.PAIRING_MISSING)
    }

    /** What is out of date by this device's clock and good by the server's says that this device's is wrong. */
    private suspend fun <T : Any> scanned(expired: CloudProblem, parse: (now: Long) -> T): T = try {
        parse(now())
    } catch (failure: CloudKeyFailure) {
        if (failure !is CloudKeyFailure.Expired) fail(CloudProblem.PAIRING_MISSING)
        val isGood = http.serverTime()?.let { time -> orNull { parse(time) } } != null
        fail(if (isGood) CloudProblem.CLOCK_WRONG else expired)
    }

    private suspend fun pairingOf(invitation: CloudPairingInvitation, client: CloudLibraryClient): CloudPairing {
        val pairing = try {
            client.pairing(invitation.pairingId)
        } catch (failure: CloudFailure.Refused) {
            if (failure.code == CloudFailure.Code.NOT_FOUND) fail(CloudProblem.PAIRING_MISSING) else throw failure
        }
        // Somebody else's key under the same id would get the library.
        return if (pairing.recipient == invitation.recipient) pairing else fail(CloudProblem.PAIRING_MISSING)
    }

    override suspend fun approve(approval: CloudApproval) = operation {
        val state = store.current()
        val client = client(setUp(state))
        if (approval(state) != approval) fail(if (approval.kind == CloudApproval.Kind.PAIRING) CloudProblem.PAIRING_EXPIRED else CloudProblem.DEVICE_SIGN_IN_EXPIRED)
        when (approval.kind) {
            CloudApproval.Kind.PAIRING -> askOwner(VaultAuthenticationReason.ApproveCloudDevice(approval.confirmationCode))
            CloudApproval.Kind.DEVICE_SIGN_IN -> askOwner(VaultAuthenticationReason.SignInCloudDevice(approval.confirmationCode))
        }
        // The user may have taken longer than the invitation lasts.
        val pairing = if (approval.kind == CloudApproval.Kind.PAIRING) pendingApproval(state) ?: tooLate(CloudProblem.PAIRING_EXPIRED) else null
        val device = if (approval.kind == CloudApproval.Kind.DEVICE_SIGN_IN) pendingDeviceApproval(state) ?: tooLate(CloudProblem.DEVICE_SIGN_IN_EXPIRED) else null
        withKey(state) { material ->
            PortableKeyBundle(material).use { bundle ->
                try {
                    pairing?.let { approvePairing(it, client, bundle) }
                    device?.let { approveDevice(it, client, bundle) }
                } catch (failure: CloudFailure.Refused) {
                    if (failure.code in ENDED_APPROVAL) {
                        forgetApproval()
                        fail(if (approval.kind == CloudApproval.Kind.PAIRING) CloudProblem.PAIRING_EXPIRED else CloudProblem.DEVICE_SIGN_IN_REJECTED)
                    }
                    throw failure
                } catch (failure: CloudAccountFailure) {
                    if (failure.problem == CloudProblem.PAIRING_MISSING) forgetApproval()
                    throw failure
                }
            }
        }
        forgetApproval()
    }

    private suspend fun tooLate(problem: CloudProblem): Nothing {
        forgetApproval()
        fail(problem)
    }

    override suspend fun cancelApproval() = operation { forgetApproval() }

    private suspend fun forgetApproval() {
        store.update { it.copy(pairingApproval = null, deviceApproval = null) }
    }

    /** An approval whose answer was lost is found again by the state of the pairing. */
    private suspend fun approvePairing(invitation: CloudPairingInvitation, client: CloudLibraryClient, bundle: PortableKeyBundle) {
        if (!pairingOf(invitation, client).isApproved) client.approvePairing(invitation, bundle)
    }

    private suspend fun approveDevice(pending: CloudPendingDeviceApproval, client: CloudLibraryClient, bundle: PortableKeyBundle) {
        val request = pending.request
        val invitation = pending.pairing ?: run {
            val pairing = client.createPairing(request.recipient, request.pairingSeconds(now()))
            val created = CloudPairingInvitation(origin, client.library.spaceId, pairing.id, request.recipient, pairing.expiresAt)
            // Before it is approved, so that going on later does not leave the key in two places.
            store.update { it.copy(deviceApproval = CloudPendingDeviceApproval(request, created).toJson()) }
            created
        }
        approvePairing(invitation, client, bundle)
        var wait = 1L
        while (true) {
            try {
                return client.approveDevice(request.requestId, invitation.pairingId)
            } catch (failure: CloudFailure.Unreachable) {
                if (wait > 4) throw failure
            }
            pause(wait * 1_000)
            wait *= 2
        }
    }

    private fun pendingApproval(state: CloudState): CloudPairingInvitation? =
        state.pairingApproval?.let { orNull { CloudPairingInvitation.parse(it, now()) } }?.takeIf { it.server == origin && it.spaceId == state.library?.spaceId }

    private fun pendingDeviceApproval(state: CloudState): CloudPendingDeviceApproval? =
        state.deviceApproval?.let { orNull { CloudPendingDeviceApproval.parse(it, now()) } }?.takeIf { it.request.server == origin }

    // The recovery kit

    override suspend fun restore(kitText: String) = operation {
        val state = store.current()
        val library = setUp(state)
        if (hasKey(state)) return@operation
        val client = client(library)
        val text = kitText.trim()
        val scanned = if (text.startsWith("{")) opened { CloudRecoveryKit.parse(text) } else null
        if (scanned != null && (scanned.server != origin || scanned.spaceId != library.spaceId)) fail(CloudProblem.KEY_NOT_VERIFIED)
        // Before anything is asked: a mistyped code is no reason to.
        if (scanned == null) opened { CloudRecoveryKit.ofCode(text, origin, library.spaceId, 1) }
        val current = client.recovery()
        val envelope = current.envelope ?: fail(CloudProblem.KEY_NOT_VERIFIED)
        val kit = scanned ?: opened { CloudRecoveryKit.ofCode(text, origin, library.spaceId, current.keyEpoch) }
        if (kit.keyEpoch != current.keyEpoch) fail(CloudProblem.KEY_NOT_VERIFIED)
        if (!takeKey(opened { CloudKeyEnvelopes.openRecovery(envelope.ciphertext, kit) }, client)) fail(CloudProblem.KEY_NOT_VERIFIED)
    }

    private inline fun <T> opened(open: () -> T): T = orNull(open) ?: fail(CloudProblem.KEY_NOT_VERIFIED)

    override suspend fun replaceKit() = operation {
        val state = store.current()
        val library = setUp(state)
        if (library.role != CloudRole.OWNER) fail(CloudProblem.REFUSED)
        withKey(state) { material ->
            askOwner(VaultAuthenticationReason.ReplaceCloudKit)
            val client = client(library)
            // Never the first kit of a library: while that is on its way, the setup is unfinished.
            val pending = state.recovery ?: run {
                val current = client.recovery()
                val version = current.envelope?.version ?: CloudFailure.invalidAnswer()
                recovery(library, current.keyEpoch, version, material, newMaterial = null).also { made -> store.update { it.with(made) } }
            }
            upload(pending, client)
        }
    }

    override suspend fun revealKit(): CloudKit = operation {
        val state = store.current()
        if (state.recovery?.expectedVersion != null) fail(CloudProblem.KIT_UNCONFIRMED)
        val kit = state.unsavedKit?.kit ?: fail(CloudProblem.KIT_NOT_SAVED)
        askOwner(VaultAuthenticationReason.RevealCloudKit)
        CloudKit(kit.code, kit.payload())
    }

    override suspend fun confirmKit(finalCharacters: String) = operation {
        val state = store.current()
        val client = client(setUp(state))
        val kit = state.unsavedKit?.kit ?: fail(CloudProblem.KIT_NOT_SAVED)
        val typed = finalCharacters.uppercase(Locale.ROOT).filter(Char::isLetterOrDigit)
        if (typed != kit.code.replace("-", "").takeLast(CHECKED_CHARACTERS)) fail(CloudProblem.KIT_CHECK_MISMATCH)
        val current = client.recovery()
        val envelope = current.envelope ?: CloudFailure.invalidAnswer()
        if (!opens(kit, current.keyEpoch, envelope, state)) {
            // Another device has replaced it since. It is kept: one answer is no reason to throw away what may be the only kit.
            isKitReplaced = true
            fail(CloudProblem.KIT_CHANGED)
        }
        store.update { it.copy(unsavedKit = null, verifiedKit = CloudVerifiedKit(envelope.keyEpoch, envelope.version, envelope.hash)) }
        isKitConfirmed = true
        isKitReplaced = false
    }

    private suspend fun opens(kit: CloudRecoveryKit, keyEpoch: Int, envelope: CloudRecoveryState.Envelope, state: CloudState): Boolean {
        val bundle = if (keyEpoch == kit.keyEpoch) orNull { CloudKeyEnvelopes.openRecovery(envelope.ciphertext, kit) } else null
        return bundle != null && bundle.use {
            val material = it.material()
            withKey(state) { mine -> Bytes.constantTimeEquals(mine, material) }.also { material.fill(0) }
        }
    }

    override suspend fun refreshKitStatus() = operation {
        val state = store.current()
        if (state.unsavedKit != null || state.verifiedKit != null) isReplaced(state, setUp(state))
        Unit
    }

    /** Asks the server whether another device has replaced the kit of this one, and remembers the answer. */
    private suspend fun isReplaced(state: CloudState, library: CloudLibrary): Boolean {
        val current = client(library).recovery()
        val envelope = current.envelope
        val unsaved = state.unsavedKit
        isKitReplaced = when {
            // Without an envelope no kit has taken the place of this one.
            unsaved != null -> envelope != null && !opens(unsaved.kit, current.keyEpoch, envelope, state)
            else -> envelope == null || state.verifiedKit != CloudVerifiedKit(envelope.keyEpoch, envelope.version, envelope.hash)
        }
        isKitConfirmed = unsaved == null && !isKitReplaced
        return isKitReplaced
    }

    // The account

    override suspend fun revealAccountKey(): CloudAccountKey? = operation {
        val session = store.current().session ?: fail(CloudProblem.SIGN_IN_REQUIRED)
        session.accountKey?.also { askOwner(VaultAuthenticationReason.ShowCloudAccountKey) }
    }

    override suspend fun confirmAccountKey() = operation { store.update { it.copy(isAccountKeyUnsaved = false) }; Unit }

    override suspend fun checkSignOut() = operation { if (!store.current().isSigningOut) requireSafeSignOut() }

    override suspend fun signOut(acceptsLoss: Boolean) = operation {
        val state = store.current()
        if (!state.isSigningOut) {
            if (state.session == null) return@operation
            if (!acceptsLoss) requireSafeSignOut()
        }
        auth.revokeAll()
        erase()
    }

    private suspend fun requireSafeSignOut() {
        val state = store.current()
        val session = state.session ?: return
        if (session.isEnded) {
            // What is unfinished or not saved can be put right after signing in again.
            val isAtStake = kitStatus(state) != CloudKitStatus.NOT_SAVED || state.unsavedKit != null || state.recoveries.isNotEmpty() ||
                mayHaveTheOnlyKey(state)
            if (isAtStake) fail(CloudProblem.SIGN_IN_REQUIRED) else return
        }
        // The library may have its key by now, and this device the only copy.
        if (state.recovery?.newMaterial != null) orForGood(CloudProblem.LIBRARY_UNFINISHED) { finishSetup() }
        val now = store.current()
        requireAnotherKey(now)
        val library = now.library
        if (library != null && now.verifiedKit != null) when (kitStatus(now)) {
            CloudKitStatus.REPLACEMENT_NOT_SAVED -> isReplacedNow(now, library, CloudProblem.KIT_NOT_SAVED)
            // It was, and stays so whatever is answered now.
            CloudKitStatus.REPLACED -> isReplacedNow(now, library, CloudProblem.KIT_CHANGED)
            else -> isReplacedNow(now, library, CloudProblem.KIT_UNCONFIRMED, gone = CloudProblem.KIT_CHANGED)
        }
        when (kitStatus(now)) {
            // Without a kit it was the guard's to refuse.
            CloudKitStatus.NOT_SAVED, CloudKitStatus.VERIFIED -> Unit
            CloudKitStatus.REPLACEMENT_NOT_SAVED -> fail(CloudProblem.KIT_NOT_SAVED)
            CloudKitStatus.REPLACED -> fail(CloudProblem.KIT_CHANGED)
            CloudKitStatus.UNCONFIRMED -> fail(CloudProblem.KIT_UNCONFIRMED)
        }
        if (now.recoveries.isNotEmpty()) fail(CloudProblem.LIBRARY_UNFINISHED)
    }

    /**
     * The key is here and the user has never proven to have a kit. The device that let this one in
     * may have left without saving one, and nobody can tell. Only an owner can make a kit.
     */
    private suspend fun mayHaveTheOnlyKey(state: CloudState): Boolean =
        state.library?.role == CloudRole.OWNER && state.unsavedKit == null && state.verifiedKit == null && hasKey(state)

    /**
     * The library was deleted, or this account was taken out of it: no attempt will ever succeed.
     * The server says `not_found` for exactly that. `forbidden` is also its answer to an account that
     * is not active and to trouble with its database, so that may pass, as may a failure on the way
     * there, an error page of a proxy or a server in trouble. None of these must ever look like this.
     */
    private val CloudFailure.saysGone: Boolean
        get() = this is CloudFailure.Refused && code == CloudFailure.Code.NOT_FOUND

    /**
     * What an account that is not active gets for every request, perhaps for good. Nothing in the
     * answer tells it from a refusal that passes, so the user decides whether to wait.
     */
    private val CloudFailure.saysRefused: Boolean
        get() = this is CloudFailure.Refused && code == CloudFailure.Code.FORBIDDEN

    /** [work], or [problem] with what the server says that may never change: the library is gone ([gone]), or the account is refused. */
    private suspend fun <T> orForGood(problem: CloudProblem, gone: CloudProblem = problem, work: suspend () -> T): T = try {
        work()
    } catch (failure: CloudFailure) {
        throw when {
            failure.saysGone -> CloudAccountFailure(gone, isLibraryGone = true, cause = failure)
            failure.saysRefused -> CloudAccountFailure(problem, isAccountRefused = true, cause = failure)
            else -> failure
        }
    }

    override suspend fun resetUnreadable() = operation {
        try {
            store.current()
            return@operation
        } catch (failure: CloudAccountFailure) {
            if (failure.problem != CloudProblem.CREDENTIALS_UNREADABLE) throw failure
        }
        erase()
    }

    /** The key first: while the state is there, the next process knows that it has to go. */
    private suspend fun erase() = withContext(NonCancellable) {
        withContext(background) { CloudStateStore.storing { keys.erase() } }
        store.erase()
        isKitConfirmed = false
        isKitReplaced = false
    }

    /** The server had confirmed everything when the process died. */
    private suspend fun finishErasing() {
        val state = try {
            store.current()
        } catch (failure: CloudAccountFailure) {
            if (failure.problem == CloudProblem.CREDENTIALS_UNREADABLE) return else throw failure
        }
        if (state.isSigningOut && state.retired.isEmpty()) erase()
    }

    // For sync

    /** The library sync may run with; `null` when there is none. */
    internal suspend fun syncAddress(): CloudLibraryAddress? {
        val state = store.current()
        return if (state.isSigningOut || state.session == null) null else state.library?.address(origin)
    }

    internal class SyncAccess(val http: CloudAuthorizedHttp, val material: ByteArray)

    /** What is needed to open [address] now. @throws CloudAccountFailure when something is missing. */
    internal suspend fun syncAccess(address: CloudLibraryAddress): SyncAccess {
        val state = store.current()
        if (setUp(state).address(origin) != address) fail(CloudProblem.LIBRARY_SELECTION_REQUIRED)
        val material = storedKey(address) ?: fail(CloudProblem.LIBRARY_KEY_REQUIRED)
        return SyncAccess(CloudAuthorizedHttp(http, auth.accessTo(address)), material)
    }

    private inline fun <T> orNull(read: () -> T): T? = try {
        read()
    } catch (_: CloudKeyFailure) {
        null
    }

    private companion object {
        const val PAIRING_SECONDS = 300
        const val CHECKED_CHARACTERS = 8

        /** The pairing can no longer bring the key. */
        val ENDED_PAIRING = setOf(CloudFailure.Code.PAIRING_EXPIRED, CloudFailure.Code.NOT_FOUND)

        /** The other device can no longer be let in with this. */
        val ENDED_APPROVAL = setOf(
            CloudFailure.Code.PAIRING_EXPIRED, CloudFailure.Code.NOT_FOUND, CloudFailure.Code.CONFLICT, CloudFailure.Code.FORBIDDEN,
        )

        /** A device sign-in may still succeed after these. */
        val PASSING = setOf(
            CloudProblem.UNAVAILABLE, CloudProblem.RATE_LIMITED, CloudProblem.STORAGE_UNAVAILABLE, CloudProblem.CLEANUP_REQUIRED,
            CloudProblem.CLOCK_WRONG,
        )
    }
}
