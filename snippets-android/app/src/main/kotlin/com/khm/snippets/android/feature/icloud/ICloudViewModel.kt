package com.khm.snippets.android.feature.icloud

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
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.Route
import com.khm.snippets.android.nav.SettingsBackupRoute
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.core.icloud.ICloudFailureCode
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** The summary and rows of a linked device (screens-icloud.md §7). */
@Immutable
data class ICloudLinkedUi(
    val status: UiText,
    val vault: UiText,
    /** This device cannot open the secure snippets of the library: [vault] says so and must be seen. */
    val isVaultMissing: Boolean,
    val isActive: Boolean,
    val isSyncing: Boolean,
    /** Apple has ended the sign-in: `Sign In Again…` comes first, as a filled button. */
    val needsSignIn: Boolean,
)

/** @param linked Null before this device is linked: then the steps to it are the screen. */
@Immutable
data class ICloudUiState(
    val linked: ICloudLinkedUi?,
    val isSignedIn: Boolean,
    val flow: ICloudFlowState,
    val card: ICloudCardUi?,
) {
    /** Signed in but not linked: the account can still be another one. */
    val canChangeAccount: Boolean get() = isSignedIn

    /** [card] only says that Apple has ended the sign-in: it stands for the status, above the button that renews it. */
    val isCardTheStatus: Boolean get() = linked?.needsSignIn == true && card != null && flow.problem == null
}

/** ICLOUD (screens-icloud.md §3 to §8), a view of [ICloudFlow]. */
class ICloudViewModel(
    savedState: SavedStateHandle,
    linking: ICloudLinking,
    private val flow: ICloudFlow,
    private val sync: SyncController,
    private val switcher: ProviderSwitcher,
    private val time: TimeFormatter,
    private val clipboard: ClipboardService,
) : ViewModel() {
    private val navigation = EffectChannel<Route>()

    /** Screens to go on to. */
    val opens: Flow<Route> = navigation.flow

    private val pages = EffectChannel<String>()

    /** Addresses to open in the browser. */
    val webPages: Flow<String> = pages.flow

    val uiState: StateFlow<ICloudUiState> = combine(linking.state, flow.state, sync.status, ::state)
        .stateIn(viewModelScope, SharingStarted.Eagerly, state(linking.state.value, flow.state.value, sync.status.value))

    init {
        if (savedState.get<Boolean>(KEY_OPENED) != true) flow.onScreenOpened()
        savedState[KEY_OPENED] = true
    }

    /** The one button of a device that is not linked. */
    fun onPrimary() = if (uiState.value.isSignedIn) flow.resume() else flow.signIn()

    fun onSignInAgain() = flow.signIn()

    fun onUseAnotherAccount() = flow.signIn(anotherAccount = true)

    fun onRelink() = flow.relink()

    fun onUnlink() = flow.unlink()

    fun onUseGit() = navigation.send(SettingsSyncGitRoute)

    fun onSwitch() = switcher.request(SyncProviderKind.ICloud)

    fun onSyncNow() {
        viewModelScope.launch { sync.syncNow() }
    }

    fun onAnswer(answer: ICloudAnswer) = flow.answer(answer)

    fun onCopyCode(code: String) = clipboard.copyOrdinary(code)

    val canScan: Boolean get() = flow.canScan

    /** What is in the code field. */
    val code: String get() = flow.code

    fun onCodeChange(text: String) = flow.onCodeChange(text)

    fun onCardAction(action: ICloudCardAction) {
        when (action) {
            ICloudCardAction.SignIn, ICloudCardAction.SignInAgain -> flow.signIn()
            ICloudCardAction.SignInOther -> onUseAnotherAccount()
            // Whatever step had no connection: with a sign-in the library is the next question, without one the page.
            ICloudCardAction.TryAgain, ICloudCardAction.CheckAgain -> when {
                uiState.value.linked != null -> flow.signIn()
                else -> onPrimary()
            }
            ICloudCardAction.UseGit -> onUseGit()
            ICloudCardAction.EnterCode, ICloudCardAction.Relink -> flow.relink()
            ICloudCardAction.OpenBackup -> navigation.send(SettingsBackupRoute)
            ICloudCardAction.SyncNow -> onSyncNow()
            ICloudCardAction.UnlinkAgain -> flow.unlinkAgain()
            ICloudCardAction.Reset -> flow.unlink()
            ICloudCardAction.GetBrowser -> pages.send(CHROME_URL)
        }
    }

    private fun state(link: ICloudState, flow: ICloudFlowState, status: SyncStatus): ICloudUiState {
        val isActive = status.isActive(SyncProviderKind.ICloud)
        val code = when (val state = status.state) {
            is SyncState.NeedsAuthentication -> state.code
            is SyncState.NeedsAttention -> state.code
            else -> null
        }.takeIf { isActive }
        val linked = link as? ICloudState.Linked
        val needsSignIn = linked != null && (linked.needsSignIn || code?.value == ICloudFailureCode.SIGN_IN)
        return ICloudUiState(
            linked = linked?.let {
                ICloudLinkedUi(
                    status = if (isActive) SyncPresentation.sentence(status, time) else uiText(R.string.icloud_not_syncing_yet),
                    vault = uiText(if (it.hasVault) R.string.icloud_vault_ready else R.string.icloud_vault_none),
                    isVaultMissing = !it.hasVault,
                    isActive = isActive,
                    isSyncing = isActive && status.state == SyncState.Syncing,
                    needsSignIn = needsSignIn,
                )
            },
            isSignedIn = (link as? ICloudState.NotLinked)?.isSignedIn == true,
            flow = flow,
            card = when {
                flow.isRunning -> null
                flow.problem != null -> ICloudText.card(flow.problem, status.connections.git ?: status.connections.snippetsCloud)
                (link as? ICloudState.NotLinked)?.needsReset == true -> ICloudText.resetCard()
                needsSignIn -> ICloudText.card(ICloudError.SignInRequired, null)
                code != null -> ICloudText.runtimeCard(code, status.offersChoice)
                else -> null
            },
        )
    }

    companion object {
        /** The store's own app takes this address where there is one. */
        const val CHROME_URL = "https://play.google.com/store/apps/details?id=com.android.chrome"
        private const val KEY_OPENED = "icloud.opened"

        fun factory(container: AppContainer, linking: ICloudLinking, flow: ICloudFlow): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ICloudViewModel(createSavedStateHandle(), linking, flow, container.sync, container.switcher, container.timeFormatter, container.clipboard)
            }
        }
    }
}
