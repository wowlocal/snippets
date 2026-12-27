package com.khm.snippets.android.feature.icloud

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.ProblemSeverity
import com.khm.snippets.core.icloud.ICloudFailureCode

/** What a button of a problem card does. */
enum class ICloudCardAction(@param:StringRes val label: Int) {
    SignIn(R.string.git_action_try_again),
    TryAgain(R.string.git_action_try_again),
    CheckAgain(R.string.git_action_check_again),
    SignInOther(R.string.icloud_action_sign_in_other),
    SignInAgain(R.string.icloud_sign_in_again),
    UseGit(R.string.icloud_use_git),
    EnterCode(R.string.icloud_action_enter_code),
    OpenBackup(R.string.icloud_action_open_backup),
    Relink(R.string.icloud_relink),
    SyncNow(R.string.sync_action_sync_now),
    UnlinkAgain(R.string.git_action_try_again),
    Reset(R.string.icloud_action_reset),
    GetBrowser(R.string.icloud_action_get_browser),
}

@Immutable
data class ICloudCardUi(
    val code: String,
    val title: UiText,
    val message: UiText,
    val severity: ProblemSeverity = ProblemSeverity.Error,
    val actions: List<ICloudCardAction> = emptyList(),
)

/** The words for what can go wrong with iCloud (screens-icloud.md §4, §5, §8). */
object ICloudText {
    /** What is wrong with a link code, for its field. */
    fun codeProblem(error: ICloudError): UiText = uiText(
        when (error) {
            ICloudError.CodeInvalid -> R.string.icloud_code_invalid
            ICloudError.CodeMissing -> R.string.icloud_code_missing
            ICloudError.CodeExpired -> R.string.icloud_code_expired
            ICloudError.CodeTooNew -> R.string.icloud_code_too_new
            ICloudError.CodeOtherAccount -> R.string.icloud_code_other_account
            ICloudError.ScannedSomethingElse -> R.string.icloud_scan_something_else
            ICloudError.ScannerDownloading -> R.string.icloud_scan_downloading
            ICloudError.ScannerUnavailable -> R.string.icloud_scan_unavailable
            else -> R.string.icloud_code_incorrect
        },
    )

    /** @param syncedWith The provider this device's secure snippets sync with, for `different_vault`. */
    fun card(error: ICloudError, syncedWith: SyncProvider?): ICloudCardUi {
        fun card(title: Int, message: UiText, vararg actions: ICloudCardAction, severity: ProblemSeverity = ProblemSeverity.Error) =
            ICloudCardUi(error.code, uiText(title), message, severity, actions.toList())
        return when (error) {
            ICloudError.SignInIncomplete -> card(
                R.string.icloud_error_incomplete_title,
                UiText.Lines(
                    listOf(
                        uiText(R.string.icloud_error_incomplete), uiText(R.string.icloud_error_incomplete_adp),
                        uiText(R.string.icloud_error_incomplete_web), uiText(R.string.icloud_error_incomplete_managed),
                    ),
                ),
                ICloudCardAction.SignIn, ICloudCardAction.UseGit, severity = ProblemSeverity.Warning,
            )
            ICloudError.NoBrowser -> card(
                R.string.icloud_error_no_browser_title, uiText(R.string.icloud_error_no_browser),
                ICloudCardAction.GetBrowser, ICloudCardAction.UseGit,
            )
            ICloudError.LibraryMissing -> card(
                R.string.icloud_error_library_title, uiText(R.string.icloud_error_library),
                ICloudCardAction.CheckAgain, ICloudCardAction.SignInOther, ICloudCardAction.UseGit,
            )
            ICloudError.KeyMismatch ->
                card(R.string.icloud_error_mismatch_title, uiText(R.string.icloud_error_mismatch), ICloudCardAction.EnterCode)
            is ICloudError.DifferentVault -> card(
                R.string.icloud_error_vault_title,
                UiText.Plural(R.plurals.icloud_error_vault, error.secureCount, listOf(error.secureCount, SyncPresentation.providerName(syncedWith))),
                ICloudCardAction.OpenBackup,
            )
            is ICloudError.VaultSetupRequired -> card(
                R.string.icloud_error_vault_setup_title, UiText.Plural(R.plurals.icloud_error_vault_setup, error.secureCount),
                ICloudCardAction.EnterCode,
            )
            ICloudError.Offline -> card(
                R.string.icloud_error_offline_title, uiText(R.string.icloud_error_offline), ICloudCardAction.TryAgain,
                severity = ProblemSeverity.Warning,
            )
            ICloudError.AppToken -> card(R.string.icloud_error_app_title, uiText(R.string.icloud_error_app))
            ICloudError.SignInRequired -> card(
                R.string.icloud_runtime_title_sign_in, sentence(R.string.sync_icloud_sign_in_ended), ICloudCardAction.SignInAgain,
                severity = ProblemSeverity.Warning,
            )
            ICloudError.Blocked ->
                card(R.string.icloud_runtime_title_blocked, sentence(R.string.sync_icloud_blocked), ICloudCardAction.UseGit)
            ICloudError.OtherAccount -> card(
                R.string.icloud_error_other_account_title, uiText(R.string.icloud_error_other_account), ICloudCardAction.SignInAgain,
            )
            ICloudError.SaveFailed ->
                card(R.string.icloud_error_save_title, uiText(R.string.icloud_error_save), ICloudCardAction.EnterCode)
            ICloudError.StillSyncing -> card(
                R.string.icloud_error_still_syncing_title, uiText(R.string.icloud_error_still_syncing), ICloudCardAction.UnlinkAgain,
            )
            ICloudError.UnlinkFailed ->
                card(R.string.icloud_error_unlink_title, uiText(R.string.icloud_error_unlink), ICloudCardAction.UnlinkAgain)
            // Answered at the code's field, with a question, or with silence.
            ICloudError.CodeInvalid, ICloudError.CodeIncorrect, ICloudError.CodeMissing, ICloudError.CodeExpired, ICloudError.CodeTooNew,
            ICloudError.CodeOtherAccount, ICloudError.ScannedSomethingElse, ICloudError.ScannerDownloading, ICloudError.ScannerUnavailable,
            is ICloudError.VaultMoveRequired, ICloudError.Cancelled,
            -> card(R.string.icloud_error_save_title, codeProblem(error), ICloudCardAction.EnterCode)
        }
    }

    /** For what an earlier link has left here ([com.khm.snippets.android.data.ICloudState.NotLinked.needsReset]). */
    fun resetCard() = ICloudCardUi(
        "reset_required", uiText(R.string.icloud_error_reset_title), uiText(R.string.icloud_error_reset), ProblemSeverity.Warning,
        listOf(ICloudCardAction.Reset),
    )

    /** The card for what stopped sync with iCloud (§8, runtime codes); null for what has none. */
    fun runtimeCard(code: SyncFailureCode, offersChoice: Boolean): ICloudCardUi {
        val detail = uiText(
            R.string.icloud_runtime_sentence,
            if (code.value == ICloudFailureCode.SIGN_IN) {
                uiText(R.string.sync_icloud_sign_in_ended)
            } else {
                SyncPresentation.attentionDetail(code, SyncProvider.ICloud, offersChoice)
            },
        )
        fun card(title: Int, vararg actions: ICloudCardAction, severity: ProblemSeverity = ProblemSeverity.Error) =
            ICloudCardUi(code.value, uiText(title), detail, severity, actions.toList())
        return when (code.value) {
            ICloudFailureCode.SIGN_IN ->
                card(R.string.icloud_runtime_title_sign_in, ICloudCardAction.SignInAgain, severity = ProblemSeverity.Warning)
            ICloudFailureCode.BLOCKED -> card(R.string.icloud_runtime_title_blocked, ICloudCardAction.UseGit)
            ICloudFailureCode.KEY_CHANGED, ICloudFailureCode.KEY_MISMATCH -> card(R.string.icloud_runtime_title_key, ICloudCardAction.Relink)
            ICloudFailureCode.UNKNOWN_RECORD -> card(R.string.icloud_runtime_title_record)
            ICloudFailureCode.APP_TOKEN -> card(R.string.icloud_error_app_title)
            ICloudFailureCode.QUOTA_EXCEEDED -> card(R.string.icloud_runtime_title_quota, ICloudCardAction.SyncNow)
            ICloudFailureCode.RECORD_TOO_LARGE -> card(R.string.git_runtime_title_record_too_large)
            ICloudFailureCode.LIBRARY_MISSING -> card(R.string.icloud_error_library_title, ICloudCardAction.UseGit)
            else -> card(R.string.git_runtime_title_rejected, ICloudCardAction.SyncNow)
        }
    }

    private fun sentence(detail: Int): UiText = uiText(R.string.icloud_runtime_sentence, uiText(detail))
}
