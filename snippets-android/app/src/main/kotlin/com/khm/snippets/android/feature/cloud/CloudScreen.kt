package com.khm.snippets.android.feature.cloud

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.SyncProviderKind
import com.khm.snippets.android.feature.settings.SettingsPaneScaffold
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.SettingsSyncCloudRoute
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.components.ProblemCard
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.bringIntoViewWhen
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing

/** `settings/sync/cloud`. In a build without Snippets Cloud there is no such screen: back to `settings/sync`. */
@Composable
fun CloudDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, onBack: () -> Unit) {
    if (SyncProviderKind.SnippetsCloud !in container.offer) {
        LaunchedEffect(Unit) {
            navigator.close(SettingsSyncCloudRoute)
            navigator.closeTo(SettingsSyncRoute)
        }
        return
    }
    val account = container.snippetsCloud
    val flow = container.cloudFlow
    if (account == null || flow == null) {
        CloudScaffold(layout, onBack) { CloudCard(CloudText.notConfigured, onAction = {}, container.clipboard::copyOrdinary) }
        return
    }
    val viewModel: CloudViewModel = viewModel(factory = CloudViewModel.factory(container, account, flow))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val context = LocalContext.current
    CollectEffects(viewModel.notices) { notice ->
        when (notice) {
            is CloudNotice.Message -> snackbars.show(SnackbarRequest(notice.text))
            CloudNotice.OpenSecuritySettings -> context.openSecuritySettings()
        }
    }
    CloudScreen(state, layout, viewModel::onAction, viewModel::onCardAction, viewModel::onCopyCode, onBack)
    CloudOverlays(state, viewModel)
}

@Composable
private fun CloudScaffold(layout: WindowLayout, onBack: () -> Unit, content: @Composable () -> Unit) = SettingsPaneScaffold(
    title = stringResource(R.string.sync_provider_cloud), screenTag = CloudTags.SCREEN, layout = layout, onBack = onBack, nested = true,
) { content() }

/** CLOUD (screens-cloud.md §2). */
@Composable
fun CloudScreen(
    state: CloudUiState,
    layout: WindowLayout,
    onAction: (CloudAction) -> Unit,
    onCardAction: (CloudCardAction) -> Unit,
    onCopyCode: (String) -> Unit,
    onBack: () -> Unit,
) {
    CloudScaffold(layout, onBack) {
        Stage(state.stage)
        if (state.flow.isWorking) {
            LinearProgressIndicator(Modifier.fillMaxWidth().padding(horizontal = Dimens.marginCompact, vertical = Spacing.s))
        }
        state.card?.let { CloudCard(it, onCardAction, onCopyCode) }

        SectionHeader(stringResource(R.string.cloud_section_account))
        ValueRow(CloudTags.ROW_ACCOUNT, state.account, canSelect = true)
        state.library?.let { ValueRow(CloudTags.ROW_LIBRARY, it, canSelect = true) }

        SectionHeader(stringResource(R.string.cloud_section_sync))
        ValueRow(CloudTags.ROW_STORAGE, R.string.cloud_storage, state.storage)
        ValueRow(CloudTags.ROW_SYNC, state.sync)
        ValueRow(CloudTags.ROW_ON_DEVICE, R.string.cloud_on_device, state.onDevice)

        if (state.access != null || state.kit != null) SectionHeader(stringResource(R.string.cloud_section_security))
        state.access?.let { ValueRow(CloudTags.ROW_ACCESS, R.string.cloud_access, it) }
        state.kit?.let { ValueRow(CloudTags.ROW_KIT, R.string.cloud_kit_row, it) }

        if (state.actions.isNotEmpty()) SectionHeader(stringResource(R.string.cloud_section_actions))
        for (action in state.actions) {
            SettingsRow(
                key = action.key,
                title = stringResource(action.label),
                kind = when {
                    state.flow.isWorking -> SettingsRowKind.Disabled
                    action == CloudAction.Disconnect -> SettingsRowKind.Destructive
                    else -> SettingsRowKind.Action
                },
                working = action == CloudAction.SyncNow && state.isSyncing,
                tag = CloudTags.action(action.key),
                onClick = { onAction(action) },
            )
        }
    }
}

@Composable
private fun Stage(stage: CloudStageUi) = Column(
    modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
        .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
        .testTag(CloudTags.STAGE),
) {
    stage.headline?.let { Text(it.resolve(), Modifier.padding(bottom = Spacing.xs), style = MaterialTheme.typography.titleMedium) }
    Text(stage.text.resolve(), style = MaterialTheme.typography.bodyLarge)
}

@Composable
private fun CloudCard(card: CloudCardUi, onAction: (CloudCardAction) -> Unit, onCopyCode: (String) -> Unit) = ProblemCard(
    problem = ProblemUi(
        code = card.code,
        title = card.title.resolve(),
        message = card.message.resolve(),
        severity = card.severity,
        primaryAction = card.action?.let { stringResource(it.label) },
    ),
    tagArea = CloudTags.AREA,
    onCopyCode = { onCopyCode(card.code) },
    modifier = Modifier
        .bringIntoViewWhen(card)
        .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
    onPrimaryAction = { card.action?.let(onAction) },
)

@Composable
private fun ValueRow(tag: String, title: Int, detail: UiText) = ValueRow(tag, stringResource(title), detail.resolve())

/** @param canSelect Its value is an id that support asks for. */
@Composable
private fun ValueRow(tag: String, row: CloudRowUi, canSelect: Boolean = false) =
    if (canSelect) SelectionContainer { ValueRow(tag, row.title.resolve(), row.detail.resolve()) } else ValueRow(tag, row.title.resolve(), row.detail.resolve())

@Composable
private fun ValueRow(tag: String, title: String, detail: String) =
    SettingsRow(key = tag, title = title, kind = SettingsRowKind.Value, detail = detail, tag = tag)
