package com.khm.snippets.android.feature.shared

import com.khm.snippets.android.ui.icons.SnippetsIcon
import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.VaultWait
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.ui.model.SyncGlyph
import com.khm.snippets.android.ui.model.SyncReviewKind
import com.khm.snippets.core.icloud.ICloudFailureCode
import com.khm.snippets.core.sync.engine.SyncHoldReason

/** What the button of a Review card does. */
@Immutable
sealed interface SyncCardAction {
    @Immutable
    data class Recovery(val action: SyncRecoveryAction) : SyncCardAction

    @Immutable
    data object OpenSyncSettings : SyncCardAction

    /** Another round: nothing in Settings would help. */
    @Immutable
    data object TryAgain : SyncCardAction
}

/** The library's sync status: nothing, the quiet row, or the Review card (components.md §7). */
@Immutable
sealed interface LibrarySyncUi {
    @Immutable
    data object Hidden : LibrarySyncUi

    @Immutable
    data class Quiet(val glyph: SyncGlyph, val text: UiText) : LibrarySyncUi

    /** @param isHalt A tap on the card body opens the Review screen; otherwise Sync settings. */
    @Immutable
    data class Card(
        val kind: SyncReviewKind,
        val glyph: SyncGlyph,
        val text: UiText,
        val action: SyncCardAction?,
        val isHalt: Boolean,
    ) : LibrarySyncUi
}

/** The sync item of the library's More menu, first match (screens-library-editor.md §3). */
@Immutable
sealed interface SyncMenuAction {
    @Immutable
    data class Recovery(val action: SyncRecoveryAction) : SyncMenuAction

    @Immutable
    data object OpenSyncSettings : SyncMenuAction

    @Immutable
    data object SyncNow : SyncMenuAction

    @Immutable
    data class TurnOn(val provider: UiText) : SyncMenuAction

    @Immutable
    data object SetUp : SyncMenuAction
}

/**
 * The one place that phrases sync: the status sentence (screens-settings-data.md §4), the
 * library row's short forms (screens-library-editor.md §2.6) and the action titles. Pure: it
 * returns [UiText], which composables resolve.
 */
object SyncPresentation {
    fun providerName(provider: SyncProvider?): UiText = when (provider) {
        is SyncProvider.SnippetsCloud -> uiText(R.string.sync_provider_cloud)
        SyncProvider.ICloud -> uiText(R.string.sync_provider_icloud)
        is SyncProvider.Git, null -> uiText(R.string.sync_provider_git)
    }

    /** `Git · github.com/me/library (main)`, for the sync sheet. */
    fun providerLine(provider: SyncProvider?): UiText = when (provider) {
        is SyncProvider.Git -> uiText(R.string.sync_sheet_provider_git, provider.location, provider.branch)
        is SyncProvider.SnippetsCloud ->
            provider.libraryId?.let { uiText(R.string.sync_sheet_provider_cloud, it) } ?: uiText(R.string.sync_provider_cloud)
        SyncProvider.ICloud -> uiText(R.string.sync_provider_icloud)
        null -> uiText(R.string.sync_sheet_provider_none)
    }

    fun providerIcon(provider: SyncProvider?): SnippetsIcon = when (provider) {
        null, is SyncProvider.Git -> SnippetsIcon.Commit
        SyncProvider.ICloud, is SyncProvider.SnippetsCloud -> SnippetsIcon.Cloud
    }

    /** Where a library goes when sync starts: `github.com/me/library (main)`. */
    fun destination(provider: SyncProvider): UiText = when (provider) {
        is SyncProvider.Git -> uiText(R.string.sync_destination_git, provider.location, provider.branch)
        is SyncProvider.SnippetsCloud ->
            provider.libraryId?.let { uiText(R.string.sync_destination_cloud, it) } ?: uiText(R.string.sync_provider_cloud)
        SyncProvider.ICloud -> uiText(R.string.sync_provider_icloud)
    }

    @StringRes
    fun recoveryTitle(action: SyncRecoveryAction): Int = when (action) {
        SyncRecoveryAction.ApplyRemoteDeletions -> R.string.sync_recovery_confirm_deletions
        SyncRecoveryAction.RefreshDeletionReview -> R.string.sync_recovery_refresh_deletions
        SyncRecoveryAction.UseCurrentAccount -> R.string.sync_recovery_review_account
        SyncRecoveryAction.RepairCheckpoint -> R.string.sync_recovery_repair
        SyncRecoveryAction.RestoreCloudFromThisDevice -> R.string.sync_recovery_restore_cloud
        SyncRecoveryAction.ReclaimRecovery -> R.string.sync_recovery_take_over
        SyncRecoveryAction.RetrySync -> R.string.sync_recovery_try_again
        SyncRecoveryAction.CheckAgain -> R.string.sync_recovery_check_again
    }

    fun menuAction(status: SyncStatus): SyncMenuAction {
        val recovery = status.recoveryAction
        return when {
            recovery != null -> SyncMenuAction.Recovery(recovery)
            status.isEnabled && status.needsAttention -> SyncMenuAction.OpenSyncSettings
            status.isEnabled -> SyncMenuAction.SyncNow
            status.provider != null -> SyncMenuAction.TurnOn(providerName(status.provider))
            else -> SyncMenuAction.SetUp
        }
    }

    /** The full status sentence, the same everywhere it is shown. */
    fun sentence(status: SyncStatus, time: TimeFormatter): UiText {
        val provider = providerName(status.provider)
        if (status.isQuietlyOff) return uiText(R.string.sync_sentence_off)
        return when (val state = status.state) {
            SyncState.Off -> uiText(R.string.sync_sentence_off)
            is SyncState.CannotStart -> uiText(R.string.sync_sentence_cannot_start, uiText(startIssue(state.issue, status.offersChoice)))
            SyncState.Starting -> uiText(R.string.sync_sentence_starting)
            is SyncState.Idle -> {
                val last = state.lastSyncedAt
                val synced = when {
                    last == null -> uiText(R.string.sync_sentence_never)
                    time.isToday(last) -> uiText(R.string.sync_sentence_synced_today, time.shortTime(last))
                    else -> uiText(R.string.sync_sentence_synced_earlier, dateAndTime(last, time))
                }
                val held = status.heldSnippets.size
                if (held == 0) synced else UiText.Sentences(listOf(synced, UiText.Plural(R.plurals.sync_sentence_held, held)))
            }
            SyncState.Syncing -> uiText(R.string.sync_sentence_syncing)
            is SyncState.Offline -> state.retryAt?.let { uiText(R.string.sync_sentence_offline, provider, time.shortTime(it)) }
                ?: uiText(R.string.sync_sentence_offline_no_retry, provider)
            is SyncState.NeedsAuthentication ->
                uiText(R.string.sync_sentence_needs_authentication, provider, authenticationDetail(state.code, status.offersChoice))
            is SyncState.NeedsAttention -> attentionSentence(state.code, status)
            is SyncState.WaitingForVault -> when (state.wait) {
                VaultWait.SecureConflict -> uiText(R.string.sync_sentence_waiting_conflict)
                VaultWait.GitVaultNotSetUp -> uiText(R.string.sync_sentence_waiting_git_vault)
                VaultWait.ICloudVaultNotLinked -> uiText(R.string.sync_sentence_waiting_icloud_vault)
                VaultWait.CloudVaultUndecided -> uiText(R.string.sync_sentence_waiting_cloud_vault)
                VaultWait.Other -> uiText(R.string.sync_sentence_waiting_other)
            }
            is SyncState.Halted -> haltSentence(state, status.provider)
        }
    }

    /**
     * The library's row or card.
     *
     * @param libraryIsEmpty With no first fetch yet, an empty library uses the first-fetch
     *   wording.
     */
    fun libraryRow(status: SyncStatus, libraryIsEmpty: Boolean, time: TimeFormatter): LibrarySyncUi {
        if (status.isQuietlyOff) return LibrarySyncUi.Hidden
        val firstFetch = !status.hasFetchedLibrary && libraryIsEmpty
        val provider = providerName(status.provider)
        return when (val state = status.state) {
            SyncState.Off -> LibrarySyncUi.Hidden
            SyncState.Starting -> LibrarySyncUi.Quiet(
                SyncGlyph.Preparing,
                uiText(if (firstFetch) R.string.sync_row_preparing_first else R.string.sync_row_preparing),
            )
            SyncState.Syncing -> LibrarySyncUi.Quiet(
                SyncGlyph.Syncing,
                uiText(if (firstFetch) R.string.sync_row_fetching else R.string.sync_row_syncing),
            )
            is SyncState.Idle -> {
                val last = state.lastSyncedAt
                val held = status.heldSnippets.size
                when {
                    held > 0 -> LibrarySyncUi.Quiet(SyncGlyph.NeedsAttention, UiText.Plural(R.plurals.sync_row_held, held))
                    last != null -> LibrarySyncUi.Quiet(
                        SyncGlyph.Synced,
                        uiText(R.string.sync_row_synced, if (time.isToday(last)) time.shortTime(last) else dateAndTime(last, time)),
                    )
                    firstFetch -> LibrarySyncUi.Quiet(SyncGlyph.WaitingForFirstFetch, uiText(R.string.sync_row_waiting))
                    else -> LibrarySyncUi.Quiet(SyncGlyph.Synced, uiText(R.string.sync_row_not_synced, provider))
                }
            }
            is SyncState.Offline -> LibrarySyncUi.Quiet(
                SyncGlyph.Offline,
                if (firstFetch) uiText(R.string.sync_row_first_paused) else uiText(R.string.sync_row_unavailable, provider),
            )
            is SyncState.NeedsAuthentication -> if (status.provider == SyncProvider.ICloud) {
                // It happens at least every two weeks and nothing is wrong (D48).
                LibrarySyncUi.Quiet(SyncGlyph.NeedsAuthentication, uiText(R.string.sync_row_icloud_sign_in))
            } else {
                card(SyncReviewKind.NeedsAttention, SyncGlyph.NeedsAuthentication, sentence(status, time), status)
            }
            is SyncState.NeedsAttention -> card(
                SyncReviewKind.NeedsAttention,
                SyncGlyph.NeedsAttention,
                sentence(status, time),
                status,
                hasButton = state.code.value !in CODES_ANSWERED_BY_AN_UPDATE,
            )
            is SyncState.CannotStart -> card(SyncReviewKind.NeedsAttention, SyncGlyph.NeedsAttention, sentence(status, time), status)
            is SyncState.WaitingForVault -> card(SyncReviewKind.WaitingForVault, SyncGlyph.WaitingForVault, sentence(status, time), status)
            is SyncState.Halted -> when {
                state.reason == SyncHaltReason.SchemaTooNew -> LibrarySyncUi.Card(
                    kind = SyncReviewKind.Halted,
                    glyph = SyncGlyph.UpdateRequired,
                    text = uiText(R.string.sync_row_update_required),
                    action = null,
                    isHalt = true,
                )
                state.reason.risksData -> card(SyncReviewKind.HaltedDataAtRisk, SyncGlyph.HaltedDataAtRisk, sentence(status, time), status, isHalt = true)
                else -> card(SyncReviewKind.Halted, SyncGlyph.Halted, sentence(status, time), status, isHalt = true)
            }
        }
    }

    private fun card(
        kind: SyncReviewKind,
        glyph: SyncGlyph,
        text: UiText,
        status: SyncStatus,
        isHalt: Boolean = false,
        hasButton: Boolean = true,
    ): LibrarySyncUi.Card = LibrarySyncUi.Card(
        kind = kind,
        glyph = glyph,
        text = text,
        action = when {
            status.recoveryAction != null -> SyncCardAction.Recovery(status.recoveryAction)
            (status.state as? SyncState.NeedsAttention)?.code?.value in CODES_ANSWERED_BY_ANOTHER_ROUND -> SyncCardAction.TryAgain
            hasButton -> SyncCardAction.OpenSyncSettings
            else -> null
        },
        isHalt = isHalt,
    )

    /** Off because the user wants it so, and not because of something that has to be told or decided. */
    private val SyncStatus.isQuietlyOff: Boolean
        get() = !isEnabled && recoveryAction == null && state !is SyncState.CannotStart && state !is SyncState.Halted

    /** Why a switch to [provider] did not end in sync. [status] is how things stand now. */
    fun switchFailure(error: SyncError, provider: SyncProvider, status: SyncStatus, time: TimeFormatter): UiText = when (error) {
        SyncError.Busy -> uiText(R.string.switch_attention_busy)
        SyncError.NotSaved -> uiText(R.string.switch_attention_not_saved)
        is SyncError.DestinationRefused ->
            sentence(status.copy(isEnabled = true, provider = provider, state = error.state, recoveryAction = null), time)
        SyncError.RoundFailed, SyncError.NotEnabled, SyncError.ActionUnavailable -> sentence(status, time)
    }

    @StringRes
    fun holdReason(reason: SyncHoldReason): Int = when (reason) {
        SyncHoldReason.RECORD_TOO_LARGE -> R.string.sync_held_record_too_large
        SyncHoldReason.CONFLICT_TOO_LARGE -> R.string.sync_held_conflict_too_large
    }

    private val SyncHaltReason.risksData: Boolean
        get() = this == SyncHaltReason.MassDeletion || this == SyncHaltReason.RemoteDataReset || this == SyncHaltReason.ManifestIntegrityFailed

    private fun dateAndTime(appleSeconds: Double, time: TimeFormatter): UiText =
        uiText(R.string.time_date_and_time, time.mediumDate(appleSeconds), time.shortTime(appleSeconds))

    private fun attentionSentence(code: SyncFailureCode, status: SyncStatus): UiText {
        val detail = attentionDetail(code, status.provider, status.offersChoice)
        if (code.value == ICloudFailureCode.BLOCKED) {
            return uiText(R.string.sync_sentence_needs_authentication, providerName(status.provider), detail)
        }
        val sentence = uiText(R.string.sync_sentence_needs_attention, detail)
        // Git details already say what to do; the others get the generic next step.
        return if (code.value.startsWith(GIT_CODE_PREFIX)) sentence else UiText.Sentences(listOf(sentence, uiText(R.string.sync_sentence_fix_condition)))
    }

    private fun haltSentence(state: SyncState.Halted, provider: SyncProvider?): UiText {
        // Only an Apple device can put this library back, so nothing here speaks of restoring it.
        if (state.reason == SyncHaltReason.RemoteDataReset && provider == SyncProvider.ICloud) return uiText(R.string.sync_icloud_reset_happened)
        val isGit = provider is SyncProvider.Git
        val reason = uiText(haltReason(state.reason, isGit))
        val stopped = state.deletion?.let { uiText(R.string.sync_sentence_halted_detail, reason, deletionDetail(it, isGit)) }
            ?: uiText(R.string.sync_sentence_halted, reason)
        // Without exact numbers there is nothing to review yet; the action fetches them first.
        if (state.reason == SyncHaltReason.MassDeletion && state.deletion == null) return stopped
        val guidance = haltGuidance(state.reason) ?: return stopped
        return UiText.Sentences(listOf(stopped, uiText(guidance)))
    }

    private fun deletionDetail(review: DeletionReview, isGit: Boolean): UiText = uiText(
        if (isGit) R.string.sync_halt_detail_deletion_git else R.string.sync_halt_detail_deletion,
        review.deleting,
        review.total,
        review.keeps,
        review.allowedWithoutConfirmation,
    )

    @StringRes
    private fun startIssue(issue: SyncStartIssue, offersChoice: Boolean): Int = when (issue) {
        SyncStartIssue.NewerLocalState -> R.string.sync_start_newer_state
        SyncStartIssue.CheckpointUnreadable -> R.string.sync_start_checkpoint_unreadable
        SyncStartIssue.GitKeyRequired -> R.string.sync_start_git_key_required
        SyncStartIssue.GitTokenMissing -> R.string.sync_start_git_token_missing
        SyncStartIssue.GitNotConnected ->
            if (offersChoice) R.string.sync_start_git_not_connected_choice else R.string.sync_start_git_not_connected
        SyncStartIssue.GitKeyUnverified -> R.string.sync_start_git_key_unverified
        SyncStartIssue.ICloudNotLinked -> R.string.sync_start_icloud_not_linked
        SyncStartIssue.ICloudKeyRequired -> R.string.sync_start_icloud_key_required
        SyncStartIssue.ICloudKeyUnverified -> R.string.sync_start_icloud_key_unverified
        SyncStartIssue.CloudNotConnected -> R.string.sync_start_cloud_not_connected
        SyncStartIssue.CloudSignInRequired -> R.string.sync_start_cloud_sign_in
        SyncStartIssue.CloudKeyRequired -> R.string.sync_start_cloud_key_required
        SyncStartIssue.CloudSignInUnreadable -> R.string.sync_start_cloud_unreadable
        SyncStartIssue.SelectionUnreadable -> R.string.sync_start_selection_unreadable
        SyncStartIssue.Temporary -> R.string.sync_start_temporary
    }

    private fun authenticationDetail(code: SyncFailureCode, offersChoice: Boolean): UiText =
        if (code.value.startsWith(GIT_CODE_PREFIX)) {
            gitDetail(code, offersChoice)
        } else {
            uiText(
                when (code.value) {
                    ICloudFailureCode.SIGN_IN -> R.string.sync_icloud_sign_in_ended
                    ICloudFailureCode.BLOCKED -> R.string.sync_icloud_blocked
                    "sign_in_required" -> R.string.sync_auth_sign_in
                    "sign_in_expired" -> R.string.sync_auth_expired
                    else -> R.string.sync_auth_sign_in_again
                },
            )
        }

    /** What a failure code says while sync needs attention: the fragment the status sentence embeds. */
    fun attentionDetail(code: SyncFailureCode, provider: SyncProvider?, offersChoice: Boolean): UiText {
        // Git's limit is its own record size; the cloud names no number.
        if (code.value.startsWith(GIT_CODE_PREFIX) || provider is SyncProvider.Git && code.value == CODE_RECORD_TOO_LARGE) {
            return gitDetail(code, offersChoice)
        }
        val isICloud = provider == SyncProvider.ICloud
        return uiText(
            when (code.value) {
                CODE_RECORD_TOO_LARGE -> if (isICloud) R.string.sync_icloud_record_too_large else R.string.sync_attention_too_large
                "payload_too_large" -> R.string.sync_attention_too_large
                ICloudFailureCode.QUOTA_EXCEEDED -> if (isICloud) R.string.sync_icloud_quota else R.string.sync_attention_quota
                ICloudFailureCode.BLOCKED -> R.string.sync_icloud_blocked
                ICloudFailureCode.KEY_CHANGED, ICloudFailureCode.KEY_MISMATCH -> R.string.sync_icloud_key_changed
                ICloudFailureCode.UNKNOWN_RECORD -> R.string.sync_icloud_unknown_record
                ICloudFailureCode.APP_TOKEN -> R.string.sync_icloud_app_token
                ICloudFailureCode.LIBRARY_MISSING -> R.string.sync_icloud_library_missing
                "forbidden" -> R.string.sync_attention_forbidden
                CODE_INCOMPATIBLE_VERSION -> R.string.sync_attention_incompatible
                "startup_prerequisite_unavailable" -> R.string.sync_attention_prerequisite
                "cloud_key_required" -> R.string.sync_attention_cloud_key
                "sync_key_unreadable" -> R.string.sync_attention_key_unreadable
                "not_found" -> R.string.sync_attention_not_found
                "internal_error" -> R.string.sync_attention_internal
                else -> R.string.sync_attention_rejected
            },
        )
    }

    /** The detail of a failure while Git is the provider (screens-git.md §10). */
    fun gitDetail(code: SyncFailureCode, offersChoice: Boolean = false): UiText {
        val value = code.value
        return uiText(
            when (value) {
                "git_http_401", "git_http_403" -> R.string.sync_git_token_refused
                "git_credential_required" -> R.string.sync_git_token_missing
                "git_ssh_host_key_unknown" -> R.string.sync_git_host_key_unknown
                "git_ssh_host_key_changed" -> R.string.sync_git_host_key_changed
                "git_ssh_permission_denied" -> R.string.sync_git_permission_denied
                "git_repository_not_found" -> R.string.sync_git_not_found
                "git_key_required" -> R.string.sync_git_key_required
                "git_configuration_required" ->
                    if (offersChoice) R.string.sync_git_configuration_required_choice else R.string.sync_git_configuration_required
                "git_library_replaced" -> R.string.sync_git_library_replaced
                "git_repository_not_initialized" -> R.string.sync_git_not_initialized
                "git_branch_not_snippets_library" -> R.string.sync_git_foreign_branch
                "git_sync_schema_unsupported" -> R.string.sync_git_schema_unsupported
                "git_push_rejected" -> R.string.sync_git_push_rejected
                "git_response_too_large" -> R.string.sync_git_response_too_large
                "git_library_mode_changed" -> R.string.sync_git_mode_changed
                "git_push_too_large" -> R.string.sync_git_push_too_large
                "git_unsupported_ssh_algorithms", "git_unsupported_ssh_handshake" -> R.string.sync_git_ssh_algorithms
                "git_unsupported_ssh_no_git", "git_unsupported_ssh_exec" -> R.string.sync_git_ssh_no_git
                "git_unsupported_ssh_unavailable", "git_unsupported_ssh" -> R.string.sync_git_ssh_unavailable
                CODE_RECORD_TOO_LARGE -> R.string.sync_git_record_too_large
                else -> if (value.startsWith(GIT_UNSUPPORTED_PREFIX)) R.string.sync_git_not_usable else R.string.sync_git_rejected
            },
        )
    }

    @StringRes
    private fun haltReason(reason: SyncHaltReason, isGit: Boolean): Int = when (reason) {
        SyncHaltReason.MassDeletion -> R.string.sync_halt_reason_mass_deletion
        SyncHaltReason.AccountChanged -> R.string.sync_halt_reason_account_changed
        SyncHaltReason.CheckpointUnreadable -> R.string.sync_halt_reason_checkpoint
        SyncHaltReason.RemoteDataReset -> if (isGit) R.string.sync_halt_reason_remote_reset_git else R.string.sync_halt_reason_remote_reset
        SyncHaltReason.BackendRefused -> R.string.sync_halt_reason_backend_refused
        SyncHaltReason.LocalLibraryQuarantined -> R.string.sync_halt_reason_quarantined
        SyncHaltReason.LocalLibraryMissing -> R.string.sync_halt_reason_library_missing
        SyncHaltReason.VaultUnreadable -> R.string.sync_halt_reason_vault_unreadable
        SyncHaltReason.ManifestIntegrityFailed -> R.string.sync_halt_reason_integrity
        SyncHaltReason.SchemaTooNew -> R.string.sync_halt_reason_schema_too_new
    }

    @StringRes
    private fun haltGuidance(reason: SyncHaltReason): Int? = when (reason) {
        SyncHaltReason.MassDeletion -> R.string.sync_halt_guidance_mass_deletion
        SyncHaltReason.AccountChanged -> R.string.sync_halt_guidance_account_changed
        SyncHaltReason.CheckpointUnreadable -> R.string.sync_halt_guidance_checkpoint
        SyncHaltReason.RemoteDataReset -> R.string.sync_halt_guidance_remote_reset
        SyncHaltReason.BackendRefused -> R.string.sync_halt_guidance_backend_refused
        SyncHaltReason.LocalLibraryQuarantined -> R.string.sync_halt_guidance_quarantined
        SyncHaltReason.LocalLibraryMissing -> R.string.sync_halt_guidance_library_missing
        SyncHaltReason.VaultUnreadable -> R.string.sync_halt_guidance_vault_unreadable
        SyncHaltReason.ManifestIntegrityFailed -> null
        SyncHaltReason.SchemaTooNew -> R.string.sync_halt_guidance_schema_too_new
    }

    private const val GIT_CODE_PREFIX = "git_"
    private const val GIT_UNSUPPORTED_PREFIX = "git_unsupported_"
    private const val CODE_INCOMPATIBLE_VERSION = "incompatible_version"
    private const val CODE_RECORD_TOO_LARGE = "record_too_large"

    private val CODES_ANSWERED_BY_ANOTHER_ROUND = setOf("internal_error", "startup_prerequisite_unavailable")

    /** Only an update helps: a button would lead to a screen with nothing to do. */
    private val CODES_ANSWERED_BY_AN_UPDATE =
        setOf(CODE_INCOMPATIBLE_VERSION, ICloudFailureCode.UNKNOWN_RECORD, ICloudFailureCode.APP_TOKEN)
}
