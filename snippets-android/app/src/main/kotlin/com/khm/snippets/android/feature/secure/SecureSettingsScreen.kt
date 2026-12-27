package com.khm.snippets.android.feature.secure

import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.settings.FlashableRow
import com.khm.snippets.android.feature.settings.SettingsHighlight
import com.khm.snippets.android.feature.settings.SettingsPane
import com.khm.snippets.android.feature.settings.SettingsPaneScaffold
import com.khm.snippets.android.feature.settings.SettingsRows
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.feature.settings.rememberFlashedRow
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.feature.transfer.DialogBody
import com.khm.snippets.android.feature.transfer.SubmitButton
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.components.CodeField
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.FullScreenDialogScaffold
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.rememberClipboardPaste
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.core.crypto.RecoveryKey

@Composable
fun SecureSettingsDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, highlight: SettingsHighlight, onBack: () -> Unit) {
    val viewModel: SecureSettingsViewModel = viewModel(factory = SecureSettingsViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val haptics = rememberSnippetsHaptics()
    val context = LocalContext.current
    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            is SecureSettingsEffect.ShowSnackbar -> snackbars.show(effect.request)
            is SecureSettingsEffect.Haptic -> haptics.perform(effect.haptic)
            is SecureSettingsEffect.OpenSettings -> navigator.navigate(effect.pane)
            SecureSettingsEffect.OpenSecuritySettings -> context.openSecuritySettings()
        }
    }
    SecureSettingsScreen(state, viewModel, layout, highlight, onBack)
    if (state.restore != null) {
        RestoreKeyDialog(
            state = state.restore ?: return,
            symbols = viewModel.recoveryKey,
            onSymbolsChange = viewModel::onRecoveryKeyChange,
            onPaste = rememberClipboardPaste(viewModel::onRecoveryKeyPasted),
            onSubmit = viewModel::onSubmitRecoveryKey,
            onClose = viewModel::onCloseRestore,
        )
    }
    if (state.showRemoveDialog) RemoveVaultDialog(state.removeBlockedBySync, viewModel::onConfirmRemove, viewModel::onDismissRemove)
    AppDialogHost(state.dialog, onConfirm = viewModel::onConfirmDialog, onDismiss = viewModel::onDismissDialog)
}

/** SET-VAULT (screens-secure.md §7). */
@Composable
private fun SecureSettingsScreen(
    state: SecureSettingsUiState,
    actions: SecureSettingsViewModel,
    layout: WindowLayout,
    highlight: SettingsHighlight,
    onBack: () -> Unit,
) {
    val rows = buildSet {
        add(SettingsRows.VAULT_STATUS)
        add(SettingsRows.KEY_STORAGE)
        if (state.showGitSetup) add(SettingsRows.GIT_SETUP)
        if (state.showICloudSetup) add(SettingsRows.ICLOUD_SETUP)
        if (state.lockNow != null) add(SettingsRows.LOCK_NOW)
        if (state.showAddRecoveryKey) add(SettingsRows.ADD_RECOVERY_KEY)
        if (state.showRestore) add(SettingsRows.RESTORE)
        if (state.showRemove) add(SettingsRows.REMOVE_VAULT)
    }
    val flashed = rememberFlashedRow(highlight, SettingsPane.Secure, rows)

    @Composable
    fun Row(
        key: String,
        title: Int,
        detail: String?,
        kind: SettingsRowKind,
        icon: SnippetsIcon? = null,
        working: Boolean = false,
        onClick: () -> Unit = {},
    ) = FlashableRow(key, flashed) { highlighted ->
        SettingsRow(key, stringResource(title), kind = kind, icon = icon, detail = detail, working = working, highlighted = highlighted, onClick = onClick)
    }

    SettingsPaneScaffold(stringResource(R.string.settings_secure), SettingsTags.SECURE, layout, onBack) {
        Row(SettingsRows.VAULT_STATUS, R.string.vault_status_title, state.status.resolve(), SettingsRowKind.Value, SnippetsIcon.Lock)
        Row(SettingsRows.KEY_STORAGE, R.string.vault_key_storage_title, state.keyStorage.resolve(), SettingsRowKind.Value, SnippetsIcon.Key)
        if (state.showGitRecovery) {
            Row(
                SettingsRows.GIT_RECOVERY, R.string.vault_git_recovery, stringResource(R.string.vault_git_recovery_detail),
                SettingsRowKind.Navigation, onClick = actions::onOpenGit,
            )
        }
        if (rows.size > 2) RowDivider()
        if (state.showGitSetup) {
            Row(
                SettingsRows.GIT_SETUP, R.string.vault_git_setup, stringResource(R.string.vault_git_setup_detail),
                SettingsRowKind.Navigation, onClick = actions::onOpenGit,
            )
        }
        if (state.showICloudSetup) {
            Row(
                SettingsRows.ICLOUD_SETUP, R.string.secure_panel_open_icloud, stringResource(R.string.vault_icloud_setup_detail),
                SettingsRowKind.Navigation, onClick = actions::onOpenICloud,
            )
        }
        state.lockNow?.let { canLock ->
            Row(
                SettingsRows.LOCK_NOW, R.string.vault_lock_now,
                if (canLock) null else stringResource(R.string.vault_already_locked),
                if (canLock) SettingsRowKind.Action else SettingsRowKind.Disabled,
                onClick = actions::onLockNow,
            )
        }
        if (state.showAddRecoveryKey) {
            Row(
                SettingsRows.ADD_RECOVERY_KEY, R.string.vault_add_recovery_key, stringResource(R.string.vault_add_recovery_key_detail),
                SettingsRowKind.Action, working = state.isAddingRecoveryKey, onClick = actions::onAddRecoveryKey,
            )
        }
        if (state.showRestore) {
            Row(SettingsRows.RESTORE, R.string.vault_restore, null, SettingsRowKind.Navigation, onClick = actions::onRestore)
        }
        RowDivider()
        Row(SettingsRows.FACT_LOCKING, R.string.vault_fact_locking, stringResource(R.string.vault_fact_locking_text), SettingsRowKind.Value)
        Row(SettingsRows.FACT_COPYING, R.string.vault_fact_copying, stringResource(R.string.vault_fact_copying_text), SettingsRowKind.Value)
        Row(SettingsRows.FACT_SCREEN, R.string.vault_fact_screen, stringResource(R.string.vault_fact_screen_text), SettingsRowKind.Value)
        if (state.showRemove) {
            RowDivider()
            Row(
                SettingsRows.REMOVE_VAULT, R.string.vault_remove, stringResource(R.string.vault_remove_detail),
                SettingsRowKind.Destructive, onClick = actions::onRemove,
            )
        }
    }
}

@Composable
private fun RowDivider() = HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)

/** SEC-RESTORE-KEY (screens-secure.md §8.1). `FLAG_SECURE` as soon as the field holds anything. */
@Composable
private fun RestoreKeyDialog(
    state: RestoreUi,
    symbols: String,
    onSymbolsChange: (String) -> Unit,
    onPaste: () -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
) {
    val hasInput = symbols.isNotEmpty()
    SecureWindowEffect(active = hasInput)
    FullScreenDialogHost(onDismissRequest = onClose, secure = hasInput) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.restore_title),
            onClose = onClose,
            compact = compact,
            modifier = Modifier.testTag(SettingsTags.RESTORE_SCREEN),
            closeEnabled = !state.working,
            bottomBar = {
                SubmitButton(
                    label = stringResource(R.string.restore_submit),
                    compact = compact,
                    tag = SettingsTags.RESTORE_SUBMIT,
                    enabled = hasInput,
                    working = state.working,
                    onClick = onSubmit,
                )
            },
        ) {
            DialogBody(stringResource(R.string.restore_body))
            CodeField(
                value = symbols,
                onValueChange = onSymbolsChange,
                caption = stringResource(R.string.restore_caption),
                expectedLength = RecoveryKey.CHARACTER_COUNT,
                onPasteClick = onPaste,
                tag = SettingsTags.RESTORE_FIELD,
                placeholder = stringResource(R.string.restore_placeholder),
                errorText = state.error?.resolve(),
                enabled = !state.working,
                keyboardActions = KeyboardActions(onDone = { onSubmit() }),
            )
        }
    }
}

/** `dialog/remove-vault` (screens-secure.md §8.2). */
@Composable
private fun RemoveVaultDialog(blockedBySync: Boolean, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    ConfirmDialog(
        tag = SettingsTags.DIALOG_REMOVE_VAULT,
        title = stringResource(R.string.vault_remove_title),
        paragraphs = listOf(stringResource(if (blockedBySync) R.string.error_vault_sync_is_on else R.string.vault_remove_message)),
        dismissLabel = stringResource(R.string.action_cancel),
        onDismiss = onDismiss,
        confirmLabel = if (blockedBySync) null else stringResource(R.string.vault_remove_confirm),
        onConfirm = onConfirm,
        destructive = true,
    )
}
