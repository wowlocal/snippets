package com.khm.snippets.android.feature.sync

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.cloud.CloudMaintenance
import com.khm.snippets.android.feature.settings.FlashableRow
import com.khm.snippets.android.feature.settings.SettingsHighlight
import com.khm.snippets.android.feature.settings.SettingsPane
import com.khm.snippets.android.feature.settings.SettingsPaneScaffold
import com.khm.snippets.android.feature.settings.SettingsRows
import com.khm.snippets.android.feature.settings.rememberFlashedRow
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.SettingsSwitchRow
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing

@Composable
fun SyncSettingsDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, highlight: SettingsHighlight, onBack: () -> Unit) {
    val viewModel: SyncSettingsViewModel = viewModel(factory = SyncSettingsViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val haptics = rememberSnippetsHaptics()
    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            is SyncSettingsEffect.Open -> navigator.navigate(effect.route)
            is SyncSettingsEffect.OpenSnippet -> navigator.openFromOutside(effect.id)
            is SyncSettingsEffect.ShowSnackbar -> snackbars.show(effect.request)
            is SyncSettingsEffect.Haptic -> haptics.perform(effect.haptic)
        }
    }
    SyncSettingsScreen(state, layout, highlight, viewModel::onProvider, viewModel::onEnabledChange, viewModel::onAction, viewModel::onHeldSnippet, onBack)
    state.options?.let { ProviderSheet(it, state.maintenance, viewModel::onChoose, viewModel::onMaintenance, viewModel::onDismissChooser) }
}

/** SET-SYNC (screens-settings-data.md §3). */
@Composable
fun SyncSettingsScreen(
    state: SyncSettingsUiState,
    layout: WindowLayout,
    highlight: SettingsHighlight,
    onProvider: () -> Unit,
    onEnabledChange: (Boolean) -> Unit,
    onAction: () -> Unit,
    onHeldSnippet: (String) -> Unit,
    onBack: () -> Unit,
) {
    val rows = buildSet {
        add(SettingsRows.PROVIDER)
        add(SettingsRows.SYNC_ENABLED)
        add(SettingsRows.SYNC_STATUS)
        when (state.action) {
            is SyncActionRow.Recovery -> add(SettingsRows.SYNC_RECOVERY)
            SyncActionRow.SyncNow -> add(SettingsRows.SYNC_NOW)
            SyncActionRow.None -> Unit
        }
    }
    val flashed = rememberFlashedRow(highlight, SettingsPane.Sync, rows)
    SettingsPaneScaffold(stringResource(R.string.settings_sync), SyncTags.SCREEN, layout, onBack) {
        FlashableRow(SettingsRows.PROVIDER, flashed) { highlighted ->
            SettingsRow(
                SettingsRows.PROVIDER, stringResource(R.string.settings_search_provider), icon = state.providerIcon,
                detail = state.provider.resolve(), highlighted = highlighted, onClick = onProvider,
            )
        }
        FlashableRow(SettingsRows.SYNC_ENABLED, flashed) { highlighted ->
            SettingsSwitchRow(
                SettingsRows.SYNC_ENABLED, stringResource(R.string.settings_search_sync_library), checked = state.isEnabled,
                onCheckedChange = onEnabledChange, detail = state.enabledDetail.resolve(), highlighted = highlighted,
            )
        }
        FlashableRow(SettingsRows.SYNC_STATUS, flashed) { highlighted ->
            SelectionContainer {
                SettingsRow(
                    SettingsRows.SYNC_STATUS, stringResource(R.string.sync_status_title),
                    modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    kind = SettingsRowKind.Value, detail = state.status.resolve(), highlighted = highlighted,
                )
            }
        }
        when (val action = state.action) {
            is SyncActionRow.Recovery -> FlashableRow(SettingsRows.SYNC_RECOVERY, flashed) { highlighted ->
                SettingsRow(
                    SettingsRows.SYNC_RECOVERY, action.title.resolve(), kind = SettingsRowKind.Attention,
                    detail = action.explanation.resolve(), working = state.isWorking, highlighted = highlighted, onClick = onAction,
                )
            }
            SyncActionRow.SyncNow -> FlashableRow(SettingsRows.SYNC_NOW, flashed) { highlighted ->
                SettingsRow(
                    SettingsRows.SYNC_NOW, stringResource(R.string.sync_action_sync_now), kind = SettingsRowKind.Action,
                    working = state.isWorking, highlighted = highlighted, onClick = onAction,
                )
            }
            SyncActionRow.None -> Unit
        }
        if (state.held.isNotEmpty()) SectionHeader(stringResource(R.string.sync_held_title))
        for (held in state.held) {
            SettingsRow(
                "${SettingsRows.HELD_SNIPPET}.${held.key}", held.name.resolve(),
                kind = if (held.snippetId == null) SettingsRowKind.Value else SettingsRowKind.Navigation,
                detail = held.reason.resolve(), onClick = { held.snippetId?.let(onHeldSnippet) },
            )
        }
        SettingsRow(
            SettingsRows.BACKGROUND_SYNC, stringResource(R.string.sync_background_title), kind = SettingsRowKind.Value,
            detail = stringResource(R.string.sync_background_detail),
        )
    }
}

/** SHEET-PROVIDER (screens-settings-data.md §3.1): only in builds with more than one provider. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProviderSheet(
    options: List<ProviderOptionUi>,
    maintenance: CloudMaintenance?,
    onChoose: (SyncProviderKind) -> Unit,
    onMaintenance: (CloudMaintenance) -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = Dimens.sheetMaxWidth,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = Spacing.l)
                .testTag(SyncTags.PROVIDER_SHEET),
        ) {
            Text(
                text = stringResource(R.string.settings_search_provider),
                modifier = Modifier
                    .padding(horizontal = Dimens.marginCompact)
                    .testTag(SyncTags.PROVIDER_TITLE)
                    .semantics { heading() },
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = stringResource(R.string.sync_chooser_message),
                modifier = Modifier
                    .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
                    .testTag(SyncTags.PROVIDER_MESSAGE),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            for (option in options) {
                ListItem(
                    headlineContent = { Text(option.title.resolve()) },
                    modifier = Modifier
                        .clickable(role = Role.Button) { onChoose(option.kind) }
                        .semantics { selected = option.isCurrent }
                        .testTag(option.tag),
                    supportingContent = { Text(option.detail.resolve()) },
                    leadingContent = { Glyph(option.icon, contentDescription = null, tint = colors.onSurfaceVariant) },
                    trailingContent = if (option.isCurrent) {
                        { Glyph(SnippetsIcon.Check, contentDescription = null, tint = colors.primary) }
                    } else {
                        null
                    },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
            if (maintenance != null) {
                SettingsRow(
                    key = SyncTags.PROVIDER_MAINTENANCE, title = stringResource(maintenance.label),
                    kind = if (maintenance == CloudMaintenance.RetrySignOut) SettingsRowKind.Action else SettingsRowKind.Destructive,
                    tag = SyncTags.PROVIDER_MAINTENANCE, onClick = { onMaintenance(maintenance) },
                )
            }
        }
    }
}
