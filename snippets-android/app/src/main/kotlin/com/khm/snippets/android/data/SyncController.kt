package com.khm.snippets.android.data

import com.khm.snippets.core.sync.engine.SyncHoldReason
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** The providers this app knows. Which of them a build offers is [SyncOffer]. */
enum class SyncProviderKind { ICloud, Git, SnippetsCloud }

/** The providers of this build, in the order of the chooser. Git is always there. */
class SyncOffer(hasICloud: Boolean, hasSnippetsCloud: Boolean) {
    val kinds: List<SyncProviderKind> = buildList {
        if (hasICloud) add(SyncProviderKind.ICloud)
        add(SyncProviderKind.Git)
        if (hasSnippetsCloud) add(SyncProviderKind.SnippetsCloud)
    }
    val hasChoice: Boolean get() = kinds.size > 1

    operator fun contains(kind: SyncProviderKind): Boolean = kind in kinds
}

/** The provider that is set up on this device. */
sealed interface SyncProvider {
    val kind: SyncProviderKind

    data object ICloud : SyncProvider {
        override val kind: SyncProviderKind get() = SyncProviderKind.ICloud
    }

    /** @param location Host and path, for example `github.com/me/library`. */
    data class Git(val location: String, val branch: String, val isPlainText: Boolean = false) : SyncProvider {
        override val kind: SyncProviderKind get() = SyncProviderKind.Git
        override fun toString(): String = "Git(<hidden>)"
    }

    /** @param libraryId To compare devices by; null when this device is not connected any more. */
    data class SnippetsCloud(val libraryId: String?) : SyncProvider {
        override val kind: SyncProviderKind get() = SyncProviderKind.SnippetsCloud
    }
}

/** What this device is connected to, whether or not it syncs with it. Each connection is kept when sync goes elsewhere. */
data class SyncConnections(
    val iCloud: SyncProvider.ICloud? = null,
    val git: SyncProvider.Git? = null,
    val snippetsCloud: SyncProvider.SnippetsCloud? = null,
) {
    fun of(kind: SyncProviderKind): SyncProvider? = when (kind) {
        SyncProviderKind.ICloud -> iCloud
        SyncProviderKind.Git -> git
        SyncProviderKind.SnippetsCloud -> snippetsCloud
    }
}

/** A closed failure code of the sync layer (`git_http_401`, `quota_exceeded`, …). The UI phrases it. */
@JvmInline
value class SyncFailureCode(val value: String)

/** Why sync cannot start. */
enum class SyncStartIssue {
    NewerLocalState,
    CheckpointUnreadable,
    GitKeyRequired,
    GitTokenMissing,
    GitNotConnected,
    GitKeyUnverified,
    ICloudNotLinked,
    ICloudKeyRequired,

    /** The key store did not answer. */
    ICloudKeyUnverified,

    /** Nobody is signed in to Snippets Cloud here. */
    CloudNotConnected,
    CloudSignInRequired,

    /** Signed in, but this device cannot open the library, or its setup is not finished. */
    CloudKeyRequired,

    /** What is saved of the sign-in cannot be read any more. */
    CloudSignInUnreadable,

    /** Which provider was chosen cannot be read. It has to be chosen again. */
    SelectionUnreadable,

    /** A file could not be read or written. Sync tries again by itself. */
    Temporary,
}

/** Why sync waits for the vault. */
enum class VaultWait {
    /** A secure snippet changed on two devices and the key is here: unlock, then sync. */
    SecureConflict,

    /** The Git library's vault is not set up on this device. */
    GitVaultNotSetUp,

    /** Secure snippets were set up on an Apple device after this one was linked. */
    ICloudVaultNotLinked,

    /** The library of Snippets Cloud has secure snippets, and this device has no vault they open in. */
    CloudVaultUndecided,
    Other,
}

/** Why sync halted (screens-settings-data.md §6). [code] is shown under Details. */
enum class SyncHaltReason(val code: String) {
    MassDeletion("mass_deletion"),
    AccountChanged("account_changed"),
    CheckpointUnreadable("checkpoint_unreadable"),
    RemoteDataReset("remote_data_reset"),
    BackendRefused("backend_refused"),
    LocalLibraryQuarantined("local_library_quarantined"),

    /** There is no library file although this device has synced one. */
    LocalLibraryMissing("local_library_missing"),
    VaultUnreadable("vault_unreadable"),
    ManifestIntegrityFailed("manifest_integrity_failed"),
    SchemaTooNew("schema_too_new"),
}

/**
 * The numbers of a deletion batch that stopped sync. A mass-deletion halt without them
 * cannot be confirmed yet: its action is [SyncRecoveryAction.RefreshDeletionReview].
 */
data class DeletionReview(val deleting: Int, val total: Int, val keeps: Int, val allowedWithoutConfirmation: Int)

/** The engine state behind the status sentence. Times are seconds since 2001 (`AppleTime`). */
sealed interface SyncState {
    data object Off : SyncState
    data class CannotStart(val issue: SyncStartIssue) : SyncState
    data object Starting : SyncState
    data class Idle(val lastSyncedAt: Double?) : SyncState
    data object Syncing : SyncState
    data class Offline(val retryAt: Double?) : SyncState
    data class NeedsAuthentication(val code: SyncFailureCode) : SyncState
    data class NeedsAttention(val code: SyncFailureCode) : SyncState
    data class WaitingForVault(val wait: VaultWait) : SyncState
    data class Halted(val reason: SyncHaltReason, val deletion: DeletionReview? = null) : SyncState
}

/**
 * A record that stays where it is while everything else is synced.
 *
 * @param id Usually a snippet of this library; not when the provider has one that is too large.
 */
data class HeldSnippet(val id: UUID, val reason: SyncHoldReason)

/** What the user can do about a stopped sync. */
enum class SyncRecoveryAction(val needsConfirmation: Boolean) {
    ApplyRemoteDeletions(true),
    RefreshDeletionReview(false),
    UseCurrentAccount(true),
    RepairCheckpoint(false),
    RestoreCloudFromThisDevice(true),
    ReclaimRecovery(true),
    RetrySync(false),
    CheckAgain(false),
}

/**
 * Everything the UI shows about sync.
 *
 * @param isEnabled The `Sync This Library` preference. "Local only" is this being false.
 * @param provider The provider sync uses, or would use when it is turned on: the selected one,
 *   else the one that is connected. Null on a fresh install: nothing is set up.
 * @param connections Everything this device is connected to.
 * @param offersChoice This build has more than one provider. Only the wording depends on it: "turn
 *   off sync" or "choose another provider".
 * @param hasFetchedLibrary True once one round ended idle with a sync date; until then an empty
 *   library shows the first-fetch state instead of the empty state.
 * @param recoveryAction The action a halt or start issue offers, or null.
 * @param heldSnippets What could not be synced although [state] says that sync is fine.
 */
data class SyncStatus(
    val isEnabled: Boolean = false,
    val provider: SyncProvider? = null,
    val state: SyncState = SyncState.Off,
    val hasFetchedLibrary: Boolean = false,
    val recoveryAction: SyncRecoveryAction? = null,
    val connections: SyncConnections = SyncConnections(),
    val offersChoice: Boolean = false,
    val heldSnippets: List<HeldSnippet> = emptyList(),
) {
    /** Sync runs with [kind] now. Everything that must not change under a running sync asks this. */
    fun isActive(kind: SyncProviderKind): Boolean = isEnabled && provider?.kind == kind

    /** Sync Now is offered while sync runs normally. */
    val canSyncManually: Boolean
        get() = isEnabled && recoveryAction == null &&
            (state is SyncState.Starting || state is SyncState.Idle || state is SyncState.Syncing || state is SyncState.Offline)

    val needsAttention: Boolean
        get() = state is SyncState.NeedsAuthentication || state is SyncState.NeedsAttention ||
            state is SyncState.CannotStart || state is SyncState.WaitingForVault || state is SyncState.Halted
}

sealed interface SyncError {
    /** Sync is off or no provider is set up. */
    data object NotEnabled : SyncError

    /** The round ended in the state [SyncController.status] now shows. */
    data object RoundFailed : SyncError

    /** The recovery action no longer applies. */
    data object ActionUnavailable : SyncError

    /** Another switch, or another change of the account, is running. */
    data object Busy : SyncError

    /** The choice could not be saved on this device. Everything is as before. */
    data object NotSaved : SyncError

    /**
     * The provider to switch to could not be opened or reached. Everything is as before, and sync
     * goes on with the provider before.
     *
     * @param state What [SyncStatus.state] would say of that provider.
     */
    data class DestinationRefused(val state: SyncState) : SyncError
}

/** What a provider switch is doing, in this order (`dialog/switch-progress`). */
enum class SyncSwitchPhase { CheckingDestination, ComparingLibraries, UploadingChanges, VerifyingSync }

/** Sync as the library and Settings drive it. The library never waits for any of this. */
interface SyncController {
    val status: StateFlow<SyncStatus>

    /** One manual round (Sync Now, pull to refresh): not paced, returns when the round ends. */
    suspend fun syncNow(): Outcome<Unit, SyncError>

    /** Runs a recovery action the user chose (and confirmed where it needs confirmation). */
    suspend fun performRecovery(action: SyncRecoveryAction): Outcome<Unit, SyncError>

    /**
     * The opt-in: turns `Sync This Library` on (merging the local library with the provider's)
     * or off. Turning it on needs a provider. Once it is off, nothing uses the provider's key or
     * session any more; after a failure to turn it off it is still on.
     */
    suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError>

    /**
     * `Switch and Sync`: merges this device's library with the one [kind] is connected to, then
     * syncs only with it. Also starts sync that was off. The provider before keeps its copy and
     * its connection. Succeeds only when the first round with the new provider ended in sync;
     * after [SyncError.RoundFailed] [status] says where things stand; after any other failure
     * nothing has changed. Nothing is ever deleted.
     *
     * @param onPhase Called when a phase begins, on any thread; never for an implementation that
     *   does not know its phases.
     */
    suspend fun switchTo(kind: SyncProviderKind, onPhase: (SyncSwitchPhase) -> Unit = {}): Outcome<Unit, SyncError>

    /**
     * A connection was saved, changed or removed (by the Git or iCloud setup): read them again,
     * so that [status] shows them. Returns when it does. With sync on, a round begins with the new
     * connection; [syncNow] after it would only be a second one.
     */
    suspend fun connectionsChanged()
}
