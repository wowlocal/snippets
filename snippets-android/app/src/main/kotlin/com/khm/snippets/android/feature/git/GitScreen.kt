package com.khm.snippets.android.feature.git

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.settings.SettingsPaneScaffold
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.ProblemCard
import com.khm.snippets.android.ui.components.ProgressSteps
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsGroupSpace
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.bringIntoViewWhen
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.android.ui.model.StepUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing

/**
 * GIT (screens-git.md §1): the form while nothing is connected; the library, its rows and, on
 * demand, the form when something is. What an operation does and how it ended is shown under the
 * button or the rows that started it.
 */
@Composable
fun GitScreen(
    state: GitUiState,
    form: GitViewModel,
    actions: GitActions,
    focus: Map<GitField, FocusRequester>,
    layout: WindowLayout,
    onBack: () -> Unit,
) {
    val isBusy = state.flow.isRunning
    SettingsPaneScaffold(
        title = stringResource(R.string.git_title),
        screenTag = GitTags.SCREEN,
        layout = layout,
        onBack = onBack,
        nested = true,
        backBlockedReason = if (isBusy) stringResource(R.string.git_back_blocked) else null,
    ) {
        if (!state.isLoaded) return@SettingsPaneScaffold
        if (state.connected != null && state.rows != null) {
            GitSummary(state.connected)
            GitStatusArea(state, form, actions)
            GitRows(state, state.rows, isBusy, actions)
            if (state.showsForm) {
                SectionHeader(stringResource(R.string.git_change_header), tag = GitTags.CHANGE_HEADER)
                GitForm(state, form, actions, focus, isChange = true)
            }
        } else {
            Text(
                text = stringResource(R.string.git_intro),
                modifier = Modifier
                    .padding(horizontal = Dimens.marginCompact)
                    .padding(top = Spacing.s, bottom = Spacing.l)
                    .testTag(GitTags.INTRO),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            GitForm(state, form, actions, focus, isChange = false)
            GitStatusArea(state, form, actions)
        }
    }
}

/** The steps, how they ended, and at most one problem card. */
@Composable
private fun GitStatusArea(state: GitUiState, form: GitViewModel, actions: GitActions) {
    Column(
        modifier = Modifier
            .bringIntoViewWhen(state.flow.operation, state.flow.outcome, state.flow.problem)
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
        verticalArrangement = Arrangement.spacedBy(Spacing.s),
    ) {
        if (state.flow.visibleSteps.isNotEmpty()) {
            ProgressSteps(
                state.flow.visibleSteps.map { (step, stepState) ->
                    StepUi(stringResource(if (stepState == StepState.Running) step.running else step.label), stepState)
                },
            )
        }
        state.flow.outcome?.let { outcome ->
            Text(
                text = outcome.resolve(),
                modifier = Modifier
                    .testTag(GitTags.STATUS)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        state.card?.let { card -> GitProblemCard(card, form, actions) }
    }
}

@Composable
private fun GitProblemCard(card: GitCardUi, form: GitViewModel, actions: GitActions) {
    // A page only exists for hosts whose pages are known.
    val offered = card.actions.filter {
        when (it) {
            GitCardAction.OpenTokenPage -> form.tokenPage != null
            GitCardAction.OpenDeployKeyPage -> form.deployKeyPage != null
            else -> true
        }
    }

    @Composable
    fun label(action: GitCardAction): String = when (action) {
        GitCardAction.OpenTokenPage, GitCardAction.OpenDeployKeyPage -> stringResource(action.label, form.hostName)
        else -> stringResource(action.label)
    }
    ProblemCard(
        problem = ProblemUi(
            code = card.code,
            title = card.title.resolve(),
            message = card.message.resolve(),
            severity = card.severity,
            primaryAction = offered.getOrNull(0)?.let { label(it) },
            secondaryAction = offered.getOrNull(1)?.let { label(it) },
        ),
        tagArea = GitTags.AREA,
        onCopyCode = { actions.onCopyCode(card.code) },
        onPrimaryAction = { offered.getOrNull(0)?.let(actions::onCardAction) },
        onSecondaryAction = { offered.getOrNull(1)?.let(actions::onCardAction) },
    )
}

// region The connected library

@Composable
private fun GitSummary(summary: GitSummaryUi) {
    val colors = MaterialTheme.colorScheme
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
            .testTag(GitTags.SUMMARY),
    ) {
        Text(summary.title.resolve(), modifier = Modifier.testTag(GitTags.SUMMARY_TITLE), style = SnippetsPageStyles.rowName)
        Text(
            summary.mode.resolve(), modifier = Modifier.testTag(GitTags.SUMMARY_MODE),
            color = colors.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium,
        )
        for (line in summary.attention) AttentionLine(line)
        Text(
            text = summary.status.resolve(),
            modifier = Modifier
                .testTag(GitTags.SUMMARY_STATUS)
                .semantics { liveRegion = LiveRegionMode.Polite },
            color = colors.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
        )
    }
}

@Composable
private fun AttentionLine(line: UiText) = Row(
    modifier = Modifier
        .padding(vertical = Spacing.xs)
        .semantics(mergeDescendants = true) { }
        .testTag(GitTags.SUMMARY_ATTENTION),
    verticalAlignment = Alignment.Top,
) {
    Glyph(SnippetsIcon.Warning, contentDescription = null, tint = SnippetsTheme.colors.warning, size = Dimens.iconSmall)
    Spacer(Modifier.width(Spacing.s))
    Text(line.resolve(), style = MaterialTheme.typography.bodyMedium)
}

@Composable
private fun GitRows(state: GitUiState, rows: GitRowsUi, isBusy: Boolean, actions: GitActions) {
    @Composable
    fun Row(
        tag: String,
        title: Int,
        onClick: () -> Unit,
        detail: String? = null,
        kind: SettingsRowKind = SettingsRowKind.Navigation,
        working: Boolean = false,
    ) = SettingsRow(
        key = tag, title = stringResource(title), kind = if (isBusy) SettingsRowKind.Disabled else kind, detail = detail, working = working,
        tag = tag, onClick = onClick,
    )
    // One row is the thing to do: nothing syncs before the library is open here again.
    val main = SettingsRowKind.Action
    val sync = if (rows.reconnect) SettingsRowKind.Navigation else main
    if (rows.reconnect) Row(GitTags.ROW_RECONNECT, R.string.git_row_reconnect, actions::onReconnect, kind = main)
    if (rows.secureSetup) Row(GitTags.ROW_SECURE_SETUP, R.string.git_row_secure_setup, actions::onSetUpSecureSnippets)
    if (rows.isActive) {
        Row(GitTags.ROW_SYNC, R.string.sync_action_sync_now, actions::onSyncNow, kind = sync, working = rows.isSyncing)
    } else {
        Row(GitTags.ROW_SWITCH, R.string.dialog_switch_confirm, actions::onSwitch, kind = sync)
    }
    SettingsGroupSpace()
    Row(GitTags.ROW_NEW_CODE, R.string.git_row_new_code, actions::onNewRecoveryCode, stringResource(R.string.git_row_new_code_detail))
    if (rows.isActive) {
        Row(GitTags.ROW_REPLACE_KEYS, R.string.git_row_replace_keys, actions::onReplaceKeys, stringResource(R.string.git_row_replace_keys_detail))
    }
    Row(
        GitTags.ROW_CHANGE,
        when {
            state.showsForm -> R.string.git_row_change_hide
            rows.usesSsh -> R.string.git_row_change_address
            else -> R.string.git_row_change
        },
        actions::onToggleChange,
    )
    SettingsGroupSpace()
    Row(
        GitTags.ROW_REMOVE, R.string.git_row_remove, actions::onRemove, rows.removeBlocked?.resolve(),
        if (rows.removeBlocked == null) SettingsRowKind.Destructive else SettingsRowKind.Disabled,
    )
}

// endregion
