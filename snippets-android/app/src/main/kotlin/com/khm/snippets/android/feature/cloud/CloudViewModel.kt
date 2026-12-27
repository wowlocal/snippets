package com.khm.snippets.android.feature.cloud

import androidx.annotation.StringRes
import androidx.compose.runtime.Immutable
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncStartIssue
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiPlural
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.ShareSheet
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.core.cloud.CloudAccountOperations
import com.khm.snippets.core.cloud.CloudAccountState
import com.khm.snippets.core.cloud.CloudKit
import com.khm.snippets.core.cloud.CloudKitStatus
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudStage
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The rows under `Account Actions`, in their order (screens-cloud.md §2.3). [key] is part of the test tag. */
enum class CloudAction(val key: String, @param:StringRes val label: Int) {
    SignIn("sign-in", R.string.cloud_action_sign_in),
    ResumeSetup("resume-setup", R.string.cloud_action_resume_setup),
    RetryVerification("retry-verification", R.string.cloud_action_retry_verification),
    ReturnToApproval("return-to-approval", R.string.cloud_action_return_to_approval),
    SaveKit("save-kit", R.string.cloud_action_save_kit),
    ContinueSetup("continue-setup", R.string.cloud_action_continue_setup),
    SaveKitRecommended("save-kit-recommended", R.string.cloud_action_save_kit_recommended),
    UseCloud("use-cloud", R.string.cloud_action_use_cloud),
    SyncNow("sync-now", R.string.cloud_action_sync_now),
    ScanInvitation("scan-invitation", R.string.cloud_action_scan_invitation),
    PasteInvitation("paste-invitation", R.string.cloud_action_paste_invitation),
    ReplaceKit("replace-kit", R.string.cloud_action_replace_kit),
    ShowAccountKey("show-account-key", R.string.cloud_action_show_account_key),
    ChangeAccount("change-account", R.string.cloud_action_change_account),
    ChangeLibrary("change-library", R.string.cloud_action_change_library),
    Disconnect("disconnect", R.string.cloud_action_disconnect),
}

/** Where setup stands. @param headline Only around the first sync (§2.1). */
@Immutable
data class CloudStageUi(val text: UiText, val headline: UiText? = null)

@Immutable
data class CloudRowUi(val title: UiText, val detail: UiText)

@Immutable
data class CloudUiState(
    val stage: CloudStageUi,
    val account: CloudRowUi,
    val library: CloudRowUi?,
    val storage: UiText,
    val sync: CloudRowUi,
    val onDevice: UiText,
    val access: UiText?,
    val kit: UiText?,
    /** This account has a key that the user has never said to have saved. */
    val isAccountKeyUnsaved: Boolean,
    /** Else there is only typing and pasting. */
    val canScan: Boolean,
    val actions: List<CloudAction>,
    val isSyncing: Boolean,
    val card: CloudCardUi?,
    /** For the overlay, whose own button is the way out. */
    val overlayCard: CloudCardUi?,
    val flow: CloudFlowState,
)

/** CLOUD (screens-cloud.md §2), a view of the account and of [CloudFlow]. */
class CloudViewModel(
    savedState: SavedStateHandle,
    account: CloudAccountOperations,
    private val flow: CloudFlow,
    private val sync: SyncController,
    library: LibraryRepository,
    private val time: TimeFormatter,
    private val clipboard: ClipboardService,
    private val share: ShareSheet,
) : ViewModel() {
    val notices: Flow<CloudNotice> = flow.notices
    val epochSeconds: () -> Long get() = flow.epochSeconds

    val uiState: StateFlow<CloudUiState> = combine(account.state, flow.state, sync.status, library.snapshot) { state, now, status, snapshot ->
        state(state, now, status, snapshot.counts.total)
    }.stateIn(
        viewModelScope, SharingStarted.Eagerly,
        state(account.state.value, flow.state.value, sync.status.value, library.snapshot.value.counts.total),
    )

    init {
        if (savedState.get<Boolean>(KEY_OPENED) != true) flow.onScreenOpened()
        savedState[KEY_OPENED] = true
    }

    override fun onCleared() = flow.onScreenLeft()

    fun onAction(action: CloudAction) = when (action) {
        CloudAction.SignIn -> flow.signIn()
        CloudAction.ResumeSetup -> flow.resumeSetup()
        CloudAction.RetryVerification -> flow.retryVerification()
        CloudAction.ReturnToApproval -> flow.returnToApproval()
        CloudAction.SaveKit -> flow.showKit()
        CloudAction.ContinueSetup -> flow.unlock()
        CloudAction.SaveKitRecommended, CloudAction.ReplaceKit -> flow.replaceKit()
        CloudAction.UseCloud -> flow.useForSync()
        CloudAction.SyncNow -> onSyncNow()
        CloudAction.ScanInvitation -> flow.scanInvitation()
        CloudAction.PasteInvitation -> flow.pasteInvitation()
        CloudAction.ShowAccountKey -> flow.showAccountKey()
        CloudAction.ChangeAccount -> flow.changeAccount()
        CloudAction.ChangeLibrary -> flow.changeLibrary()
        CloudAction.Disconnect -> flow.disconnect()
    }

    fun onCardAction(action: CloudCardAction) = when (action) {
        CloudCardAction.SignIn, CloudCardAction.ContinueSignIn, CloudCardAction.TrySignInAgain, CloudCardAction.ReviewAccount -> flow.signIn()
        CloudCardAction.UseKey -> flow.signIn(withKey = true)
        CloudCardAction.SignInForLibrary -> flow.signIn(resumesSetup = true)
        CloudCardAction.RetryCleanup -> flow.retryCleanup()
        CloudCardAction.ResumeSetup -> flow.resumeSetup()
        CloudCardAction.ChooseRecovery, CloudCardAction.TryRecovery -> flow.unlock()
        CloudCardAction.NewInvitation -> flow.returnToApproval()
        CloudCardAction.ChangeLibrary -> flow.changeLibrary()
        CloudCardAction.SaveKit -> flow.showKit()
        CloudCardAction.SaveFirstKit, CloudCardAction.ReplaceKit -> flow.replaceKit()
        CloudCardAction.FinishLibrary -> flow.finishLibrary()
        CloudCardAction.Reset -> flow.resetUnreadable()
    }

    fun onAnswer(overlay: CloudOverlay, answer: CloudAnswer) = flow.answer(answer, overlay)

    fun onChoose(choice: CloudChoice, library: CloudLibraryChoice) = flow.choose(library, choice)

    /** A key, a code or a request: marked as sensitive, and gone after two minutes. */
    fun onCopySecret(text: String) = clipboard.copySecret(text, SECRET_CLIP_MILLIS)

    /** [text] was put together by the screen, which knows the language. */
    fun onShareKit(text: String) = share.shareText(text, null)

    fun onCopyCode(code: String) = clipboard.copyOrdinary(code)

    private fun onSyncNow() {
        viewModelScope.launch { sync.syncNow() }
    }

    private fun state(account: CloudAccountState, flow: CloudFlowState, status: SyncStatus, count: Int): CloudUiState {
        val isActive = status.isActive(SyncProviderKind.SnippetsCloud)
        val isSignedIn = account.accountId != null
        return CloudUiState(
            stage = stage(account, flow, status, isActive, count),
            account = CloudRowUi(
                uiText(
                    when {
                        !isSignedIn -> R.string.cloud_account_none
                        account.isSignInEnded || account.stage == CloudStage.SIGN_OUT_UNFINISHED -> R.string.cloud_account_review
                        else -> R.string.cloud_account_connected
                    },
                ),
                account.accountId?.let { uiText(R.string.cloud_account_id, it) } ?: uiText(R.string.cloud_account_signed_out),
            ),
            library = account.library?.let { CloudRowUi(uiText(R.string.cloud_library), uiText(R.string.cloud_library_id, it.displayId)) },
            storage = when {
                !status.isEnabled -> uiText(R.string.cloud_storage_device)
                else -> SyncPresentation.providerName(status.provider)
            },
            sync = CloudRowUi(
                uiText(
                    when {
                        !isActive -> R.string.cloud_sync_not_active
                        status.needsAttention -> R.string.cloud_sync_attention
                        status.state is SyncState.Idle && status.heldSnippets.isEmpty() -> R.string.cloud_sync_up_to_date
                        status.state is SyncState.Syncing || status.state is SyncState.Starting -> R.string.cloud_stage_syncing
                        else -> R.string.cloud_sync_attention
                    },
                ),
                SyncPresentation.sentence(status, time),
            ),
            onDevice = uiPlural(R.plurals.library_count, count),
            access = when (account.stage) {
                CloudStage.READY -> uiText(R.string.cloud_access_open)
                CloudStage.KEY_REQUIRED, CloudStage.WAITING_FOR_APPROVAL -> uiText(R.string.cloud_access_locked)
                CloudStage.SETUP_UNFINISHED -> uiText(R.string.cloud_access_setup)
                else -> null
            },
            kit = if (account.stage == CloudStage.READY) uiText(CloudText.kit(account.kit)) else null,
            isAccountKeyUnsaved = account.isAccountKeyUnsaved,
            canScan = this.flow.canScan,
            actions = actions(account, isActive),
            isSyncing = isActive && status.state == SyncState.Syncing,
            card = card(account, flow, status, isActive),
            overlayCard = (flow.overlay as? CloudOverlay.EnterKit)?.failure?.let { CloudText.card(it, account).copy(action = null) },
            flow = flow,
        )
    }

    private fun stage(account: CloudAccountState, flow: CloudFlowState, status: SyncStatus, isActive: Boolean, count: Int): CloudStageUi {
        val attention = CloudStageUi(uiText(R.string.cloud_stage_attention))
        return when (account.stage) {
            CloudStage.SIGNED_OUT -> CloudStageUi(uiText(R.string.cloud_stage_signed_out))
            CloudStage.SETUP_UNFINISHED -> CloudStageUi(uiText(R.string.cloud_stage_setup))
            CloudStage.KEY_REQUIRED -> CloudStageUi(uiText(R.string.cloud_stage_key))
            CloudStage.WAITING_FOR_APPROVAL -> CloudStageUi(uiText(R.string.cloud_stage_pairing))
            CloudStage.SIGN_OUT_UNFINISHED, CloudStage.UNAVAILABLE, CloudStage.UNREADABLE -> attention
            CloudStage.READY -> when {
                isActive && status.needsAttention -> if (flow.isFirstSync) {
                    CloudStageUi(
                        uiText(R.string.cloud_stage_first_failed, SyncPresentation.sentence(status, time)), uiText(R.string.cloud_stage_first_failed_title),
                    )
                } else {
                    attention
                }
                account.isSignInEnded -> attention
                isActive && flow.isFirstSync && status.state is SyncState.Idle ->
                    CloudStageUi(uiPlural(R.plurals.cloud_stage_first_done, count), uiText(R.string.cloud_stage_first_done_title))
                isActive && flow.isFirstSync ->
                    CloudStageUi(uiText(R.string.cloud_stage_first_sync), uiText(R.string.cloud_stage_first_sync_title))
                account.hasUnsavedKit -> CloudStageUi(uiText(R.string.cloud_stage_kit))
                !isActive -> CloudStageUi(uiText(R.string.cloud_stage_ready))
                status.state is SyncState.Idle && status.heldSnippets.isEmpty() -> CloudStageUi(uiText(R.string.cloud_stage_up_to_date))
                status.state is SyncState.Syncing || status.state is SyncState.Starting -> CloudStageUi(uiText(R.string.cloud_stage_syncing))
                else -> CloudStageUi(SyncPresentation.sentence(status, time))
            }
        }
    }

    /** Only what the state allows. A sign-out that is under way, and a sign-in nobody can read, have their card instead. */
    private fun actions(account: CloudAccountState, isActive: Boolean): List<CloudAction> = when (account.stage) {
        CloudStage.SIGNED_OUT -> listOf(CloudAction.SignIn)
        CloudStage.UNAVAILABLE -> listOf(CloudAction.RetryVerification)
        CloudStage.SIGN_OUT_UNFINISHED, CloudStage.UNREADABLE -> emptyList()
        CloudStage.SETUP_UNFINISHED -> listOf(CloudAction.ResumeSetup) + ofAccount
        CloudStage.KEY_REQUIRED -> listOf(CloudAction.ContinueSetup) + ofAccount
        CloudStage.WAITING_FOR_APPROVAL -> listOf(CloudAction.ReturnToApproval, CloudAction.ContinueSetup) + ofAccount
        CloudStage.READY -> buildList {
            if (account.hasUnsavedKit) {
                add(CloudAction.SaveKit)
            } else if (account.kit == CloudKitStatus.NOT_SAVED) {
                add(CloudAction.SaveKitRecommended)
            }
            add(if (isActive) CloudAction.SyncNow else CloudAction.UseCloud)
            if (flow.canScan) add(CloudAction.ScanInvitation)
            add(CloudAction.PasteInvitation)
            if (!account.hasUnsavedKit && account.kit != CloudKitStatus.NOT_SAVED) add(CloudAction.ReplaceKit)
            addAll(ofAccount)
        }
    }

    /** The last failure, or else what the state itself asks for. */
    private fun card(account: CloudAccountState, flow: CloudFlowState, status: SyncStatus, isActive: Boolean): CloudCardUi? {
        flow.failure?.let { return CloudText.card(it, account) }
        val needsSignIn = account.isSignInEnded || isActive &&
            (status.state is SyncState.NeedsAuthentication || status.state == SyncState.CannotStart(SyncStartIssue.CloudSignInRequired))
        val problem = when {
            flow.isWorking -> null
            account.stage == CloudStage.UNREADABLE -> CloudProblem.CREDENTIALS_UNREADABLE
            account.stage == CloudStage.SIGN_OUT_UNFINISHED -> CloudProblem.CLEANUP_REQUIRED
            needsSignIn -> CloudProblem.SIGN_IN_REQUIRED
            else -> null
        }
        return problem?.let { CloudText.card(it, account) }
    }

    companion object {
        private const val KEY_OPENED = "cloud.opened"
        private const val SECRET_CLIP_MILLIS = 2 * 60_000L
        private val ofAccount = listOf(CloudAction.ShowAccountKey, CloudAction.ChangeAccount, CloudAction.ChangeLibrary, CloudAction.Disconnect)

        fun factory(container: AppContainer, account: CloudAccountOperations, flow: CloudFlow): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                CloudViewModel(
                    createSavedStateHandle(), account, flow, container.sync, container.library, container.timeFormatter,
                    container.clipboard, container.shareSheet,
                )
            }
        }
    }
}

/** The text of a shared kit (§9.1). */
internal fun kitText(kit: CloudKit, title: String, note: String): String = "$title\n\n${kit.code}\n\n$note"

/** Which row of the provider chooser puts a broken connection right (§10.7), if one is needed. */
enum class CloudMaintenance(@param:StringRes val label: Int) {
    Reset(R.string.cloud_maintenance_reset),
    RetrySignOut(R.string.cloud_maintenance_retry),
    SignOut(R.string.cloud_maintenance_sign_out),
    ;

    companion object {
        fun of(state: CloudAccountState?): CloudMaintenance? = when (state?.stage) {
            null, CloudStage.SIGNED_OUT, CloudStage.UNAVAILABLE -> null
            CloudStage.UNREADABLE -> Reset
            CloudStage.SIGN_OUT_UNFINISHED -> RetrySignOut
            else -> SignOut
        }
    }
}
