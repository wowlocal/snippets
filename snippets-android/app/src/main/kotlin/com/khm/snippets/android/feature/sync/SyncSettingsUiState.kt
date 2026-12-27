package com.khm.snippets.android.feature.sync

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.feature.cloud.CloudMaintenance
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.nav.Route
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.icons.SnippetsIcon

/** Row 4 of the Sync pane: exactly one of the three. */
@Immutable
sealed interface SyncActionRow {
    /** @param explanation What the action does; the row's supporting text. */
    @Immutable
    data class Recovery(val action: SyncRecoveryAction, val title: UiText, val explanation: UiText) : SyncActionRow

    data object SyncNow : SyncActionRow
    data object None : SyncActionRow
}

/** One provider in the chooser (screens-settings-data.md §3.1). */
@Immutable
data class ProviderOptionUi(
    val kind: SyncProviderKind,
    val title: UiText,
    val detail: UiText,
    val icon: SnippetsIcon,
    val isCurrent: Boolean,
    val tag: String,
)

/** A snippet that could not be synced. @param snippetId Null when it is not in this library: there is nothing to open. */
@Immutable
data class HeldSnippetUi(val key: String, val name: UiText, val reason: UiText, val snippetId: String?)

/** The Sync pane (screens-settings-data.md §3). */
@Immutable
data class SyncSettingsUiState(
    val provider: UiText,
    val providerIcon: SnippetsIcon,
    val isEnabled: Boolean,
    val enabledDetail: UiText,
    val status: UiText,
    val statusNeedsAttention: Boolean,
    val action: SyncActionRow,
    /** The action, or a round the user asked for, is running. */
    val isWorking: Boolean = false,
    val held: List<HeldSnippetUi> = emptyList(),
    /** The provider chooser is open. */
    val options: List<ProviderOptionUi>? = null,
    /** At the end of the chooser: puts a Snippets Cloud account right that cannot be used as it is. */
    val maintenance: CloudMaintenance? = null,
)

sealed interface SyncSettingsEffect {
    data class Open(val route: Route) : SyncSettingsEffect
    data class OpenSnippet(val id: String) : SyncSettingsEffect
    data class ShowSnackbar(val request: SnackbarRequest) : SyncSettingsEffect
    data class Haptic(val haptic: SnippetsHaptic) : SyncSettingsEffect
}
