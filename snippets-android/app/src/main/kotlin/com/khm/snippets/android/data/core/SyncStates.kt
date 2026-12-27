package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.HeldSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncConnections
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.core.library.LibraryQuarantine
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.app.SyncActionResult
import com.khm.snippets.core.sync.app.SyncCoordinatorStatus
import com.khm.snippets.core.sync.app.SyncProviderId
import com.khm.snippets.core.sync.app.SyncRunState
import com.khm.snippets.core.sync.app.SyncVaultWait
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.sync.app.SyncStartIssue as CoreStartIssue
import com.khm.snippets.core.sync.app.SyncSwitchPhase as CoreSwitchPhase
import com.khm.snippets.core.state.SyncRecoveryAction as CoreRecoveryAction

/** From what `:core` says about sync to what the screens show, and back. Pure. */
internal object SyncStates {

    fun kindOf(id: SyncProviderId): SyncProviderKind = when (id) {
        SyncProviderId.ICLOUD -> SyncProviderKind.ICloud
        SyncProviderId.GIT -> SyncProviderKind.Git
        SyncProviderId.SNIPPETS_CLOUD -> SyncProviderKind.SnippetsCloud
    }

    fun idOf(kind: SyncProviderKind): SyncProviderId = SyncProviderId.entries.first { kindOf(it) == kind }

    fun statusOf(core: SyncCoordinatorStatus, connections: SyncConnections, offersChoice: Boolean): SyncStatus = SyncStatus(
        isEnabled = core.selection.isEnabled,
        provider = providerOf(core, connections),
        state = stateOf(core.state, core.selection.provider, core.vaultWait),
        hasFetchedLibrary = core.hasFetchedLibrary,
        recoveryAction = core.recoveryAction?.let { actionOf(it, core.selection.provider) },
        connections = connections,
        offersChoice = offersChoice,
        heldSnippets = core.heldRecords.map { (id, reason) -> HeldSnippet(id, reason) },
    )

    /**
     * The selected one. While sync is off, one that is connected stands in for a selected one that
     * is not, or that nobody has selected: it is the one sync would start with.
     */
    private fun providerOf(core: SyncCoordinatorStatus, connections: SyncConnections): SyncProvider? {
        val selected = core.selection.provider?.let(::kindOf)
        return selected?.let(connections::of)
            ?: if (core.selection.isEnabled) {
                // Its link is gone. Without a saved connection there is nothing to say about a repository.
                when (selected) {
                    SyncProviderKind.ICloud -> SyncProvider.ICloud
                    SyncProviderKind.SnippetsCloud -> SyncProvider.SnippetsCloud(libraryId = null)
                    SyncProviderKind.Git, null -> null
                }
            } else {
                SyncProviderKind.entries.firstNotNullOfOrNull(connections::of)
            }
    }

    private fun stateOf(state: SyncRunState, provider: SyncProviderId?, wait: SyncVaultWait?): SyncState = when (state) {
        SyncRunState.Off -> SyncState.Off
        SyncRunState.Starting -> SyncState.Starting
        is SyncRunState.CannotStart -> SyncState.CannotStart(issueOf(state.issue, provider))
        is SyncRunState.Engine -> when (val engine = state.state) {
            // Closed: the next one is about to open.
            SyncEngineState.Disabled -> SyncState.Starting
            is SyncEngineState.Idle -> SyncState.Idle(engine.lastSync)
            SyncEngineState.Syncing -> SyncState.Syncing
            is SyncEngineState.Offline -> SyncState.Offline(engine.retryAfter)
            is SyncEngineState.NeedsAuthentication -> SyncState.NeedsAuthentication(SyncFailureCode(engine.detail))
            is SyncEngineState.NeedsAttention -> when (val cause = engine.cause) {
                is SyncEngineState.NeedsAttention.Cause.BackendRefused -> SyncState.NeedsAttention(SyncFailureCode(cause.detail))
                SyncEngineState.NeedsAttention.Cause.PushUnsupported -> SyncState.NeedsAttention(SyncFailureCode(PUSH_UNSUPPORTED))
                // The coordinator is opening another engine at this moment.
                SyncEngineState.NeedsAttention.Cause.TransportRestartRequired -> SyncState.Starting
            }
            is SyncEngineState.WaitingForVault -> SyncState.WaitingForVault(waitOf(wait, provider))
            is SyncEngineState.Halted -> SyncState.Halted(reasonOf(engine.reason, engine.detail), reviewOf(engine.reason, engine.detail))
        }
    }

    private fun issueOf(issue: CoreStartIssue, provider: SyncProviderId?): SyncStartIssue {
        if (provider == SyncProviderId.SNIPPETS_CLOUD) cloudIssueOf(issue)?.let { return it }
        val isICloud = provider == SyncProviderId.ICLOUD
        return when (issue) {
            CoreStartIssue.SELECTION_UNREADABLE -> SyncStartIssue.SelectionUnreadable
            CoreStartIssue.NEWER_LOCAL_STATE -> SyncStartIssue.NewerLocalState
            CoreStartIssue.CHECKPOINT_UNREADABLE -> SyncStartIssue.CheckpointUnreadable
            CoreStartIssue.NOT_CONNECTED -> if (isICloud) SyncStartIssue.ICloudNotLinked else SyncStartIssue.GitNotConnected
            CoreStartIssue.CREDENTIAL_REQUIRED -> SyncStartIssue.GitTokenMissing
            CoreStartIssue.KEY_REQUIRED -> if (isICloud) SyncStartIssue.ICloudKeyRequired else SyncStartIssue.GitKeyRequired
            CoreStartIssue.KEY_UNREADABLE -> if (isICloud) SyncStartIssue.ICloudKeyUnverified else SyncStartIssue.GitKeyUnverified
            CoreStartIssue.TEMPORARY -> SyncStartIssue.Temporary
        }
    }

    /** Null for what is not about the provider. */
    private fun cloudIssueOf(issue: CoreStartIssue): SyncStartIssue? = when (issue) {
        CoreStartIssue.NOT_CONNECTED -> SyncStartIssue.CloudNotConnected
        CoreStartIssue.CREDENTIAL_REQUIRED -> SyncStartIssue.CloudSignInRequired
        CoreStartIssue.KEY_REQUIRED -> SyncStartIssue.CloudKeyRequired
        CoreStartIssue.KEY_UNREADABLE -> SyncStartIssue.CloudSignInUnreadable
        else -> null
    }

    private fun waitOf(wait: SyncVaultWait?, provider: SyncProviderId?): VaultWait = when (wait) {
        // The records are here and the key is, too: a conflict waits for the unlock.
        SyncVaultWait.LOCKED -> VaultWait.SecureConflict
        SyncVaultWait.NO_VAULT, SyncVaultWait.OTHER -> when (provider) {
            SyncProviderId.GIT -> VaultWait.GitVaultNotSetUp
            SyncProviderId.ICLOUD -> VaultWait.ICloudVaultNotLinked
            SyncProviderId.SNIPPETS_CLOUD -> VaultWait.CloudVaultUndecided
            null -> VaultWait.Other
        }
        null -> VaultWait.Other
    }

    private fun reasonOf(reason: HaltReason, detail: HaltDetail): SyncHaltReason = when (reason) {
        HaltReason.MASS_DELETION -> SyncHaltReason.MassDeletion
        HaltReason.BACKEND_REFUSED -> SyncHaltReason.BackendRefused
        HaltReason.ACCOUNT_CHANGED -> SyncHaltReason.AccountChanged
        HaltReason.CHECKPOINT_UNREADABLE -> SyncHaltReason.CheckpointUnreadable
        HaltReason.REMOTE_DATA_RESET -> SyncHaltReason.RemoteDataReset
        HaltReason.MANIFEST_INTEGRITY_FAILED -> SyncHaltReason.ManifestIntegrityFailed
        HaltReason.LOCAL_LIBRARY_QUARANTINED ->
            if (detail.code == LibraryQuarantine.MISSING_CODE) SyncHaltReason.LocalLibraryMissing else SyncHaltReason.LocalLibraryQuarantined
        HaltReason.VAULT_UNREADABLE -> SyncHaltReason.VaultUnreadable
        HaltReason.SCHEMA_TOO_NEW -> SyncHaltReason.SchemaTooNew
    }

    private fun reviewOf(reason: HaltReason, detail: HaltDetail): DeletionReview? {
        if (reason != HaltReason.MASS_DELETION) return null
        fun number(name: String) = detail.arguments[name]?.toIntOrNull()
        val total = number("live") ?: return null
        val deleting = number("deletions") ?: return null
        return DeletionReview(deleting, total, keeps = total - deleting, allowedWithoutConfirmation = number("allowed") ?: return null)
    }

    /**
     * iCloud: only an Apple device can restore the library there, so the same action is called
     * Check Again. It merges this library with the one that was restored, and fails until there is one.
     */
    fun actionOf(action: CoreRecoveryAction, provider: SyncProviderId?): SyncRecoveryAction = when (action) {
        CoreRecoveryAction.APPLY_REMOTE_DELETIONS -> SyncRecoveryAction.ApplyRemoteDeletions
        CoreRecoveryAction.REFRESH_DELETION_REVIEW -> SyncRecoveryAction.RefreshDeletionReview
        CoreRecoveryAction.USE_CURRENT_ACCOUNT -> SyncRecoveryAction.UseCurrentAccount
        CoreRecoveryAction.REPAIR_CHECKPOINT -> SyncRecoveryAction.RepairCheckpoint
        CoreRecoveryAction.RESTORE_CLOUD_FROM_THIS_DEVICE ->
            if (provider == SyncProviderId.ICLOUD) SyncRecoveryAction.CheckAgain else SyncRecoveryAction.RestoreCloudFromThisDevice
        CoreRecoveryAction.RECLAIM_RECOVERY -> SyncRecoveryAction.ReclaimRecovery
        CoreRecoveryAction.RETRY_SYNC -> SyncRecoveryAction.RetrySync
        CoreRecoveryAction.CHECK_AGAIN -> SyncRecoveryAction.CheckAgain
    }

    fun phaseOf(phase: CoreSwitchPhase): SyncSwitchPhase = when (phase) {
        CoreSwitchPhase.CHECKING_DESTINATION -> SyncSwitchPhase.CheckingDestination
        CoreSwitchPhase.COMPARING_LIBRARIES -> SyncSwitchPhase.ComparingLibraries
        CoreSwitchPhase.UPLOADING_CHANGES -> SyncSwitchPhase.UploadingChanges
        CoreSwitchPhase.VERIFYING_SYNC -> SyncSwitchPhase.VerifyingSync
    }

    /**
     * @param isEnabled whether sync is on, after it.
     * @param target the provider of a switch.
     */
    fun outcomeOf(result: SyncActionResult, isEnabled: Boolean, target: SyncProviderId? = null): Outcome<Unit, SyncError> = when (result) {
        SyncActionResult.Done -> Outcome.Success(Unit)
        SyncActionResult.NotRunning -> Outcome.Failure(if (isEnabled) SyncError.RoundFailed else SyncError.NotEnabled)
        SyncActionResult.NotSynced -> Outcome.Failure(SyncError.RoundFailed)
        SyncActionResult.ActionUnavailable -> Outcome.Failure(SyncError.ActionUnavailable)
        SyncActionResult.Busy -> Outcome.Failure(SyncError.Busy)
        SyncActionResult.NotSaved -> Outcome.Failure(SyncError.NotSaved)
        is SyncActionResult.DestinationRefused -> Outcome.Failure(
            SyncError.DestinationRefused(result.issue?.let { SyncState.CannotStart(issueOf(it, target)) } ?: refusalOf(result.failure)),
        )
    }

    private fun refusalOf(failure: SyncTransportFailure?): SyncState {
        val rejection = (failure as? SyncTransportFailure.Rejected)?.rejection
        return when {
            rejection is SyncRejection.AuthenticationRequired -> SyncState.NeedsAuthentication(SyncFailureCode(rejection.detail))
            rejection is SyncRejection.Permanent -> SyncState.NeedsAttention(SyncFailureCode(rejection.detail))
            failure is SyncTransportFailure.PushUnsupported -> SyncState.NeedsAttention(SyncFailureCode(PUSH_UNSUPPORTED))
            else -> SyncState.Offline(retryAt = null)
        }
    }

    private const val PUSH_UNSUPPORTED = "push_unsupported"
}
