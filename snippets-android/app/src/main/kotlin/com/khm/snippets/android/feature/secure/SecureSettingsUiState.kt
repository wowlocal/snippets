package com.khm.snippets.android.feature.secure

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.nav.SettingsDestination
import com.khm.snippets.android.ui.components.SnippetsHaptic

/** The `Restore Vault Key` dialog. Its text is snapshot state on the ViewModel, never saved. */
@Immutable
data class RestoreUi(val working: Boolean = false, val error: UiText? = null)

/**
 * SET-VAULT (screens-secure.md §7).
 *
 * @param lockNow Null: no row (no vault). False: disabled, `Already locked.`
 * @param showGitSetup The Git library has a vault that is not set up on this device.
 * @param showICloudSetup The vault comes from an Apple device, and linking again brings it here.
 * @param showGitRecovery The vault belongs to a Git library, whose code is managed in Sync.
 * @param removeBlockedBySync The open remove dialog can only say `Turn off sync first.`
 */
@Immutable
data class SecureSettingsUiState(
    val status: UiText,
    val keyStorage: UiText,
    val lockNow: Boolean? = null,
    val showGitSetup: Boolean = false,
    val showICloudSetup: Boolean = false,
    val showGitRecovery: Boolean = false,
    val showAddRecoveryKey: Boolean = false,
    val isAddingRecoveryKey: Boolean = false,
    val showRestore: Boolean = false,
    val showRemove: Boolean = false,
    val restore: RestoreUi? = null,
    val showRemoveDialog: Boolean = false,
    val removeBlockedBySync: Boolean = false,
    val dialog: AppDialog? = null,
)

sealed interface SecureSettingsEffect {
    data class ShowSnackbar(val request: SnackbarRequest) : SecureSettingsEffect
    data class Haptic(val haptic: SnippetsHaptic) : SecureSettingsEffect
    data class OpenSettings(val pane: SettingsDestination) : SecureSettingsEffect
    data object OpenSecuritySettings : SecureSettingsEffect
}
