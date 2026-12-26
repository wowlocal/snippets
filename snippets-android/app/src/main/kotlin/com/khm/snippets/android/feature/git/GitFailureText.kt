package com.khm.snippets.android.feature.git

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.data.SyncFailureCode
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.ProblemSeverity
import com.khm.snippets.core.git.GitHostGuide
import com.khm.snippets.core.git.GitSetupFailure
import com.khm.snippets.core.git.GitSshHost

/** The fields of the connection form. */
enum class GitField { Repository, Branch, Username, Token }

/** What a button of a problem card does. */
enum class GitCardAction(@param:StringRes val label: Int) {
    TryAgain(R.string.git_action_try_again),
    EnterToken(R.string.git_action_enter_token),
    OpenTokenPage(R.string.git_token_link),
    EditAddress(R.string.git_action_edit_address),
    ConnectAgain(R.string.git_connect),
    CheckAgain(R.string.git_action_check_again),
    EnterRecoveryCode(R.string.git_action_enter_code),
    Reconnect(R.string.git_row_reconnect),
    OpenSyncSettings(R.string.sync_action_open_settings),
    SyncNow(R.string.sync_action_sync_now),
    ReviewHostKey(R.string.git_action_review_host_key),
    CopyPublicKey(R.string.git_ssh_copy),
    OpenDeployKeyPage(R.string.git_ssh_deploy_link),
    OpenSecureSnippets(R.string.secure_panel_open_secure),
    SetUpSecureSnippets(R.string.git_row_secure_setup),
    SwitchAndSync(R.string.dialog_switch_confirm),
    ChangeConnection(R.string.git_row_change),
    ChangeAddress(R.string.git_row_change_address),
    NewRecoveryCode(R.string.git_row_new_code),
    OpenSecuritySettings(R.string.secure_panel_open_settings),
}

/** One problem card, not resolved yet. */
@Immutable
data class GitCardUi(
    val code: String,
    val title: UiText,
    val message: UiText,
    val severity: ProblemSeverity = ProblemSeverity.Error,
    val actions: List<GitCardAction> = emptyList(),
)

/** Where a failure is shown. */
sealed interface GitFailurePlace {
    data class Field(val field: GitField, val message: UiText) : GitFailurePlace

    /** @param marksToken The token field is marked too: it holds what was refused. */
    data class Card(val card: GitCardUi, val marksToken: Boolean = false) : GitFailurePlace
}

/**
 * The words for everything that can go wrong with a Git library (screens-git.md §9, §10). Every
 * [GitSetupFailure] has its sentence here; the compiler and `GitFailureTextTest` see to that.
 */
object GitFailureText {

    /** @param hasOtherProviders The build offers more than Git: "turn off sync" becomes "switch sync". */
    fun message(failure: GitSetupFailure, hasOtherProviders: Boolean = false): UiText = when (failure) {
        is GitSetupFailure.InvalidUrl -> uiText(R.string.git_error_invalid_url)
        is GitSetupFailure.InvalidBranch -> uiText(R.string.git_error_invalid_branch)
        is GitSetupFailure.InvalidUsername -> uiText(R.string.git_error_invalid_username)
        is GitSetupFailure.MissingToken -> uiText(R.string.git_error_missing_token)
        is GitSetupFailure.Authentication -> uiText(R.string.git_error_authentication)
        is GitSetupFailure.RepositoryNotFound -> uiText(R.string.git_error_repository_not_found)
        is GitSetupFailure.UnsupportedServer -> uiText(R.string.git_error_unsupported_server)
        is GitSetupFailure.Unreachable -> uiText(R.string.git_error_unreachable)
        is GitSetupFailure.RateLimited -> uiText(R.string.git_error_rate_limited)
        is GitSetupFailure.PushRejected -> uiText(R.string.git_error_push_rejected)
        is GitSetupFailure.Refused -> uiText(R.string.git_error_refused)
        is GitSetupFailure.PushTooLarge -> uiText(R.string.git_error_push_too_large)
        is GitSetupFailure.ForeignBranch -> uiText(R.string.git_foreign_branch_message)
        is GitSetupFailure.PublicRepository -> uiText(R.string.git_public_message)
        is GitSetupFailure.VisibilityUnknown -> uiText(R.string.git_visibility_unknown_message)
        is GitSetupFailure.NotALibrary -> uiText(R.string.git_error_not_a_library)
        is GitSetupFailure.LibraryExists -> uiText(R.string.git_error_library_exists)
        is GitSetupFailure.LibraryChanged -> uiText(R.string.git_error_library_changed)
        is GitSetupFailure.RecoveryCodeRequired -> uiText(R.string.git_error_recovery_code_required)
        is GitSetupFailure.InvalidRecoveryCode -> uiText(R.string.git_error_invalid_recovery_code)
        is GitSetupFailure.IncorrectRecoveryCode -> uiText(R.string.git_error_incorrect_recovery_code)
        is GitSetupFailure.RecoveryUnavailable -> uiText(R.string.git_error_recovery_unavailable)
        is GitSetupFailure.KeyUnavailable -> uiText(R.string.git_error_key_unavailable)
        is GitSetupFailure.NotConfigured -> uiText(R.string.git_error_not_configured)
        is GitSetupFailure.CreatedButNotSaved -> uiText(R.string.git_error_created_but_not_saved)
        is GitSetupFailure.CreationUncertain -> uiText(R.string.git_error_creation_uncertain)
        is GitSetupFailure.OtherLibraryActive -> uiText(
            if (hasOtherProviders) R.string.git_error_other_library_active_switch else R.string.git_error_other_library_active,
            failure.location,
        )
        is GitSetupFailure.Busy -> uiText(R.string.git_error_busy)
        is GitSetupFailure.SwitchInProgress -> uiText(R.string.git_error_switch_in_progress)
        is GitSetupFailure.SaveFailed -> uiText(R.string.git_error_save_failed)
        is GitSetupFailure.RemoveWhileActive ->
            uiText(if (hasOtherProviders) R.string.git_error_remove_while_active_switch else R.string.git_error_remove_while_active)
        is GitSetupFailure.SshHostKeyUnknown -> uiText(R.string.git_error_ssh_host_key_unknown, host(failure.host))
        is GitSetupFailure.SshHostKeyChanged -> uiText(R.string.git_error_ssh_host_key_changed, host(failure.host))
        is GitSetupFailure.SshPermissionDenied -> uiText(R.string.git_error_ssh_permission_denied, host(failure.host))
        is GitSetupFailure.SshIncompatible -> uiText(R.string.git_error_ssh_incompatible, host(failure.host))
        is GitSetupFailure.SshNoGit -> uiText(R.string.git_error_ssh_no_git, host(failure.host))
        is GitSetupFailure.SshUnavailable -> uiText(R.string.git_error_ssh_unavailable)
        is GitSetupFailure.DifferentVault ->
            if (failure.secureCount > 0) {
                UiText.Plural(R.plurals.git_error_different_vault, failure.secureCount)
            } else {
                uiText(R.string.git_error_different_vault_none)
            }
        is GitSetupFailure.VaultKeyUnavailable -> uiText(R.string.git_error_vault_key_unavailable)
        is GitSetupFailure.VaultAuthentication -> uiText(R.string.git_error_vault_authentication)
        is GitSetupFailure.VaultUnavailable -> uiText(R.string.git_error_vault_unavailable)
        is GitSetupFailure.LocalVaultUnreadable -> uiText(R.string.git_error_local_vault_unreadable)
        is GitSetupFailure.IncorrectVaultRecoveryCode -> uiText(R.string.git_error_incorrect_vault_recovery_code)
        is GitSetupFailure.VaultHeldElsewhere -> uiText(R.string.git_error_vault_held_elsewhere)
        is GitSetupFailure.SyncBeforeSecureSetup -> uiText(R.string.git_error_sync_before_secure_setup)
        is GitSetupFailure.SyncBeforeRotation -> uiText(R.string.git_error_sync_before_rotation)
        is GitSetupFailure.HeldRecords -> UiText.Plural(R.plurals.git_error_held_records, failure.records.size)
        is GitSetupFailure.PendingSecureConflicts -> uiText(R.string.git_error_pending_secure_conflicts)
        is GitSetupFailure.RotatedButNotSaved -> uiText(R.string.git_error_rotated_but_not_saved)
        is GitSetupFailure.RotationUncertain -> uiText(R.string.git_error_rotation_uncertain)
    }

    /** Where and how the screen shows [problem]. */
    fun place(problem: GitProblem, hasOtherProviders: Boolean = false): GitFailurePlace {
        val failure = problem.failure
        if (problem.needsScreenLock) {
            val actions = listOf(GitCardAction.OpenSecuritySettings, GitCardAction.TryAgain)
            return GitFailurePlace.Card(
                GitCardUi(failure.code, uiText(R.string.dialog_screen_lock_title), uiText(R.string.dialog_screen_lock_message), actions = actions),
            )
        }
        val message = message(failure, hasOtherProviders)
        fun card(title: Int?, vararg actions: GitCardAction, severity: ProblemSeverity = ProblemSeverity.Error, marksToken: Boolean = false) =
            GitFailurePlace.Card(
                GitCardUi(failure.code, uiText(title ?: problem.operation.failureTitle), message, severity, actions.toList()), marksToken,
            )

        fun warning(title: Int, vararg actions: GitCardAction) = card(title, *actions, severity = ProblemSeverity.Warning)
        return when (failure) {
            is GitSetupFailure.InvalidUrl -> GitFailurePlace.Field(GitField.Repository, message)
            is GitSetupFailure.InvalidBranch -> GitFailurePlace.Field(GitField.Branch, message)
            is GitSetupFailure.InvalidUsername -> GitFailurePlace.Field(GitField.Username, message)
            is GitSetupFailure.MissingToken -> GitFailurePlace.Field(GitField.Token, message)
            is GitSetupFailure.Authentication ->
                card(R.string.git_error_title_authentication, GitCardAction.EnterToken, GitCardAction.OpenTokenPage, marksToken = true)
            is GitSetupFailure.RepositoryNotFound -> card(R.string.git_error_title_repository_not_found, GitCardAction.EditAddress)
            is GitSetupFailure.UnsupportedServer -> card(R.string.git_error_title_unsupported_server, GitCardAction.EditAddress)
            is GitSetupFailure.Unreachable -> warning(R.string.git_error_title_unreachable, GitCardAction.TryAgain)
            is GitSetupFailure.RateLimited -> warning(R.string.git_error_title_rate_limited, GitCardAction.TryAgain)
            is GitSetupFailure.PushRejected -> card(R.string.git_error_title_push_rejected, GitCardAction.TryAgain)
            is GitSetupFailure.Refused -> card(R.string.git_error_title_refused, GitCardAction.TryAgain)
            is GitSetupFailure.PushTooLarge -> card(R.string.git_error_title_push_too_large, GitCardAction.TryAgain)
            // Questions of the connect sequence. They get here only when it has asked three times.
            is GitSetupFailure.ForeignBranch -> card(R.string.git_foreign_branch_title, GitCardAction.EditAddress)
            is GitSetupFailure.PublicRepository -> card(R.string.git_public_title, GitCardAction.EditAddress)
            is GitSetupFailure.VisibilityUnknown -> card(R.string.git_visibility_unknown_title, GitCardAction.TryAgain)
            is GitSetupFailure.NotALibrary -> card(R.string.git_error_title_not_a_library, GitCardAction.EditAddress)
            is GitSetupFailure.LibraryExists -> warning(R.string.git_error_title_library_exists, GitCardAction.ConnectAgain)
            is GitSetupFailure.LibraryChanged -> warning(R.string.git_error_title_library_changed, GitCardAction.CheckAgain)
            is GitSetupFailure.RecoveryCodeRequired ->
                warning(R.string.git_error_title_recovery_code_required, GitCardAction.EnterRecoveryCode)
            // Shown at the field of the code screen, which stays open for them.
            is GitSetupFailure.InvalidRecoveryCode, is GitSetupFailure.IncorrectRecoveryCode, is GitSetupFailure.IncorrectVaultRecoveryCode ->
                card(null, GitCardAction.EnterRecoveryCode)
            is GitSetupFailure.RecoveryUnavailable -> card(R.string.git_error_title_recovery_unavailable)
            is GitSetupFailure.KeyUnavailable -> card(R.string.git_error_title_key_unavailable, GitCardAction.Reconnect)
            is GitSetupFailure.NotConfigured -> card(R.string.git_error_title_not_configured)
            is GitSetupFailure.CreatedButNotSaved -> card(R.string.git_error_title_created_but_not_saved, GitCardAction.ConnectAgain)
            is GitSetupFailure.CreationUncertain -> card(R.string.git_error_title_creation_uncertain, GitCardAction.ConnectAgain)
            is GitSetupFailure.OtherLibraryActive -> card(R.string.git_error_title_other_library_active, GitCardAction.OpenSyncSettings)
            is GitSetupFailure.Busy -> warning(R.string.git_error_title_busy, GitCardAction.TryAgain)
            is GitSetupFailure.SwitchInProgress -> warning(R.string.git_error_title_switch_in_progress, GitCardAction.SyncNow)
            is GitSetupFailure.SaveFailed -> card(R.string.git_error_title_save_failed, GitCardAction.TryAgain)
            is GitSetupFailure.RemoveWhileActive -> card(R.string.git_error_title_remove_while_active, GitCardAction.OpenSyncSettings)
            is GitSetupFailure.SshHostKeyUnknown -> warning(R.string.git_error_title_ssh_host_key_unknown, GitCardAction.ReviewHostKey)
            is GitSetupFailure.SshHostKeyChanged -> card(R.string.git_host_key_changed_title, GitCardAction.ReviewHostKey)
            is GitSetupFailure.SshPermissionDenied ->
                card(R.string.git_error_title_ssh_permission_denied, GitCardAction.CopyPublicKey, GitCardAction.OpenDeployKeyPage)
            is GitSetupFailure.SshIncompatible -> card(R.string.git_error_title_ssh_incompatible, GitCardAction.EditAddress)
            is GitSetupFailure.SshNoGit -> card(R.string.git_error_title_ssh_no_git, GitCardAction.EditAddress)
            is GitSetupFailure.SshUnavailable -> card(R.string.git_error_title_ssh_unavailable, GitCardAction.EditAddress)
            is GitSetupFailure.DifferentVault -> card(R.string.git_error_title_different_vault, GitCardAction.OpenSecureSnippets)
            is GitSetupFailure.VaultKeyUnavailable -> card(R.string.git_error_title_vault_key_unavailable, GitCardAction.SetUpSecureSnippets)
            is GitSetupFailure.VaultAuthentication -> warning(R.string.git_error_title_vault_authentication, GitCardAction.TryAgain)
            is GitSetupFailure.VaultUnavailable -> card(R.string.git_error_title_vault_unavailable)
            is GitSetupFailure.LocalVaultUnreadable -> card(R.string.git_error_title_local_vault_unreadable, GitCardAction.OpenSecureSnippets)
            is GitSetupFailure.VaultHeldElsewhere -> card(R.string.git_error_title_vault_held_elsewhere)
            is GitSetupFailure.SyncBeforeSecureSetup ->
                warning(R.string.git_error_title_sync_before_secure_setup, GitCardAction.SwitchAndSync)
            is GitSetupFailure.SyncBeforeRotation -> warning(R.string.git_error_title_sync_before_rotation, GitCardAction.SyncNow)
            is GitSetupFailure.HeldRecords -> warning(R.string.git_error_title_held_records, GitCardAction.OpenSyncSettings)
            is GitSetupFailure.PendingSecureConflicts -> warning(R.string.git_error_title_pending_secure_conflicts, GitCardAction.SyncNow)
            is GitSetupFailure.RotatedButNotSaved -> card(R.string.git_error_title_rotated_but_not_saved, GitCardAction.Reconnect)
            is GitSetupFailure.RotationUncertain -> card(R.string.git_error_title_rotation_uncertain, GitCardAction.SyncNow)
        }
    }

    /** The card for a code that was made and never seen (screens-git.md §7). */
    fun codeNotShown() = GitCardUi(
        "code_not_shown", uiText(R.string.git_code_not_shown_title), uiText(R.string.git_code_not_shown_message),
        actions = listOf(GitCardAction.NewRecoveryCode),
    )

    /** The card on the empty form of a device whose connection can no longer be read. */
    fun connectionLost() = GitCardUi(
        "connection_lost", uiText(R.string.git_connection_lost_title), uiText(R.string.git_connection_lost_message),
        severity = ProblemSeverity.Warning,
    )

    /**
     * The card for what stopped sync with this library (screens-git.md §10): the same detail as in
     * the status sentence, as a sentence of its own.
     */
    fun runtimeCard(code: SyncFailureCode, usesSsh: Boolean, hasOtherProviders: Boolean = false): GitCardUi {
        val change = if (usesSsh) GitCardAction.ChangeAddress else GitCardAction.ChangeConnection
        fun card(title: Int, vararg actions: GitCardAction) = GitCardUi(
            code.value, uiText(title),
            uiText(R.string.git_runtime_sentence, SyncPresentation.gitDetail(code, hasOtherProviders)),
            ProblemSeverity.Error, actions.toList(),
        )
        return when (val value = code.value) {
            "git_http_401", "git_http_403" -> card(R.string.git_error_title_authentication, change)
            "git_credential_required" -> card(R.string.git_runtime_title_token_missing, change)
            "git_ssh_host_key_unknown" -> card(R.string.git_runtime_title_host_not_trusted, GitCardAction.Reconnect)
            "git_ssh_host_key_changed" -> card(R.string.git_host_key_changed_title, GitCardAction.Reconnect)
            "git_ssh_permission_denied" -> card(R.string.git_error_title_ssh_permission_denied, GitCardAction.ChangeAddress)
            "git_repository_not_found" -> card(R.string.git_error_title_repository_not_found, change)
            "git_key_required" -> card(R.string.git_error_title_recovery_code_required, GitCardAction.Reconnect)
            "git_configuration_required" -> card(R.string.git_error_title_not_configured)
            "git_library_replaced" -> card(R.string.git_runtime_title_replaced, GitCardAction.Reconnect)
            "git_repository_not_initialized" -> card(R.string.git_runtime_title_no_library, GitCardAction.Reconnect)
            "git_branch_not_snippets_library" -> card(R.string.git_runtime_title_not_a_library, change)
            "git_sync_schema_unsupported" -> card(R.string.git_runtime_title_update)
            "git_push_rejected" -> card(R.string.git_runtime_title_push_rejected, GitCardAction.SyncNow)
            "git_response_too_large" -> card(R.string.git_runtime_title_repository_too_large)
            "git_library_mode_changed" -> card(R.string.git_runtime_title_mode_changed, GitCardAction.Reconnect)
            "git_push_too_large" -> card(R.string.git_error_title_push_too_large, GitCardAction.SyncNow)
            "git_unsupported_ssh_algorithms", "git_unsupported_ssh_handshake" ->
                card(R.string.git_error_title_ssh_incompatible, GitCardAction.ChangeAddress)
            "git_unsupported_ssh_no_git", "git_unsupported_ssh_exec" -> card(R.string.git_error_title_ssh_no_git, GitCardAction.ChangeAddress)
            "git_unsupported_ssh_unavailable", "git_unsupported_ssh" ->
                card(R.string.git_error_title_ssh_unavailable, GitCardAction.ChangeAddress)
            "record_too_large" -> card(R.string.git_runtime_title_record_too_large)
            else ->
                if (value.startsWith("git_unsupported_")) {
                    card(R.string.git_error_title_unsupported_server, change)
                } else {
                    card(R.string.git_runtime_title_rejected, GitCardAction.SyncNow)
                }
        }
    }

    /** `Use a fine-grained token …` for the host of [address]. */
    @StringRes
    fun tokenHelp(address: String): Int = when (GitHostGuide.host(address)) {
        GitHostGuide.Host.GITHUB -> R.string.git_token_help_github
        GitHostGuide.Host.GITLAB -> R.string.git_token_help_gitlab
        GitHostGuide.Host.OTHER -> R.string.git_token_help_other
    }

    private fun host(host: GitSshHost?): Any = host?.label ?: uiText(R.string.git_host_unnamed)
}
