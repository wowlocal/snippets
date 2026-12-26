package com.khm.snippets.android.feature.sync

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.data.LibraryCounts
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.TimeFormatter

/** What the Review screen says about one stop (screens-settings-data.md §6). */
@Immutable
data class SyncReview(
    val title: UiText,
    val heading: UiText,
    val happened: UiText,
    val explanation: UiText?,
    val onDevice: UiText,
    val code: String,
    val action: SyncRecoveryAction?,
    val confirm: UiText?,
    val isDestructive: Boolean,
)

/** The table of screens-settings-data.md §6, and screens-icloud.md §8 for a library that has gone from iCloud. */
object SyncReviewContent {
    /** Null when there is nothing to review: sync works, or is off. */
    fun of(status: SyncStatus, counts: LibraryCounts, time: TimeFormatter): SyncReview? {
        val action = status.recoveryAction
        val halt = status.state as? SyncState.Halted
        if (!status.needsAttention && action == null) return null
        return SyncReview(
            title = uiText(if (halt != null) R.string.sync_card_title_stopped else R.string.sync_card_title_attention),
            heading = uiText(heading(action, halt?.reason, status.provider)),
            happened = SyncPresentation.sentence(status, time),
            explanation = action?.let { explanation(it, status.provider, halt?.reason) },
            onDevice = UiText.Plural(R.plurals.review_on_device, counts.total, listOf(counts.total, counts.secure)),
            code = codeOf(status.state),
            action = action,
            confirm = action?.let { uiText(confirm(it)) },
            isDestructive = action == SyncRecoveryAction.ApplyRemoteDeletions,
        )
    }

    /** What [action] does. Also the supporting text of the recovery row in Settings. */
    fun explanation(action: SyncRecoveryAction, provider: SyncProvider?, reason: SyncHaltReason? = null): UiText = uiText(
        when (action) {
            SyncRecoveryAction.ApplyRemoteDeletions -> R.string.review_explain_deletions
            SyncRecoveryAction.RefreshDeletionReview -> R.string.review_explain_refresh
            SyncRecoveryAction.UseCurrentAccount -> R.string.review_explain_account
            SyncRecoveryAction.RepairCheckpoint -> R.string.review_explain_repair
            SyncRecoveryAction.RestoreCloudFromThisDevice -> R.string.review_explain_restore
            SyncRecoveryAction.ReclaimRecovery -> R.string.review_explain_take_over
            SyncRecoveryAction.RetrySync -> R.string.review_explain_try_again
            SyncRecoveryAction.CheckAgain ->
                if (isGoneFromICloud(provider, reason)) R.string.review_explain_icloud_gone else R.string.review_explain_check_again
        },
    )

    private fun heading(action: SyncRecoveryAction?, reason: SyncHaltReason?, provider: SyncProvider?): Int = when (action) {
        SyncRecoveryAction.ApplyRemoteDeletions -> R.string.review_heading_deletions
        SyncRecoveryAction.UseCurrentAccount -> R.string.review_heading_account
        SyncRecoveryAction.RestoreCloudFromThisDevice -> R.string.review_heading_restore
        SyncRecoveryAction.ReclaimRecovery -> R.string.review_heading_take_over
        SyncRecoveryAction.CheckAgain ->
            if (isGoneFromICloud(provider, reason)) R.string.review_heading_icloud_gone else SyncPresentation.recoveryTitle(action)
        SyncRecoveryAction.RefreshDeletionReview, SyncRecoveryAction.RepairCheckpoint, SyncRecoveryAction.RetrySync ->
            SyncPresentation.recoveryTitle(action)
        null -> if (reason == SyncHaltReason.SchemaTooNew) R.string.review_heading_update else R.string.sync_card_title_attention
    }

    /** The confirmation's own title, or the action's for one that needs no confirmation. */
    private fun confirm(action: SyncRecoveryAction): Int = when (action) {
        SyncRecoveryAction.ApplyRemoteDeletions -> R.string.review_confirm_deletions
        SyncRecoveryAction.UseCurrentAccount -> R.string.review_confirm_account
        SyncRecoveryAction.RestoreCloudFromThisDevice -> R.string.review_confirm_restore
        SyncRecoveryAction.ReclaimRecovery -> R.string.review_confirm_take_over
        else -> SyncPresentation.recoveryTitle(action)
    }

    private fun isGoneFromICloud(provider: SyncProvider?, reason: SyncHaltReason?): Boolean =
        provider == SyncProvider.ICloud && reason == SyncHaltReason.RemoteDataReset

    private fun codeOf(state: SyncState): String = when (state) {
        is SyncState.Halted -> state.reason.code
        is SyncState.NeedsAuthentication -> state.code.value
        is SyncState.NeedsAttention -> state.code.value
        is SyncState.CannotStart -> "cannot_start"
        is SyncState.WaitingForVault -> "waiting_for_vault"
        SyncState.Off, SyncState.Starting, SyncState.Syncing, is SyncState.Idle, is SyncState.Offline -> "none"
    }
}
