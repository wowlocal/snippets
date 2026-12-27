package com.khm.snippets.android.feature.cloud

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiPlural
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.model.ProblemSeverity
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudLibraryRole
import com.khm.snippets.core.cloud.CloudProblem

/** What the button of a problem card does. */
enum class CloudCardAction(@param:StringRes val label: Int) {
    SignIn(R.string.cloud_error_cancelled_action),
    ContinueSignIn(R.string.cloud_error_sign_in_action),
    TrySignInAgain(R.string.cloud_error_unavailable_action),
    ReviewAccount(R.string.cloud_error_scope_action),
    UseKey(R.string.cloud_signin_use_key),
    SignInForLibrary(R.string.cloud_error_mismatch_action),
    RetryCleanup(R.string.cloud_error_cleanup_action),
    ResumeSetup(R.string.cloud_error_incomplete_action),
    ChooseRecovery(R.string.cloud_error_locked_action),
    NewInvitation(R.string.cloud_error_pairing_action),
    TryRecovery(R.string.cloud_error_recovery_action),
    ChangeLibrary(R.string.cloud_action_change_library),
    SaveKit(R.string.cloud_action_save_kit),
    SaveFirstKit(R.string.cloud_action_save_kit_recommended),
    ReplaceKit(R.string.cloud_action_replace_kit),
    FinishLibrary(R.string.cloud_error_unfinished_action),
    Reset(R.string.cloud_maintenance_reset),
}

@Immutable
data class CloudCardUi(
    val code: String,
    val title: UiText,
    val message: UiText,
    val action: CloudCardAction? = null,
    val severity: ProblemSeverity = ProblemSeverity.Error,
)

/** The words for the state of the account and for what can go wrong with it (screens-cloud.md §2, §12). */
object CloudText {
    val notConfigured = CloudCardUi("cloud_not_configured", uiText(R.string.cloud_not_configured_title), uiText(R.string.cloud_not_configured_message))

    /** @param account What the card stands above: the way out depends on it. */
    fun card(failure: CloudFailureUi, account: CloudAccountState): CloudCardUi = when (val problem = failure.problem) {
        CloudFailureUi.Problem.StillSyncing ->
            CloudCardUi("still_syncing", uiText(R.string.cloud_error_still_syncing_title), uiText(R.string.cloud_error_still_syncing))
        is CloudFailureUi.Problem.OtherAccount -> CloudCardUi(
            CloudProblem.LIBRARY_UNFINISHED.code, uiText(R.string.cloud_error_mismatch_title), uiText(R.string.cloud_error_unfinished_account, problem.libraryId),
            CloudCardAction.SignIn,
        )
        is CloudFailureUi.Problem.LibraryGone ->
            CloudCardUi("library_gone", uiText(R.string.cloud_error_gone_title), uiText(R.string.cloud_error_gone, problem.libraryId))
        CloudFailureUi.Problem.AccountRefused ->
            CloudCardUi("account_refused", uiText(R.string.cloud_error_refused_account_title), uiText(R.string.cloud_error_refused_account))
        is CloudFailureUi.Problem.Account -> card(problem.problem, account, failure.origin, failure.retryAfterSeconds)
    }

    fun card(
        problem: CloudProblem,
        account: CloudAccountState,
        origin: CloudFailureUi.Origin = CloudFailureUi.Origin.Other,
        retryAfterSeconds: Int? = null,
    ): CloudCardUi {
        fun card(title: Int, message: UiText, action: CloudCardAction? = null, severity: ProblemSeverity = ProblemSeverity.Error) =
            CloudCardUi(problem.code, uiText(title), message, action, severity)

        fun card(title: Int, message: Int, action: CloudCardAction? = null, severity: ProblemSeverity = ProblemSeverity.Error) =
            card(title, uiText(message), action, severity)
        val isConnected = account.accountId != null && !account.isSignInEnded
        return when (problem) {
            CloudProblem.CANCELLED -> card(
                R.string.cloud_error_cancelled_title, R.string.cloud_error_cancelled, CloudCardAction.SignIn.takeIf { !isConnected }, ProblemSeverity.Warning,
            )
            CloudProblem.SIGN_IN_REQUIRED -> card(R.string.cloud_error_sign_in_title, R.string.cloud_error_sign_in, CloudCardAction.ContinueSignIn)
            CloudProblem.DEVICE_SIGN_IN_EXPIRED -> card(R.string.cloud_error_device_expired_title, R.string.cloud_error_device_expired)
            CloudProblem.DEVICE_SIGN_IN_REJECTED -> card(R.string.cloud_error_device_rejected_title, R.string.cloud_error_device_rejected)
            CloudProblem.DEVICE_SIGN_IN_UNAVAILABLE ->
                card(R.string.cloud_error_device_unavailable_title, R.string.cloud_error_device_unavailable, CloudCardAction.UseKey)
            CloudProblem.DEVICE_SIGN_IN_WRONG_SERVER -> card(R.string.cloud_error_device_wrong_server_title, R.string.cloud_error_device_wrong_server)
            CloudProblem.DEVICE_SIGN_IN_LIBRARY_MISSING -> card(R.string.cloud_error_device_library_title, R.string.cloud_error_device_library)
            CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED ->
                card(R.string.cloud_error_key_title, R.string.cloud_signin_error_not_accepted, CloudCardAction.UseKey)
            CloudProblem.ACCOUNT_KEY_MALFORMED ->
                card(R.string.cloud_error_key_malformed_title, R.string.cloud_signin_error_malformed, CloudCardAction.UseKey)
            CloudProblem.CLEANUP_REQUIRED -> card(R.string.cloud_error_cleanup_title, R.string.cloud_error_cleanup, CloudCardAction.RetryCleanup)
            CloudProblem.SETUP_INCOMPLETE -> card(R.string.cloud_error_incomplete_title, R.string.cloud_error_incomplete, CloudCardAction.ResumeSetup)
            CloudProblem.RESUME_ACCOUNT_MISMATCH -> card(
                R.string.cloud_error_mismatch_title,
                uiText(R.string.cloud_error_mismatch, account.library?.displayId.orEmpty()), CloudCardAction.SignInForLibrary,
            )
            CloudProblem.LIBRARY_KEY_REQUIRED ->
                card(R.string.cloud_error_locked_title, R.string.cloud_error_locked, CloudCardAction.ChooseRecovery, ProblemSeverity.Warning)
            CloudProblem.PAIRING_EXPIRED, CloudProblem.PAIRING_MISSING -> card(
                R.string.cloud_error_pairing_title, R.string.cloud_error_pairing,
                // On the device that lets others in there is no invitation to make.
                CloudCardAction.NewInvitation.takeIf { origin != CloudFailureUi.Origin.Approval },
            )
            CloudProblem.KEY_NOT_VERIFIED -> card(R.string.cloud_error_recovery_title, R.string.cloud_error_recovery, CloudCardAction.TryRecovery)
            CloudProblem.LIBRARY_SELECTION_REQUIRED ->
                card(R.string.cloud_error_choose_title, R.string.cloud_error_choose, CloudCardAction.ChangeLibrary.takeIf { isConnected })
            CloudProblem.READ_ONLY_LIBRARY ->
                card(R.string.cloud_error_read_only_title, R.string.cloud_error_read_only, CloudCardAction.ChangeLibrary.takeIf { isConnected })
            CloudProblem.KIT_NOT_SAVED ->
                if (account.kit == CloudKitStatus.REPLACEMENT_NOT_SAVED) {
                    card(R.string.cloud_error_kit_not_saved_title, R.string.cloud_error_kit_not_saved, CloudCardAction.SaveKit, ProblemSeverity.Warning)
                } else if (!hasKit(account)) {
                    card(R.string.cloud_error_no_kit_title, R.string.cloud_error_no_kit, CloudCardAction.SaveFirstKit, ProblemSeverity.Warning)
                } else {
                    card(R.string.cloud_error_first_kit_title, R.string.cloud_error_first_kit, CloudCardAction.SaveKit, ProblemSeverity.Warning)
                }
            CloudProblem.LIBRARY_UNFINISHED -> card(
                R.string.cloud_error_unfinished_title,
                uiText(R.string.cloud_error_unfinished, account.unfinishedLibraries.firstOrNull()?.displayId.orEmpty()),
                CloudCardAction.FinishLibrary, ProblemSeverity.Warning,
            )
            CloudProblem.KIT_CHANGED -> card(
                R.string.cloud_error_kit_changed_title, R.string.cloud_error_kit_changed,
                CloudCardAction.ReplaceKit.takeIf { account.library?.role == CloudLibraryRole.OWNER },
            )
            CloudProblem.KIT_UNCONFIRMED -> card(R.string.cloud_error_kit_unconfirmed_title, R.string.cloud_error_kit_unconfirmed)
            CloudProblem.SERVER_INSECURE -> card(R.string.cloud_error_insecure_title, R.string.cloud_error_insecure)
            CloudProblem.UNAVAILABLE ->
                if (isConnected) {
                    card(R.string.cloud_error_unavailable_title, R.string.cloud_error_unavailable_connected)
                } else {
                    card(R.string.cloud_error_unavailable_title, R.string.cloud_error_unavailable, CloudCardAction.TrySignInAgain)
                }
            CloudProblem.SCOPE_REVIEW_REQUIRED -> card(R.string.cloud_error_scope_title, R.string.cloud_error_scope, CloudCardAction.ReviewAccount)
            CloudProblem.RATE_LIMITED -> card(
                R.string.cloud_error_rate_limited_title,
                retryAfterSeconds?.let { uiPlural(R.plurals.cloud_signin_retry, it) } ?: uiText(R.string.cloud_signin_error_rate_limited),
                severity = ProblemSeverity.Warning,
            )
            CloudProblem.CLOCK_WRONG -> card(R.string.cloud_error_clock_title, R.string.cloud_error_clock)
            CloudProblem.CREDENTIALS_UNREADABLE -> card(R.string.cloud_error_unreadable_title, R.string.cloud_error_unreadable, CloudCardAction.Reset)
            CloudProblem.KIT_CHECK_MISMATCH, CloudProblem.OWNER_NOT_CONFIRMED, CloudProblem.INVALID_ANSWER, CloudProblem.REFUSED,
            CloudProblem.STORAGE_UNAVAILABLE,
            -> card(
                if (origin == CloudFailureUi.Origin.Approval) R.string.cloud_approve_failed else R.string.cloud_error_other_title,
                R.string.cloud_error_other,
            )
        }
    }

    /** What is said in the sign-in form itself (§3.2). */
    @StringRes
    fun signInProblem(problem: CloudProblem): Int = when (problem) {
        CloudProblem.ACCOUNT_KEY_MALFORMED -> R.string.cloud_signin_error_malformed
        CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED -> R.string.cloud_signin_error_not_accepted
        CloudProblem.RATE_LIMITED -> R.string.cloud_signin_error_rate_limited
        CloudProblem.UNAVAILABLE -> R.string.cloud_signin_error_unreachable
        else -> R.string.cloud_signin_error_server
    }

    @StringRes
    fun requestEnd(end: CloudRequestEnd): Int = when (end) {
        CloudRequestEnd.Expired -> R.string.cloud_device_expired
        CloudRequestEnd.Rejected -> R.string.cloud_device_rejected
        CloudRequestEnd.Unsupported -> R.string.cloud_device_unsupported
        CloudRequestEnd.Failed -> R.string.cloud_signin_error_unreachable
    }

    /** Whether this device has made or checked a kit. One that was let in with the key alone has none. */
    fun hasKit(account: CloudAccountState): Boolean = account.hasUnsavedKit || account.kit != CloudKitStatus.NOT_SAVED

    /** What is lost by leaving, for [CloudOverlay.DisconnectAnyway]. */
    @StringRes
    fun loss(reason: CloudProblem, hasKit: Boolean): Int = when (reason) {
        CloudProblem.LIBRARY_UNFINISHED -> R.string.cloud_disconnect_anyway_unfinished
        CloudProblem.KIT_CHANGED -> R.string.cloud_disconnect_anyway_changed
        CloudProblem.KIT_UNCONFIRMED -> R.string.cloud_disconnect_anyway_refused_kit
        CloudProblem.KIT_NOT_SAVED -> if (hasKit) R.string.cloud_disconnect_anyway_kit else R.string.cloud_disconnect_anyway_no_kit
        else -> R.string.cloud_disconnect_anyway_ended
    }

    @StringRes
    fun kit(status: CloudKitStatus): Int = when (status) {
        CloudKitStatus.VERIFIED -> R.string.cloud_kit_verified
        CloudKitStatus.REPLACED -> R.string.cloud_kit_replaced
        CloudKitStatus.UNCONFIRMED -> R.string.cloud_kit_unconfirmed
        CloudKitStatus.NOT_SAVED -> R.string.cloud_kit_not_saved
        CloudKitStatus.REPLACEMENT_NOT_SAVED -> R.string.cloud_kit_replacement_not_saved
    }

    @StringRes
    fun role(role: CloudLibraryRole): Int = when (role) {
        CloudLibraryRole.OWNER -> R.string.cloud_role_owner
        CloudLibraryRole.WRITER -> R.string.cloud_role_writer
        CloudLibraryRole.READER -> R.string.cloud_role_reader
    }
}
