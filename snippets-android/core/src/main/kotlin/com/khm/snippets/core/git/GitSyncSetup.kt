package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.LibraryVaultIdentity
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultAvailability
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultFailure
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import com.khm.snippets.core.vault.VaultAuthenticator
import com.khm.snippets.core.vault.VaultKeyStoreException
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** SSH on this device: the connection, the device key that signs, and the host keys the user trusted. */
class GitSshDevice(
    val connector: GitSshConnector,
    val signer: GitSshSigner,
    val hostKeys: GitSshHostKeyStore,
    /** Names the kind of device in the host's list of keys, so a lost one's is easy to find and remove there. */
    val comment: String,
)

/** What the connection form holds. */
data class GitSetupForm(
    /** An HTTPS address, or an SSH one (`git@host:owner/repo.git`, `ssh://…`). */
    val repository: String,
    val branch: String = "main",
    /** HTTPS only. Empty means the host's usual name, where it has one. */
    val username: String = "",
    /** HTTPS only. Empty means "keep the saved token", allowed only for the saved repository. */
    val token: String = "",
) {
    val usesSsh: Boolean get() = GitHostGuide.looksLikeSsh(repository)

    override fun toString(): String = "GitSetupForm(redacted)"
}

/** What a repository and branch hold ([GitSyncSetup.inspect]). */
sealed class GitInspection {
    /** Nothing: a library can be created here, after the user confirmed it. */
    object Empty : GitInspection() {
        override fun toString(): String = "Empty"
    }

    /**
     * A Snippets library. [mode] matters for consent: joining a plain-text library makes this
     * device's ordinary snippets readable in the repository.
     */
    data class Library(
        val datasetId: UUID,
        val mode: GitLibraryMode,
        /** This device holds the key: connecting needs no recovery code. */
        val keyAvailable: Boolean,
        /** The key is here, or the repository has a recovery envelope to open with the code. */
        val recoveryAvailable: Boolean,
    ) : GitInspection()

    /** Someone else's files. Never touched; offer [GitHostGuide.SUGGESTED_BRANCH]. */
    object Foreign : GitInspection() {
        override fun toString(): String = "Foreign"
    }
}

sealed class GitSetupOutcome {
    /** A new library, or a library that got its vault. Show this code once; it is not stored anywhere. */
    data class Created(val recoveryCode: GitRecoveryCode) : GitSetupOutcome()

    object Connected : GitSetupOutcome() {
        override fun toString(): String = "Connected"
    }
}

/** What a setup operation is doing, for a progress line. */
enum class GitSetupStep {
    /** Reading the repository. */
    CHECKING_REPOSITORY,

    /** Asking anonymously whether the repository is public. */
    CHECKING_VISIBILITY,

    /** Making keys, and asking the device owner when they concern secure snippets. */
    PREPARING_KEYS,

    /** Pushing a new library, new key files or replaced keys. Can no longer be cancelled. */
    WRITING_REPOSITORY,

    /** An answer got lost; finding out what the repository holds. */
    CHECKING_RESULT,

    /** Running the sync round that has to come first. */
    SYNCING,

    /** Adopting the library's vault, or moving secure snippets under its key. */
    UPDATING_SECURE_SNIPPETS,

    /** Saving the connection on this device. */
    SAVING,
}

/** Where secure snippets stand on this device for the connected library. */
enum class GitSecureSnippetsStatus {
    /** Nothing is connected, or its key or token is missing. */
    UNAVAILABLE,
    READY,

    /** No vault on this device yet. */
    NEEDS_SETUP,

    /** The library's vault is here; its key is not. */
    NEEDS_RECOVERY_CODE,
}

/** The connected library as Settings shows it. */
data class GitConnectionStatus(
    val coordinates: GitCoordinates,
    /** Git is the provider that syncs. Otherwise the library is connected but waits for a switch. */
    val isActive: Boolean,
    val hasLibraryKey: Boolean,
    /** The access token is here, or SSH is available for an SSH address. */
    val hasCredential: Boolean,
    val secureSnippets: GitSecureSnippetsStatus,
    /** Sync stopped on something only reconnecting fixes. */
    val needsReconnect: Boolean,
) {
    val isReady: Boolean get() = hasLibraryKey && hasCredential

    /** The token is what is missing, so the form must be shown without being asked for. */
    val needsToken: Boolean get() = !coordinates.usesSsh && !hasCredential
}

/** How an attempt to replace a library's keys ended, for diagnostics: closed values only (`git_key_rotation`). */
data class GitKeyRotationReport(
    val outcome: Outcome,
    /** Only for [Outcome.NOT_REPLACED]. */
    val reason: Reason?,
    /** Replacing pushes tried. */
    val attempts: Int,
    val duration: Duration,
) {
    enum class Outcome(val code: String) {
        REPLACED("replaced"),
        NOT_REPLACED("not_replaced"),
        REPLACED_NOT_SAVED("replaced_not_saved"),
        UNCERTAIN("uncertain"),
    }

    enum class Reason(val code: String) {
        NOT_SYNCING("not_syncing"),
        PENDING_SECURE_CONFLICTS("pending_secure_conflicts"),
        VAULT("vault"),
        AUTHENTICATION("authentication"),
        KEY_STORAGE("key_storage"),
        BRANCH_MOVED("branch_moved"),
        LIBRARY_CHANGED("library_changed"),
        REJECTED("rejected"),
        UNREACHABLE("unreachable"),
        BUSY("busy"),
        OTHER("other"),
    }
}

/**
 * Connects this device to a Snippets library in a git repository, and looks after that
 * library's keys (`GitSyncSetup.swift`).
 *
 * The flow never guesses on the user's behalf:
 *
 * 1. [inspect] reports whether the branch is empty, a Snippets library, or someone else's
 *    files. Nothing is written.
 * 2. An empty branch becomes a library only through [createLibrary], after the user
 *    confirmed it. That mints a fresh library key, writes its recovery envelope in the same
 *    commit, and returns the recovery code exactly once.
 * 3. An existing library is joined ([connect]) with a key this device already holds or with
 *    that library's recovery code.
 *
 * A library also owns its secure-snippet vault. Creating one publishes the vault's identity
 * and its key under the same recovery code ([GitSyncVault]); joining adopts that vault
 * instead of ever minting another, so one code opens the whole library.
 *
 * Only after the library and its key are both in place are the coordinates and token saved.
 * Selecting Git as the provider is a separate, explicit step of the coordinator.
 *
 * ## What is guaranteed about keys and codes
 *
 * - A key is stored before the push that makes a library depend on it.
 * - A push whose answer got lost is looked up in the repository. A key made for it is
 *   deleted only when the push provably did not and cannot land any more; otherwise it
 *   stays, because an orphaned key is harmless and a library without its key is not.
 * - Once a push may have happened, the operation cannot be cancelled until the outcome is
 *   settled and saved, and the function then **returns or throws its result even to a caller
 *   that was cancelled meanwhile**. Hand a [GitRecoveryCode] (or
 *   [GitSetupFailure.undeliveredRecoveryCode]) over before the next suspension point.
 * - The device owner is asked in here, once per operation: by unlocking the vault when its
 *   key is wrapped or its snippets are re-sealed, otherwise through `owner`. No screen can
 *   skip it.
 *
 * Failures are [GitSetupFailure]s. Main-safe; one operation runs at a time, others wait.
 *
 * @param vault the device's secure snippets; null only where there are none to publish.
 * @param ssh null where SSH cannot be used.
 * @param scratchDirectory for the snapshot cache of setup's own transports: a folder of this
 *   object's own, outside backups, removed by [finish].
 * @param httpEngine for HTTPS remotes; null makes one that [finish] closes.
 */
class GitSyncSetup(
    private val connection: GitLibraryConnection,
    private val coordination: GitSyncCoordination,
    private val vault: SecureSnippetStore?,
    private val owner: VaultAuthenticator,
    private val ssh: GitSshDevice?,
    private val scratchDirectory: File,
    private val httpEngine: GitHttpEngine? = null,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val onKeyRotation: (GitKeyRotationReport) -> Unit = {},
) {
    private val gate = Mutex()
    private var ownedEngine: OkHttpGitHttpEngine? = null
    private val currentStep = MutableStateFlow<GitSetupStep?>(null)

    /** What the running operation is doing; null when none runs. */
    val step: StateFlow<GitSetupStep?> = currentStep.asStateFlow()

    // MARK: Steps

    suspend fun inspect(form: GitSetupForm): GitInspection = operation {
        val target = validated(form)
        val transport = transport(target)
        currentStep.value = GitSetupStep.CHECKING_REPOSITORY
        when (val state = target.mapped { transport.inspectRepository() }) {
            GitSyncTransport.RepositoryState.Empty -> GitInspection.Empty
            GitSyncTransport.RepositoryState.Foreign -> GitInspection.Foreign
            is GitSyncTransport.RepositoryState.Library -> {
                val scope = GitLibraryKeyScope(target.remote, state.datasetId)
                val hasKey = io { connection.keys.hasMaterial(scope) }
                val hasRecovery = hasKey || target.mapped { transport.readFile(GitSyncRecovery.PATH) } != null
                GitInspection.Library(state.datasetId, state.mode, hasKey, hasRecovery)
            }
        }
    }

    /**
     * Creates a library in `mode`: encrypted (every record ciphertext), or plain text
     * (ordinary snippets as readable Markdown, secure snippets still encrypted).
     *
     * @param confirmedPrivate the user's word that a plain-text library's repository is
     *   private when that could not be checked ([GitSetupFailure.VisibilityUnknown]).
     */
    suspend fun createLibrary(
        form: GitSetupForm,
        mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
        confirmedPrivate: Boolean = false,
    ): GitSetupOutcome.Created = operation {
        val target = validated(form)
        if (mode == GitLibraryMode.PLAIN_TEXT) {
            when (visibility(target.remote.location)) {
                GitRepositoryVisibility.PUBLIC -> throw GitSetupFailure.PublicRepository()
                GitRepositoryVisibility.UNKNOWN -> if (!confirmedPrivate) throw GitSetupFailure.VisibilityUnknown()
                GitRepositoryVisibility.PRIVATE -> Unit
            }
        }
        // `inspect` found this branch empty, so if it is the active branch its library is
        // gone and a new one there is the recovery. Any other branch needs a switch.
        requireReconnectable(target.remote)
        val datasetId = UUID.randomUUID()
        wiping(GitLibraryKeys.mint()) { material ->
            GitSyncRecovery.Kit.generate(datasetId).use { kit ->
                // The library's vault, its key under the same code. Prepared before any key is
                // stored or anything is pushed: it may ask for the owner, and a refusal must
                // leave nothing behind.
                val prepared = prepareVault(kit, VaultAuthenticationReason.ShareVaultWithGitLibrary)
                settled {
                    val code = GitRecoveryCode(kit.code)
                    publishNewLibrary(target, NewLibrary(datasetId, mode, material, kit, prepared), code)
                    try {
                        currentStep.value = GitSetupStep.SAVING
                        adopt(prepared)
                        save(target, datasetId, mode)
                    } catch (_: Exception) {
                        throw GitSetupFailure.CreatedButNotSaved(code)
                    }
                    GitSetupOutcome.Created(code)
                }
            }
        }
    }

    private class NewLibrary(
        val datasetId: UUID,
        val mode: GitLibraryMode,
        val material: ByteArray,
        val kit: GitSyncRecovery.Kit,
        val vault: SecureSnippetStore.PreparedLibraryVault?,
    )

    /** Stores the key, then creates the branch. Returns once the library provably exists with this key. */
    private suspend fun publishNewLibrary(target: Target, library: NewLibrary, code: GitRecoveryCode) {
        val scope = GitLibraryKeyScope(target.remote, library.datasetId)
        suspend fun forgetKeys() {
            quietly { connection.keys.forget(scope) }
            discard(library.vault)
        }
        // The key exists before the library does: a crash after the push leaves a library this
        // device can still open (and a recovery code it can replace).
        val files = try {
            io {
                val files = keyFiles(library.material, library.kit, library.vault?.identity)
                connection.keys.install(library.material, scope)
                files
            }
        } catch (_: Exception) {
            forgetKeys()
            throw GitSetupFailure.KeyUnavailable()
        }
        currentStep.value = GitSetupStep.WRITING_REPOSITORY
        val created = try {
            transport(target).initializeRepository(library.datasetId, files, library.mode)
        } catch (failure: SyncTransportFailure) {
            // A lost response can hide a push that landed.
            currentStep.value = GitSetupStep.CHECKING_RESULT
            val state = stateOrNull(target)
            val mayLand = mayHaveBeenCarriedOut(failure)
            // Neither outcome is known. Keep the keys and hand out the code, which opens the
            // library if it was created.
            if (state == null && mayLand) throw GitSetupFailure.CreationUncertain(code)
            val found = (state as? GitSyncTransport.RepositoryState.Library)?.datasetId
            if (found != library.datasetId) {
                // Still empty after an unanswered push: it may be about to land. Anything else on
                // the branch makes it stale.
                if (state != GitSyncTransport.RepositoryState.Empty || !mayLand) forgetKeys()
                throw target.failure(failure)
            }
            found
        }
        if (created != library.datasetId) {
            forgetKeys()
            throw GitSetupFailure.LibraryExists(created)
        }
    }

    /**
     * Joins the library `datasetId` that [inspect] reported. `recoveryCode` is needed only
     * when this device does not hold the key yet.
     *
     * @param mode the storage mode the user saw and agreed to. A repository that now says
     *   otherwise has changed underneath the decision.
     */
    suspend fun connect(
        form: GitSetupForm,
        datasetId: UUID,
        mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
        recoveryCode: CharSequence? = null,
    ): GitSetupOutcome.Connected = operation {
        val target = validated(form)
        val scope = GitLibraryKeyScope(target.remote, datasetId)
        val transport = transport(target)
        currentStep.value = GitSetupStep.CHECKING_REPOSITORY
        if (target.mapped { transport.inspectRepository() } != GitSyncTransport.RepositoryState.Library(datasetId, mode)) {
            throw GitSetupFailure.LibraryChanged()
        }
        requireReconnectable(target.remote)
        target.mapped { transport.verifyWriteAccess() }
        // The code's secret opens the vault key too, so it is read whenever one was entered,
        // even by a device that already holds the library key.
        val kit = kit(recoveryCode, datasetId)
        var material: ByteArray? = null
        try {
            material = stored { connection.keys.material(scope) }
            val isRecovered = material == null
            if (material == null) {
                if (kit == null) throw GitSetupFailure.RecoveryCodeRequired()
                val envelope = target.mapped { transport.readFile(GitSyncRecovery.PATH) } ?: throw GitSetupFailure.RecoveryUnavailable()
                material = recovered(envelope, kit)
            }
            // The library that replaced the one Git was syncing on this branch: its keys were
            // rotated, or it was created anew.
            val replaced = replacedLibrary(target.remote, datasetId)
            // The library's vault, checked before anything is saved: a device whose secure
            // snippets belong to another vault is told now, not by a halted sync later. A file
            // this build cannot read does not block ordinary snippets; secure ones then wait for
            // `setUpSecureSnippets`.
            val published = (vault?.let { publishedVault(target, transport, material, datasetId) } as? PublishedVault.Identity)?.identity
            var reseals = false
            if (vault != null && published != null) {
                vaultStep {
                    // Only a device following its library to that library's replacement moves its
                    // secure snippets under the new vault key. Anywhere else a vault in use may be
                    // shared with another provider's devices, and is never re-pointed.
                    reseals = replaced != null && vault.libraryVaultNeedsReseal(published)
                    if (reseals) vault.checkCanResealIntoLibraryVault(published) else vault.checkCanJoinLibraryVault(published)
                }
            }
            if (isRecovered) {
                try {
                    io { connection.keys.install(material, scope) }
                } catch (_: IOException) {
                    throw GitSetupFailure.KeyUnavailable()
                }
            }
            if (vault != null && published != null) {
                currentStep.value = GitSetupStep.UPDATING_SECURE_SNIPPETS
                followVault(vault, published, kit, reseals)
            }
            settled {
                currentStep.value = GitSetupStep.SAVING
                save(target, datasetId, mode)
                // The replaced library is gone from the branch; its key opens only history.
                if (replaced != null) forgetRetiredKey(replaced)
                GitSetupOutcome.Connected
            }
        } finally {
            material?.fill(0)
            kit?.close()
        }
    }

    private suspend fun followVault(
        vault: SecureSnippetStore, published: LibraryVaultIdentity, kit: GitSyncRecovery.Kit?, reseals: Boolean,
    ) = withSecret(kit) { secret ->
        vaultStep {
            if (reseals) {
                vault.resealIntoLibraryVault(published, secret, VaultAuthenticationReason.FollowReplacedGitKeys)
                return@vaultStep
            }
            try {
                vault.joinLibraryVault(published, secret)
            } catch (_: LibraryVaultFailure.IncorrectRecoveryCode) {
                // A code issued by a build that predates `keys/vault.json` opens the library but
                // not its vault. Join anyway; secure snippets wait for a code that does.
                vault.joinLibraryVault(published)
            }
        }
    }

    /**
     * Seals the current library key under a new code and replaces the repository's envelope
     * (New Recovery Code). When this device holds the library's vault, its key is wrapped
     * under the same code in the same commit, so one code keeps opening everything. Earlier
     * envelopes remain in git history: this replaces a lost code, it cannot revoke a leaked one.
     */
    suspend fun replaceRecoveryCode(): GitRecoveryCode = operation { issueRecoveryCode(minting = false, ownerAsked = false) }

    /**
     * Makes secure snippets work on this device for the connected library.
     *
     * The library's vault is adopted, with its key taken from the key store or from
     * `recoveryCode`; [GitSetupFailure.RecoveryCodeRequired] asks for the code. A library
     * created before `keys/vault.json` has no vault yet: it gets one, together with a new
     * recovery code that opens both ([GitSetupOutcome.Created]).
     */
    suspend fun setUpSecureSnippets(recoveryCode: CharSequence? = null): GitSetupOutcome = operation {
        val vault = vault ?: throw GitSetupFailure.NotConfigured()
        activeLibrary().use { library ->
            currentStep.value = GitSetupStep.CHECKING_REPOSITORY
            when (val published = publishedVault(library.target, library.transport, library.material, library.coordinates.datasetId)) {
                PublishedVault.TooNew, PublishedVault.Unreadable -> throw GitSetupFailure.VaultUnavailable()
                is PublishedVault.Identity -> {
                    currentStep.value = GitSetupStep.UPDATING_SECURE_SNIPPETS
                    val kit = kit(recoveryCode, library.coordinates.datasetId)
                    val availability = try {
                        withSecret(kit) { secret -> vaultStep { vault.joinLibraryVault(published.identity, secret) } }
                    } finally {
                        kit?.close()
                    }
                    if (availability != LibraryVaultAvailability.READY) throw GitSetupFailure.RecoveryCodeRequired()
                    return@operation GitSetupOutcome.Connected
                }
                PublishedVault.Absent -> Unit
            }
        }
        val ownerAsked = when (io { vault.libraryVaultAvailability }) {
            LibraryVaultAvailability.KEY_MISSING -> throw GitSetupFailure.VaultKeyUnavailable()
            // Publishing an existing vault asks the owner by unlocking it.
            LibraryVaultAvailability.READY -> false
            LibraryVaultAvailability.NONE -> {
                // A vault minted here must be the library's only one. Secure snippets another
                // device already uploaded are sealed under that device's vault, and only a round
                // that finishes now shows there are none: an idle state from earlier says nothing
                // about what was uploaded since.
                if (!coordination.isGitActive) throw GitSetupFailure.SyncBeforeSecureSetup()
                currentStep.value = GitSetupStep.SYNCING
                val round = coordination.syncNow()
                if (coordination.isWaitingForVault) throw GitSetupFailure.VaultHeldElsewhere()
                // What is held may be a secure snippet of another vault.
                if (round == GitSyncRoundResult.HELD_BACK) throw GitSetupFailure.HeldRecords(coordination.heldRecords)
                if (round != GitSyncRoundResult.SYNCED) throw GitSetupFailure.SyncBeforeSecureSetup()
                askOwner(VaultAuthenticationReason.NewGitRecoveryCode)
                true
            }
        }
        GitSetupOutcome.Created(issueRecoveryCode(minting = true, ownerAsked = ownerAsked))
    }

    /**
     * Replaces every key of the connected library and returns its new recovery code (Replace
     * Keys).
     *
     * A new library takes the old one's place on the branch in one commit: a new dataset id, a
     * new library key, a new vault key (this device's secure snippets are re-sealed under it)
     * and a new recovery code. This device then uploads its library again under the new keys.
     * Every other device stops with `git_library_replaced` and reconnects with the new code,
     * which re-seals its own secure snippets ([connect]).
     *
     * The old code, library key and vault key open nothing written from now on. They still open
     * the commits before this one: history is not rewritten.
     *
     * The library must be the one Git is syncing, and exactly as this device last synced it:
     * the replacing commit is refused if the branch moved since, and the round is repeated.
     */
    suspend fun rotateKeys(): GitRecoveryCode = operation {
        val started = timeSource.markNow()
        val progress = RotationProgress()
        fun report(outcome: GitKeyRotationReport.Outcome, reason: GitKeyRotationReport.Reason? = null) =
            onKeyRotation(GitKeyRotationReport(outcome, reason, progress.attempts, started.elapsedNow()))
        try {
            replaceKeys(progress).also { report(GitKeyRotationReport.Outcome.REPLACED) }
        } catch (error: Throwable) {
            when (error) {
                is GitSetupFailure.RotatedButNotSaved -> report(GitKeyRotationReport.Outcome.REPLACED_NOT_SAVED)
                is GitSetupFailure.RotationUncertain -> report(GitKeyRotationReport.Outcome.UNCERTAIN)
                else -> report(
                    GitKeyRotationReport.Outcome.NOT_REPLACED,
                    if (progress.branchKeptMoving) GitKeyRotationReport.Reason.BRANCH_MOVED else rotationReason(error),
                )
            }
            throw error
        }
    }

    /**
     * Forgets the repository on this device. The library key stays, so reconnecting later needs
     * no recovery code; the repository is not touched.
     */
    suspend fun disconnect(): Unit = operation {
        settled {
            if (!coordination.mayRemoveGit()) {
                throw if (coordination.isGitActive) GitSetupFailure.RemoveWhileActive() else GitSetupFailure.SwitchInProgress()
            }
            currentStep.value = GitSetupStep.SAVING
            saving { connection.remove() }
        }
    }

    // MARK: What screens ask

    /** The connected library; null while nothing is connected. */
    suspend fun status(): GitConnectionStatus? = saving {
        connection.coordinates()?.let { coordinates ->
            val hasKey = connection.keys.hasMaterial(coordinates.keyScope)
            val hasCredential = if (coordinates.usesSsh) ssh != null else connection.tokenOrNull(coordinates) != null
            val isActive = coordination.isGitActive
            GitConnectionStatus(
                coordinates, isActive, hasKey, hasCredential,
                secureSnippets = if (vault == null || !hasKey || !hasCredential) {
                    GitSecureSnippetsStatus.UNAVAILABLE
                } else {
                    when (vault.libraryVaultDisplayAvailability) {
                        LibraryVaultAvailability.READY -> GitSecureSnippetsStatus.READY
                        LibraryVaultAvailability.NONE -> GitSecureSnippetsStatus.NEEDS_SETUP
                        LibraryVaultAvailability.KEY_MISSING -> GitSecureSnippetsStatus.NEEDS_RECOVERY_CODE
                    }
                },
                needsReconnect = !hasKey || (isActive && coordination.attentionDetail in RECONNECT_DETAILS),
            )
        }
    }

    /** The saved repository as a form, with the token left out: an empty one keeps the saved token. */
    suspend fun savedForm(): GitSetupForm? = saving {
        connection.coordinates()?.let { GitSetupForm(it.repository.spec, it.branch, it.username) }
    }

    /**
     * Whether joining `datasetId` in `mode` at the form's repository and branch needs the
     * plain-text warning: always for a plain-text library, unless this device already agreed to
     * exactly that library, mode, repository and branch (a mirror of the same library elsewhere,
     * say a public one, is asked about again).
     */
    suspend fun needsPlainTextConsent(datasetId: UUID, mode: GitLibraryMode, form: GitSetupForm): Boolean {
        if (mode != GitLibraryMode.PLAIN_TEXT) return false
        val saved = saving { connection.coordinates() } ?: return true
        val location = location(form) ?: return true
        return saved.datasetId != datasetId || saved.mode != GitLibraryMode.PLAIN_TEXT ||
            !saved.repository.sameEndpoint(location) || saved.branch != form.branch.trimFoundationWhitespace()
    }

    /**
     * True when the library [inspect] found (null: none) at the active repository is not the one
     * this device was syncing, so the replacement must be confirmed before merging into it.
     */
    suspend fun replacesActiveLibrary(form: GitSetupForm, datasetId: UUID?): Boolean {
        if (!coordination.isGitSelected) return false
        val active = saving { connection.coordinates() } ?: return false
        val location = location(form) ?: return false
        return active.repository.sameEndpoint(location) && active.branch == form.branch.trimFoundationWhitespace() &&
            active.datasetId != datasetId
    }

    /** False while a token is saved for the host the address names: advice on creating one is for someone who has yet to. */
    suspend fun showsTokenHelp(address: String): Boolean = saving {
        val saved = connection.coordinates()
        saved == null || connection.tokenOrNull(saved) == null ||
            GitHostGuide.hostName(address) != GitHostGuide.hostName(saved.repository.spec)
    }

    suspend fun repositoryVisibility(form: GitSetupForm): GitRepositoryVisibility =
        operation { visibility(validated(form).remote.location) }

    /** This device's SSH public key, one line; null where SSH is not available. The key is created on first use. */
    suspend fun devicePublicKey(): String? {
        val device = ssh ?: return null
        return io {
            try {
                OpenSshKeys.publicKeyLine(device.signer.publicPoint(), device.comment)
            } catch (_: Exception) {
                throw GitSetupFailure.KeyUnavailable()
            }
        }
    }

    /** The host key the last failed connection to the form's host presented. */
    fun presentedHostKey(form: GitSetupForm): GitSshPresentedHostKey? =
        (location(form) as? GitRepositoryLocation.Ssh)?.let { ssh?.hostKeys?.presentedKey(it.location) }

    /**
     * Trusts the key with `fingerprint` that the form's host presented, after the user confirmed
     * it. False when the host has presented another one meanwhile: show that one.
     */
    suspend fun trustPresentedHostKey(form: GitSetupForm, fingerprint: String): Boolean {
        val location = (location(form) as? GitRepositoryLocation.Ssh)?.location ?: return false
        val device = ssh ?: return false
        return saving { device.hostKeys.trustPresentedKey(location, fingerprint) }
    }

    /** Removes the setup-only cache and closes what setup opened. Call it when the screen is done; using it again is fine. */
    suspend fun finish() = withContext(NonCancellable) {
        gate.withLock {
            io {
                ownedEngine?.close()
                ownedEngine = null
                scratchDirectory.deleteRecursively()
            }
            Unit
        }
    }

    // MARK: New recovery code

    private suspend fun issueRecoveryCode(minting: Boolean, ownerAsked: Boolean): GitRecoveryCode = activeLibrary().use { library ->
        val datasetId = library.coordinates.datasetId
        GitSyncRecovery.Kit.generate(datasetId).use { kit ->
            val prepared = vaultForNewCode(library, kit, minting)
            // Wrapping an existing vault's key unlocked it. With none, or one minted here, nobody was asked yet.
            if (prepared?.minted != false && !ownerAsked) {
                try {
                    askOwner(VaultAuthenticationReason.NewGitRecoveryCode)
                } catch (error: Throwable) {
                    withContext(NonCancellable) { discard(prepared) }
                    throw error
                }
            }
            settled {
                val files = try {
                    io { keyFiles(library.material, kit, prepared?.identity) }
                } catch (_: Exception) {
                    discard(prepared)
                    throw GitSetupFailure.KeyUnavailable()
                }
                currentStep.value = GitSetupStep.WRITING_REPOSITORY
                try {
                    library.transport.writeFiles(files, "Replace recovery envelope")
                } catch (failure: SyncTransportFailure) {
                    // A lost response can hide a write that landed, after which only the new code
                    // opens the stored envelopes. Show it whenever that is the case.
                    currentStep.value = GitSetupStep.CHECKING_RESULT
                    val current = try {
                        library.transport.readFile(GitSyncRecovery.PATH)
                    } catch (_: SyncTransportFailure) {
                        null
                    }
                    if (current == null || !opens(current, kit)) {
                        // Forget a minted vault key only when the write cannot have landed and cannot
                        // land any more. Otherwise it may be the library's only copy.
                        if (!mayHaveBeenCarriedOut(failure)) discard(prepared)
                        throw library.target.failure(failure)
                    }
                }
                // Both envelopes are in the repository and only this code opens them. A local write
                // that fails now must not swallow it; `setUpSecureSnippets` repeats it.
                try {
                    adopt(prepared)
                } catch (_: Exception) {
                    // See above.
                }
                GitRecoveryCode(kit.code)
            }
        }
    }

    /**
     * The vault to publish with a new recovery code, or null to leave `keys/vault.json` alone. A
     * published vault must be rewrapped, or the new code would open the library without its
     * secure snippets; only a device holding its key can do that.
     */
    private suspend fun vaultForNewCode(
        library: ActiveLibrary, kit: GitSyncRecovery.Kit, minting: Boolean,
    ): SecureSnippetStore.PreparedLibraryVault? {
        val vault = vault ?: return null
        currentStep.value = GitSetupStep.CHECKING_REPOSITORY
        when (val published = publishedVault(library.target, library.transport, library.material, library.coordinates.datasetId)) {
            PublishedVault.TooNew -> throw GitSetupFailure.VaultUnavailable()
            is PublishedVault.Identity -> {
                // Only the library's own vault is rewrapped. A device still holding an unused vault
                // of its own takes the library's here, as connecting would have: publishing its own
                // would give the library a second vault.
                val joined = vaultStep { vault.joinLibraryVault(published.identity) }
                if (joined != LibraryVaultAvailability.READY) throw GitSetupFailure.VaultKeyUnavailable()
            }
            PublishedVault.Absent, PublishedVault.Unreadable -> when (io { vault.libraryVaultAvailability }) {
                LibraryVaultAvailability.READY -> Unit
                LibraryVaultAvailability.KEY_MISSING -> if (minting) throw GitSetupFailure.VaultKeyUnavailable() else return null
                LibraryVaultAvailability.NONE -> if (!minting) return null
            }
        }
        return prepareVault(kit, VaultAuthenticationReason.NewGitRecoveryCode)
    }

    // MARK: Replacing the keys

    /** What [rotateKeys] reports about its rounds; never part of an error. */
    private class RotationProgress {
        var attempts = 0

        /** Every try found the branch ahead of the round before it. */
        var branchKeptMoving = false
    }

    private sealed class Replacement {
        /** The repository holds the new library and this device has moved to it. */
        object Done : Replacement()

        /** The branch changed after the last round; sync again and retry. */
        object BranchMoved : Replacement()

        /**
         * The repository still holds the old library. The new keys go, unless the push may yet
         * land.
         */
        class NotReplaced(val failure: GitSetupFailure, val mayStillLand: Boolean = false) : Replacement()

        /** The new keys stay, whatever else happened: see the failure. */
        class KeysKept(val failure: GitSetupFailure) : Replacement()
    }

    private suspend fun replaceKeys(progress: RotationProgress): GitRecoveryCode {
        if (!coordination.isGitActive) throw GitSetupFailure.SyncBeforeRotation()
        // An unfinished provider switch pins the library's location; moving it now would leave the
        // repository on new keys this device could not save.
        if (coordination.hasUnfinishedProviderSwitch) throw GitSetupFailure.SwitchInProgress()
        return activeLibrary().use { old ->
            val coordinates = old.coordinates
            waitingFailure()?.let { throw it }
            if (vault != null) {
                currentStep.value = GitSetupStep.CHECKING_REPOSITORY
                when (val published = publishedVault(old.target, old.transport, old.material, coordinates.datasetId)) {
                    PublishedVault.TooNew -> throw GitSetupFailure.VaultUnavailable()
                    is PublishedVault.Identity -> vaultStep { vault.checkCanJoinLibraryVault(published.identity) }
                    PublishedVault.Absent, PublishedVault.Unreadable -> Unit
                }
            }
            val next = coordinates.copy(datasetId = UUID.randomUUID())
            wiping(GitLibraryKeys.mint()) { material ->
                GitSyncRecovery.Kit.generate(next.datasetId).use { kit -> replaceKeys(old, next, material, kit, progress) }
            }
        }
    }

    private suspend fun replaceKeys(
        old: ActiveLibrary, next: GitCoordinates, material: ByteArray, kit: GitSyncRecovery.Kit, progress: RotationProgress,
    ): GitRecoveryCode {
        var rotation: SecureSnippetStore.PendingVaultRotation? = null
        var keepsNewKeys = false
        try {
            currentStep.value = GitSetupStep.PREPARING_KEYS
            // Asks for the owner and opens every secure snippet once, before any key is stored or
            // anything is pushed: a refusal must leave nothing behind.
            withSecret(kit) { secret ->
                vaultStep { rotation = vault?.prepareVaultRotation(secret!!, VaultAuthenticationReason.ReplaceGitKeys) }
            }
            // Unlocking the vault to re-seal it asked the owner. With nothing to re-seal nobody was
            // asked yet, whatever a screen believed about the vault.
            if (rotation?.authenticatedOwner != true) askOwner(VaultAuthenticationReason.ReplaceGitKeys)
            val files = try {
                io {
                    val files = keyFiles(material, kit, rotation?.identity)
                    connection.keys.install(material, next.keyScope)
                    files
                }
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (_: Exception) {
                throw GitSetupFailure.KeyUnavailable()
            }

            for (attempt in 1..MAXIMUM_ROTATION_ATTEMPTS) {
                // Everything this device has must be in the repository, and everything in the
                // repository on this device, before the old library is dropped.
                currentStep.value = GitSetupStep.SYNCING
                when (coordination.syncNow()) {
                    GitSyncRoundResult.SYNCED -> Unit
                    GitSyncRoundResult.HELD_BACK -> throw GitSetupFailure.HeldRecords(coordination.heldRecords)
                    GitSyncRoundResult.NOT_SYNCED -> throw waitingFailure() ?: GitSetupFailure.SyncBeforeRotation()
                }
                progress.attempts = attempt
                val code = settled {
                    // From here on the new keys stay unless they provably serve nothing.
                    keepsNewKeys = true
                    when (val result = replaceLibraryWithSyncStopped(old, next, files, rotation, GitRecoveryCode(kit.code))) {
                        Replacement.Done -> GitRecoveryCode(kit.code)
                        Replacement.BranchMoved -> {
                            keepsNewKeys = false
                            null
                        }
                        is Replacement.NotReplaced -> {
                            keepsNewKeys = result.mayStillLand
                            throw result.failure
                        }
                        is Replacement.KeysKept -> throw result.failure
                    }
                }
                if (code != null) return code
            }
            progress.branchKeptMoving = true
            throw GitSetupFailure.Unreachable()
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                if (keepsNewKeys) {
                    // Stored; only the copies in memory go.
                    rotation?.finish()
                } else {
                    quietly {
                        connection.keys.forget(next.keyScope)
                        rotation?.let { vault?.discardVaultRotation(it) }
                    }
                }
            }
            throw error
        }
    }

    private suspend fun replaceLibraryWithSyncStopped(
        old: ActiveLibrary,
        next: GitCoordinates,
        files: Map<String, ByteArray>,
        rotation: SecureSnippetStore.PendingVaultRotation?,
        code: GitRecoveryCode,
    ): Replacement {
        var pushed = false
        var result: Replacement? = null
        try {
            coordination.withSyncStopped {
                result = replaceLibrary(old, next, files, rotation, code, onPush = { pushed = true })
            }
        } catch (failure: Exception) {
            // Once there is a result it stands, whether or not sync started again. An error that
            // no step expected leaves what the push did unknown: keep the keys. Otherwise nothing
            // was pushed, usually because sync was busy with another account change.
            return result ?: if (pushed) {
                Replacement.KeysKept(GitSetupFailure.RotationUncertain(code))
            } else {
                Replacement.NotReplaced(failure as? GitSetupFailure ?: GitSetupFailure.Busy())
            }
        }
        return checkNotNull(result) { "withSyncStopped did not run its block" }
    }

    /**
     * The replacing push and, once the repository holds the new library, this device's move to
     * it. Runs with sync stopped.
     */
    private suspend fun replaceLibrary(
        old: ActiveLibrary,
        next: GitCoordinates,
        files: Map<String, ByteArray>,
        rotation: SecureSnippetStore.PendingVaultRotation?,
        code: GitRecoveryCode,
        onPush: () -> Unit,
    ): Replacement {
        val current = old.coordinates
        // The commit the engine last fetched is the library this device has merged.
        val head = coordination.mergedCursor(current.syncStateFolderKey)?.let { GitSyncTransport.commitOf(it, current.datasetId) }
            ?: return Replacement.NotReplaced(GitSetupFailure.SyncBeforeRotation())
        // The library must still be the saved one, and the move to its replacement must be
        // possible: asked now, because after the push it is too late.
        if (saving { connection.coordinates() } != current) return Replacement.NotReplaced(GitSetupFailure.LibraryChanged())
        if (!coordination.mayMoveGitTo(next.syncStateFolderKey)) return Replacement.NotReplaced(GitSetupFailure.SwitchInProgress())
        // Rounds ran since the vault was checked. With sync stopped, make sure what it holds now
        // can still be re-sealed before the old library is dropped.
        if (rotation != null && vault != null) {
            try {
                vaultStep { vault.checkVaultRotation(rotation) }
            } catch (failure: GitSetupFailure) {
                return Replacement.NotReplaced(failure)
            }
        }
        currentStep.value = GitSetupStep.WRITING_REPOSITORY
        onPush()
        try {
            old.transport.replaceLibrary(current.datasetId, next.datasetId, files, current.mode, head)
        } catch (failure: SyncTransportFailure) {
            // A lost response can hide a push that landed.
            currentStep.value = GitSetupStep.CHECKING_RESULT
            val state = stateOrNull(old.target)
            val mayLand = mayHaveBeenCarriedOut(failure)
            if (state == null) {
                return if (mayLand) {
                    Replacement.KeysKept(GitSetupFailure.RotationUncertain(code))
                } else {
                    Replacement.NotReplaced(old.target.failure(failure))
                }
            }
            val dataset = (state as? GitSyncTransport.RepositoryState.Library)?.datasetId
            if (dataset != next.datasetId) {
                if (dataset != current.datasetId) return Replacement.NotReplaced(GitSetupFailure.LibraryChanged())
                if (failure == SyncTransportFailure.Unreachable("git_ref_moved")) return Replacement.BranchMoved
                return Replacement.NotReplaced(old.target.failure(failure), mayLand)
            }
        }
        // The repository holds the new library and only `code` opens its envelopes. Whatever fails
        // from here, the code is handed out; reconnecting finishes the move with the keys already
        // stored.
        return try {
            currentStep.value = GitSetupStep.UPDATING_SECURE_SNIPPETS
            if (rotation != null && vault != null) io { vault.commitVaultRotation(rotation) }
            currentStep.value = GitSetupStep.SAVING
            io { connection.save(next, old.token) }
            forgetRetiredKey(current.keyScope)
            Replacement.Done
        } catch (_: Exception) {
            Replacement.KeysKept(GitSetupFailure.RotatedButNotSaved(code))
        }
    }

    /**
     * Why the keys cannot be replaced while sync holds secure snippets back. Whatever waits is
     * not in this device's library, so it would not be uploaded again.
     */
    private suspend fun waitingFailure(): GitSetupFailure? {
        if (!coordination.isWaitingForVault) return null
        return when (vault?.let { io { it.libraryVaultAvailability } }) {
            // With the key here, what waits is a secure conflict that needs the vault open.
            LibraryVaultAvailability.READY -> GitSetupFailure.PendingSecureConflicts()
            // The vault is on this device without its key: the recovery code restores it.
            LibraryVaultAvailability.KEY_MISSING -> GitSetupFailure.VaultKeyUnavailable()
            LibraryVaultAvailability.NONE, null -> GitSetupFailure.VaultHeldElsewhere()
        }
    }

    // MARK: The library's vault

    private sealed class PublishedVault {
        object Absent : PublishedVault()
        class Identity(val identity: LibraryVaultIdentity) : PublishedVault()

        /** Damaged, or sealed under another key. Safe to replace. */
        object Unreadable : PublishedVault()

        /** Written by a newer build. Never replaced from this one. */
        object TooNew : PublishedVault()
    }

    private suspend fun publishedVault(
        target: Target, transport: GitSyncTransport, material: ByteArray, datasetId: UUID,
    ): PublishedVault {
        val file = target.mapped { transport.readFile(GitSyncVault.PATH) } ?: return PublishedVault.Absent
        return try {
            io { PublishedVault.Identity(GitSyncVault.open(file, material, datasetId)) }
        } catch (_: GitSyncVault.Failure.UnsupportedVersion) {
            PublishedVault.TooNew
        } catch (_: GitSyncVault.Failure) {
            PublishedVault.Unreadable
        } catch (_: SnippetCrypto.Failure) {
            // A cipher this device does not provide says nothing about the file, so it must not
            // be taken for one that may be replaced.
            throw GitSetupFailure.VaultUnavailable()
        }
    }

    /** The vault to publish under `kit`. May ask the device owner. Leaves nothing behind when it fails. */
    private suspend fun prepareVault(
        kit: GitSyncRecovery.Kit, reason: VaultAuthenticationReason,
    ): SecureSnippetStore.PreparedLibraryVault? {
        val vault = vault ?: return null
        currentStep.value = GitSetupStep.PREPARING_KEYS
        var prepared: SecureSnippetStore.PreparedLibraryVault? = null
        try {
            withSecret(kit) { secret -> vaultStep { prepared = vault.prepareLibraryVault(secret!!, reason) } }
        } catch (error: Throwable) {
            withContext(NonCancellable) { discard(prepared) }
            throw error
        }
        return prepared
    }

    /** Writes the published vault's document on this device (a no-op for a vault that was already here). */
    private suspend fun adopt(prepared: SecureSnippetStore.PreparedLibraryVault?) {
        if (prepared != null && vault != null) vaultStep { vault.joinLibraryVault(prepared.identity) }
    }

    private suspend fun discard(prepared: SecureSnippetStore.PreparedLibraryVault?) {
        if (prepared != null) quietly { vault?.discardMintedLibraryVault(prepared) }
    }

    /** Runs a vault operation off the main thread (the owner's prompt moves itself) and maps its failures. */
    private suspend fun <T> vaultStep(work: suspend () -> T): T = try {
        withContext(ioDispatcher) { work() }
    } catch (failure: LibraryVaultFailure) {
        throw when (failure) {
            is LibraryVaultFailure.DifferentVault -> GitSetupFailure.DifferentVault(failure.secureCount)
            is LibraryVaultFailure.KeyUnavailable -> GitSetupFailure.VaultKeyUnavailable()
            is LibraryVaultFailure.Authentication -> GitSetupFailure.VaultAuthentication()
            is LibraryVaultFailure.IncorrectRecoveryCode -> GitSetupFailure.IncorrectVaultRecoveryCode()
            is LibraryVaultFailure.Unreadable -> GitSetupFailure.LocalVaultUnreadable()
            is LibraryVaultFailure.RecoveryCodeRequired -> GitSetupFailure.RecoveryCodeRequired()
            is LibraryVaultFailure.PendingConflicts -> GitSetupFailure.PendingSecureConflicts()
            // Only linking to an iCloud library reports this one.
            is LibraryVaultFailure.LibraryHasNoVault -> GitSetupFailure.DifferentVault(failure.secureCount)
        }
    } catch (_: VaultKeyStoreException) {
        throw GitSetupFailure.KeyUnavailable()
    } catch (_: SnippetCrypto.Failure) {
        throw GitSetupFailure.KeyUnavailable()
    }

    private suspend fun askOwner(reason: VaultAuthenticationReason) {
        val result = try {
            owner.authenticate(reason)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            VaultAuthenticationResult.FAILED
        }
        if (result != VaultAuthenticationResult.SUCCESS) throw GitSetupFailure.VaultAuthentication(result)
    }

    // MARK: The saved library

    /** The saved library with its key and a transport pinned to its dataset. */
    private class ActiveLibrary(
        val coordinates: GitCoordinates,
        val target: Target,
        val material: ByteArray,
        val transport: GitSyncTransport,
    ) : AutoCloseable {
        val token: String? get() = target.token
        override fun close() = material.fill(0)
    }

    private suspend fun activeLibrary(): ActiveLibrary {
        val coordinates = saving { connection.coordinates() } ?: throw GitSetupFailure.NotConfigured()
        val target = io {
            val token = connection.tokenOrNull(coordinates)
            try {
                Target(connection.remote(coordinates, token), token)
            } catch (_: GitRemoteConfigurationException) {
                throw GitSetupFailure.NotConfigured()
            }
        }
        val material = stored { connection.keys.material(coordinates.keyScope) } ?: throw GitSetupFailure.KeyUnavailable()
        return ActiveLibrary(coordinates, target, material, transport(target, coordinates.datasetId))
    }

    /**
     * While Git is the active provider only its own repository and branch may be reconnected: a
     * new token, a recovered key, or the library that replaced the old one there (a branch holds
     * exactly one library). Any other destination needs the review of a provider switch.
     */
    private suspend fun requireReconnectable(remote: GitRemote) {
        if (!coordination.isGitActive) return
        val active = saving { connection.coordinates() } ?: return
        if (!active.repository.sameEndpoint(remote.location) || active.branch != remote.branch) {
            throw GitSetupFailure.OtherLibraryActive(active.displayLocation)
        }
    }

    /**
     * The key scope of the library Git was syncing when `datasetId` has taken its place on the
     * same branch; null when nothing active is being replaced.
     */
    private suspend fun replacedLibrary(remote: GitRemote, datasetId: UUID): GitLibraryKeyScope? {
        if (!coordination.isGitSelected) return null
        val active = saving { connection.coordinates() } ?: return null
        val isReplaced = active.repository.sameEndpoint(remote.location) && active.branch == remote.branch && active.datasetId != datasetId
        return active.keyScope.takeIf { isReplaced }
    }

    /** Forgets the key of a library the branch no longer holds, unless the deletion would reach other devices. */
    private suspend fun forgetRetiredKey(scope: GitLibraryKeyScope) {
        if (!connection.keys.isSharedBetweenDevices) quietly { connection.keys.forget(scope) }
    }

    private suspend fun save(target: Target, datasetId: UUID, mode: GitLibraryMode) {
        val remote = target.remote
        requireReconnectable(remote)
        val coordinates = GitCoordinates(remote.location, remote.branch, remote.username, datasetId, mode)
        var isSaved = false
        suspend fun write() {
            if (!coordination.mayMoveGitTo(coordinates.syncStateFolderKey)) throw GitSetupFailure.SwitchInProgress()
            saving { connection.save(coordinates, target.token) }
            isSaved = true
        }
        try {
            // Rewriting the active provider's settings must not race its transport.
            if (coordination.isGitActive) coordination.withSyncStopped { write() } else write()
        } catch (failure: GitSetupFailure) {
            throw failure
        } catch (_: Exception) {
            // Saved is saved, whether or not sync started again.
            if (!isSaved) throw GitSetupFailure.Busy()
        }
    }

    // MARK: Remotes

    /** Where an operation goes, as whom, and what its failures mean there. */
    private class Target(val remote: GitRemote, val token: String?) {
        private val host = (remote.location as? GitRepositoryLocation.Ssh)?.let { GitSshHost(it.location) }

        fun failure(failure: SyncTransportFailure): GitSetupFailure = GitSetupFailure.of(failure, host)

        suspend fun <T> mapped(work: suspend () -> T): T = try {
            work()
        } catch (failure: SyncTransportFailure) {
            throw failure(failure)
        }
    }

    private suspend fun validated(form: GitSetupForm): Target {
        val location = location(form) ?: throw GitSetupFailure.InvalidUrl()
        val branch = form.branch.trimFoundationWhitespace()
        if (!GitRemote.isValidBranch(branch)) throw GitSetupFailure.InvalidBranch()
        if (location is GitRepositoryLocation.Ssh) {
            if (ssh == null) throw GitSetupFailure.SshUnavailable()
            return Target(GitRemote.ssh(location.location, branch), token = null)
        }
        val username = form.username.trimFoundationWhitespace().ifEmpty { GitHostGuide.defaultUsername(form.repository).orEmpty() }
        if (!GitRemote.isValidUsername(username)) throw GitSetupFailure.InvalidUsername()
        val token = form.token.trimFoundationWhitespace().ifEmpty { savedToken(location, branch, username).orEmpty() }
        if (!GitRemote.isValidToken(token)) throw GitSetupFailure.MissingToken()
        return try {
            Target(GitRemote.https(location.spec, branch, username, token, connection.allowsInsecureLoopback), token)
        } catch (_: GitRemoteConfigurationException) {
            throw GitSetupFailure.InvalidUrl()
        }
    }

    /** The saved token, only for exactly the saved address, branch and user. */
    private suspend fun savedToken(location: GitRepositoryLocation, branch: String, username: String): String? = saving {
        connection.coordinates()
            ?.takeIf { it.repository == location && it.branch == branch && it.username == username }
            ?.let(connection::tokenOrNull)
    }

    private fun location(form: GitSetupForm): GitRepositoryLocation? = try {
        GitRepositoryLocation.parse(form.repository, connection.allowsInsecureLoopback)
    } catch (_: GitRemoteConfigurationException) {
        null
    }

    private suspend fun transport(target: Target, expectedDatasetId: UUID? = null): GitSyncTransport = GitSyncTransport(
        GitSyncTransport.Configuration(target.remote, scratchDirectory, expectedDatasetId, ssh?.connector),
        httpEngine = if (target.remote.location.isSsh) null else engine(),
        ioDispatcher = ioDispatcher,
    )

    /** One engine for every step. Made off the main thread: OkHttp reads the system's trust store. */
    private suspend fun engine(): GitHttpEngine = httpEngine ?: ownedEngine
        ?: io { OkHttpGitHttpEngine(connection.allowsInsecureLoopback) }.also { ownedEngine = it }

    /** What the repository holds now, or null when it cannot be asked. */
    private suspend fun stateOrNull(target: Target): GitSyncTransport.RepositoryState? = try {
        transport(target).inspectRepository()
    } catch (_: SyncTransportFailure) {
        null
    }

    private suspend fun visibility(location: GitRepositoryLocation): GitRepositoryVisibility {
        currentStep.value = GitSetupStep.CHECKING_VISIBILITY
        val engine = engine()
        return withTimeoutOrNull(VISIBILITY_TIMEOUT) { GitVisibilityCheck.visibility(location, engine) }
            ?: GitRepositoryVisibility.UNKNOWN
    }

    // MARK: Small parts

    private fun keyFiles(material: ByteArray, kit: GitSyncRecovery.Kit, vault: LibraryVaultIdentity?): Map<String, ByteArray> {
        val files = linkedMapOf(GitSyncRecovery.PATH to GitSyncRecovery.seal(material, kit))
        if (vault != null) files[GitSyncVault.PATH] = GitSyncVault.seal(vault, material, kit.datasetId)
        return files
    }

    /** The entered code; null when none was entered. */
    private fun kit(recoveryCode: CharSequence?, datasetId: UUID): GitSyncRecovery.Kit? {
        if (recoveryCode.isNullOrBlank()) return null
        return try {
            GitSyncRecovery.Kit.fromCode(recoveryCode, datasetId)
        } catch (_: GitSyncRecovery.Failure.InvalidCode) {
            throw GitSetupFailure.InvalidRecoveryCode()
        }
    }

    private suspend fun recovered(envelope: ByteArray, kit: GitSyncRecovery.Kit): ByteArray = try {
        io { GitSyncRecovery.open(envelope, kit) }
    } catch (_: GitSyncRecovery.Failure.IncorrectCode) {
        throw GitSetupFailure.IncorrectRecoveryCode()
    } catch (_: GitSyncRecovery.Failure) {
        throw GitSetupFailure.RecoveryUnavailable()
    } catch (_: SnippetCrypto.Failure) {
        throw GitSetupFailure.KeyUnavailable()
    }

    private suspend fun opens(envelope: ByteArray, kit: GitSyncRecovery.Kit): Boolean = io {
        try {
            GitSyncRecovery.open(envelope, kit).fill(0)
            true
        } catch (_: GitSyncRecovery.Failure) {
            false
        } catch (_: SnippetCrypto.Failure) {
            false
        }
    }

    private suspend inline fun <T> withSecret(kit: GitSyncRecovery.Kit?, work: suspend (ByteArray?) -> T): T {
        val secret = kit?.secret()
        try {
            return work(secret)
        } finally {
            secret?.fill(0)
        }
    }

    private suspend fun <T> operation(work: suspend () -> T): T = gate.withLock {
        try {
            work()
        } finally {
            currentStep.value = null
        }
    }

    /**
     * Runs the part of an operation that must come to an end once it began. It keeps the
     * caller's dispatcher, so its result reaches even a caller that was cancelled meanwhile
     * (`withContext` drops a result only when it also changes the dispatcher).
     */
    private suspend fun <T> settled(work: suspend () -> T): T = withContext(NonCancellable) { work() }

    private suspend fun <T> io(work: () -> T): T = withContext(ioDispatcher) { work() }

    /** Reads or writes the saved connection; a storage that does not work is [GitSetupFailure.SaveFailed]. */
    private suspend fun <T> saving(work: () -> T): T = try {
        io(work)
    } catch (_: IOException) {
        throw GitSetupFailure.SaveFailed()
    } catch (_: GitRemoteConfigurationException) {
        throw GitSetupFailure.SaveFailed()
    }

    /** Reads a library key; a key store that does not answer is not "no key". */
    private suspend fun <T> stored(work: () -> T): T = try {
        io(work)
    } catch (_: IOException) {
        throw GitSetupFailure.KeyUnavailable()
    }

    /** Tidies up. A key that could not be deleted is harmless, and hides no other failure. */
    private suspend fun quietly(work: () -> Unit) {
        try {
            io(work)
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (_: Exception) {
            // See above.
        }
    }

    private companion object {
        const val MAXIMUM_ROTATION_ATTEMPTS = 3
        val VISIBILITY_TIMEOUT = 10.seconds

        val RECONNECT_DETAILS = setOf(
            "git_library_replaced", "git_repository_not_initialized", "git_library_mode_changed", "git_key_required",
        )

        /** Failures that come before a request could have reached the host, or that prove it changed nothing. */
        val NOTHING_DONE = setOf(
            "git_ref_moved", "git_local_storage", "git_network_-1000", "git_network_-1003", "git_network_-1004", "git_network_-1022",
            "git_ssh_device_key_unavailable",
        )

        /**
         * Whether a push that failed like this may have been carried out, or may still be: a host
         * can go on working on a request whose answer nobody waits for any more, so that even a
         * repository seen without it is no proof yet. Swift takes that first look as final.
         *
         * A push that got no answer ends its operation at once, so any other failure means that
         * no push of the operation is open.
         */
        fun mayHaveBeenCarriedOut(failure: SyncTransportFailure): Boolean = when (failure) {
            is SyncTransportFailure.Unreachable -> failure.detail !in NOTHING_DONE
            is SyncTransportFailure.Rejected -> when (val rejection = failure.rejection) {
                // A 503 can come from a gateway that gave up on a host that is still working.
                is SyncRejection.RateLimited -> true
                is SyncRejection.Permanent -> rejection.detail == "git_response_too_large"
                else -> false
            }
            else -> false
        }

        fun rotationReason(error: Throwable): GitKeyRotationReport.Reason = when (error) {
            is GitSetupFailure.SyncBeforeRotation, is GitSetupFailure.HeldRecords, is GitSetupFailure.SwitchInProgress,
            is GitSetupFailure.NotConfigured, is GitSetupFailure.RemoveWhileActive,
            -> GitKeyRotationReport.Reason.NOT_SYNCING
            is GitSetupFailure.PendingSecureConflicts -> GitKeyRotationReport.Reason.PENDING_SECURE_CONFLICTS
            is GitSetupFailure.VaultAuthentication -> GitKeyRotationReport.Reason.AUTHENTICATION
            is GitSetupFailure.DifferentVault, is GitSetupFailure.VaultKeyUnavailable, is GitSetupFailure.VaultUnavailable,
            is GitSetupFailure.LocalVaultUnreadable, is GitSetupFailure.VaultHeldElsewhere,
            -> GitKeyRotationReport.Reason.VAULT
            is GitSetupFailure.KeyUnavailable -> GitKeyRotationReport.Reason.KEY_STORAGE
            is GitSetupFailure.LibraryChanged, is GitSetupFailure.NotALibrary, is GitSetupFailure.ForeignBranch,
            -> GitKeyRotationReport.Reason.LIBRARY_CHANGED
            is GitSetupFailure.Authentication, is GitSetupFailure.Refused, is GitSetupFailure.PushRejected,
            is GitSetupFailure.PushTooLarge, is GitSetupFailure.RepositoryNotFound, is GitSetupFailure.SshPermissionDenied,
            is GitSetupFailure.SshHostKeyUnknown, is GitSetupFailure.SshHostKeyChanged,
            -> GitKeyRotationReport.Reason.REJECTED
            is GitSetupFailure.Unreachable, is GitSetupFailure.RateLimited, is GitSetupFailure.UnsupportedServer,
            is GitSetupFailure.SshIncompatible, is GitSetupFailure.SshNoGit, is GitSetupFailure.SshUnavailable,
            -> GitKeyRotationReport.Reason.UNREACHABLE
            is GitSetupFailure.Busy -> GitKeyRotationReport.Reason.BUSY
            else -> GitKeyRotationReport.Reason.OTHER
        }
    }
}
