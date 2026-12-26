package com.khm.snippets.android.feature.secure

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.Feedback
import com.khm.snippets.android.feature.shared.RecoveryKeyMode
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.errorDialog
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.feature.shared.vaultErrorText
import com.khm.snippets.android.feature.shared.vaultFailureFeedback
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticVaultAction
import com.khm.snippets.core.diagnostics.Diagnostics
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Settings › Secure Snippets: the vault's state, its recovery key, restoring and removing it. */
class SecureSettingsViewModel(
    private val savedState: SavedStateHandle,
    private val vault: SecureVault,
    private val sync: SyncController,
    private val recoveryKeys: RecoveryKeyPresenter,
    private val overlays: Overlays,
    private val diagnostics: Diagnostics,
) : ViewModel() {
    private val state = MutableStateFlow(rows(vault.state.value, sync.status.value))
    private val effectChannel = EffectChannel<SecureSettingsEffect>()

    val uiState: StateFlow<SecureSettingsUiState> = state.asStateFlow()
    val effects: Flow<SecureSettingsEffect> = effectChannel.flow

    /** The raw symbols typed into `Restore Vault Key`. Memory only. */
    var recoveryKey: String by mutableStateOf("")
        private set

    init {
        viewModelScope.launch {
            combine(vault.state, sync.status, ::rows).collect { next ->
                state.update {
                    next.copy(isAddingRecoveryKey = it.isAddingRecoveryKey, restore = it.restore, showRemoveDialog = it.showRemoveDialog, dialog = it.dialog)
                }
            }
        }
        viewModelScope.launch { overlays.dismissals.collect { dismissOverlays() } }
        if (savedState.remove<Boolean>(KEY_ADDING) == true) {
            // The process died with a new key on screen. It was never stored, so nothing changed.
            state.update { it.copy(dialog = errorDialog(R.string.vault_error_add_title, uiText(R.string.vault_error_add_lost))) }
        }
        if (savedState.get<Boolean>(KEY_RESTORING) == true) state.update { it.copy(restore = RestoreUi()) }
    }

    fun onLockNow() {
        viewModelScope.launch {
            vault.lock(VaultLockCause.Manual)
            effectChannel.send(snackbar(uiText(R.string.vault_locked_snackbar)))
        }
    }

    // region Recovery key

    fun onAddRecoveryKey() {
        if (state.value.isAddingRecoveryKey) return
        viewModelScope.launch {
            state.update { it.copy(isAddingRecoveryKey = true) }
            try {
                addRecoveryKey()
            } finally {
                state.update { it.copy(isAddingRecoveryKey = false) }
                savedState.remove<Boolean>(KEY_ADDING)
            }
        }
    }

    private suspend fun addRecoveryKey() {
        val pending = when (val prepared = vault.prepareRecoveryKey()) {
            is VaultResult.Success -> prepared.value
            VaultResult.Cancelled -> return
            is VaultResult.Failure -> return showFailure(R.string.vault_error_add_title, prepared.error)
        }
        savedState[KEY_ADDING] = true
        if (!recoveryKeys.present(pending, RecoveryKeyMode.Add)) return vault.discard(pending)
        when (val committed = vault.commitRecoveryKey(pending)) {
            is VaultResult.Success -> {
                record(DiagnosticVaultAction.RECOVERY_KEY_ADDED)
                effectChannel.send(snackbar(uiText(R.string.vault_recovery_added)))
            }
            VaultResult.Cancelled -> Unit
            is VaultResult.Failure -> showFailure(R.string.vault_error_add_title, committed.error)
        }
    }

    // endregion

    // region Restore

    fun onRestore() {
        savedState[KEY_RESTORING] = true
        state.update { it.copy(restore = RestoreUi()) }
    }

    fun onRecoveryKeyChange(symbols: String) {
        recoveryKey = symbols
        state.update { current -> current.copy(restore = current.restore?.copy(error = null)) }
    }

    /** Paste: read by the tap that asked for it. */
    fun onRecoveryKeyPasted(text: String) = onRecoveryKeyChange(CodeFormat.sanitize(text))

    fun onSubmitRecoveryKey() {
        val shown = state.value.restore ?: return
        if (shown.working || recoveryKey.isEmpty()) return
        state.update { it.copy(restore = RestoreUi(working = true)) }
        viewModelScope.launch {
            when (val result = overlays.whileWorking { vault.restoreKey(recoveryKey) }) {
                is VaultResult.Success -> {
                    closeRestore()
                    record(DiagnosticVaultAction.KEY_RESTORED)
                    effectChannel.send(snackbar(uiText(R.string.vault_restored)))
                }
                VaultResult.Cancelled -> state.update { it.copy(restore = RestoreUi()) }
                is VaultResult.Failure -> if (isAboutTheKey(result.error)) {
                    effectChannel.send(SecureSettingsEffect.Haptic(SnippetsHaptic.ValidationFailed))
                    state.update { it.copy(restore = RestoreUi(error = vaultErrorText(result.error))) }
                } else {
                    closeRestore()
                    showFailure(R.string.vault_error_restore_title, result.error)
                }
            }
        }
    }

    fun onCloseRestore() {
        if (state.value.restore?.working != true) closeRestore()
    }

    private fun closeRestore() {
        recoveryKey = ""
        savedState.remove<Boolean>(KEY_RESTORING)
        state.update { it.copy(restore = null) }
    }

    /** What the user typed is wrong: said at the field, with the text kept. */
    private fun isAboutTheKey(error: VaultError): Boolean = when (error) {
        VaultError.RecoveryKeyTypo, is VaultError.RecoveryKeyInvalidCharacter, is VaultError.RecoveryKeyWrongLength,
        VaultError.NoRecoveryKey, VaultError.RecoveryKeyMismatch,
        -> true
        else -> false
    }

    // endregion

    // region Remove and dialogs

    fun onRemove() = state.update { it.copy(showRemoveDialog = true) }

    fun onDismissRemove() = state.update { it.copy(showRemoveDialog = false) }

    fun onConfirmRemove() {
        onDismissRemove()
        viewModelScope.launch {
            when (val result = vault.removeVault()) {
                is VaultResult.Success -> {
                    record(DiagnosticVaultAction.FORGOT_LOCAL_VAULT)
                    effectChannel.send(snackbar(uiText(R.string.vault_removed)))
                }
                VaultResult.Cancelled -> Unit
                is VaultResult.Failure -> showFailure(R.string.vault_error_remove_title, result.error)
            }
        }
    }

    fun onOpenGit() = effectChannel.send(SecureSettingsEffect.OpenSettings(SettingsSyncGitRoute))

    fun onOpenICloud() = effectChannel.send(SecureSettingsEffect.OpenSettings(SettingsSyncICloudRoute))

    fun onDismissDialog() = state.update { it.copy(dialog = null) }

    fun onConfirmDialog(dialog: AppDialog) {
        onDismissDialog()
        when {
            dialog == AppDialog.ScreenLockRequired -> effectChannel.send(SecureSettingsEffect.OpenSecuritySettings)
            dialog is AppDialog.Error -> dialog.recovery?.let { effectChannel.send(SecureSettingsEffect.OpenSettings(it.pane)) }
        }
    }

    private fun dismissOverlays() {
        onDismissDialog()
        onDismissRemove()
        onCloseRestore()
    }

    // endregion

    private fun showFailure(title: Int, error: VaultError) {
        effectChannel.send(SecureSettingsEffect.Haptic(SnippetsHaptic.Rejected))
        when (val feedback = vaultFailureFeedback(title, error)) {
            is Feedback.Dialog -> state.update { it.copy(dialog = feedback.dialog) }
            is Feedback.Snackbar -> effectChannel.send(snackbar(feedback.message))
        }
    }

    private fun snackbar(message: UiText) = SecureSettingsEffect.ShowSnackbar(SnackbarRequest(message))

    private fun record(action: DiagnosticVaultAction) = diagnostics.record(DiagnosticEvent.VaultAction(action))

    companion object {
        private const val KEY_ADDING = "vault.adding-recovery-key"
        private const val KEY_RESTORING = "vault.restoring"

        /** The rows of §7.1 for a vault and a sync state. */
        fun rows(vault: VaultState, sync: SyncStatus): SecureSettingsUiState {
            val gitIsActive = sync.isEnabled && sync.provider is SyncProvider.Git
            val iCloudIsActive = sync.isActive(SyncProviderKind.ICloud)
            val removeBlocked = sync.isEnabled
            fun held(details: VaultDetails, status: Int, unlocked: Boolean): SecureSettingsUiState {
                return SecureSettingsUiState(
                    status = uiText(status),
                    keyStorage = uiText(keyStorage(details.owner)),
                    lockNow = unlocked,
                    showGitRecovery = details.owner == VaultOwner.GitLibrary,
                    // One that is added here would not reach the Apple devices.
                    showAddRecoveryKey = details.owner == VaultOwner.Device && !details.hasRecoveryKey,
                    showRestore = details.owner != VaultOwner.GitLibrary,
                    showRemove = true,
                    removeBlockedBySync = removeBlocked,
                )
            }
            return when (vault) {
                VaultState.NoVault -> SecureSettingsUiState(
                    status = uiText(if (iCloudIsActive) R.string.vault_status_none_icloud else R.string.vault_status_none),
                    keyStorage = uiText(R.string.vault_key_storage_none),
                    showGitSetup = gitIsActive,
                    showICloudSetup = iCloudIsActive,
                )
                is VaultState.Locked -> held(vault.details, R.string.vault_status_locked, unlocked = false)
                is VaultState.Unlocked -> held(vault.details, R.string.vault_status_unlocked, unlocked = true)
                is VaultState.KeyMissing -> SecureSettingsUiState(
                    status = uiText(R.string.vault_status_locked),
                    keyStorage = uiText(R.string.vault_key_storage_none),
                    lockNow = false,
                    showGitSetup = vault.owner == VaultOwner.GitLibrary,
                    showICloudSetup = vault.owner == VaultOwner.ICloudLibrary,
                    showRestore = vault.owner != VaultOwner.GitLibrary,
                    showRemove = true,
                    removeBlockedBySync = removeBlocked,
                )
                is VaultState.Unavailable -> SecureSettingsUiState(
                    status = uiText(
                        when (vault.cause) {
                            VaultUnavailableCause.NoScreenLock -> R.string.vault_status_no_screen_lock
                            VaultUnavailableCause.Unreadable -> R.string.vault_status_unreadable
                        },
                    ),
                    keyStorage = uiText(keyStorage(vault.owner)),
                    lockNow = false,
                    showGitRecovery = vault.owner == VaultOwner.GitLibrary,
                    showRestore = vault.cause == VaultUnavailableCause.NoScreenLock && vault.owner != VaultOwner.GitLibrary,
                    // An unreadable vault is evidence, not something to clear away.
                    showRemove = vault.cause == VaultUnavailableCause.NoScreenLock,
                    removeBlockedBySync = removeBlocked,
                )
            }
        }

        private fun keyStorage(owner: VaultOwner): Int = when (owner) {
            VaultOwner.Device -> R.string.vault_key_storage_local
            VaultOwner.GitLibrary -> R.string.vault_key_storage_git
            VaultOwner.ICloudLibrary -> R.string.vault_key_storage_icloud
        }

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                SecureSettingsViewModel(
                    savedState = createSavedStateHandle(),
                    vault = container.vault,
                    sync = container.sync,
                    recoveryKeys = container.recoveryKeys,
                    overlays = container.overlays,
                    diagnostics = container.diagnostics,
                )
            }
        }
    }
}
