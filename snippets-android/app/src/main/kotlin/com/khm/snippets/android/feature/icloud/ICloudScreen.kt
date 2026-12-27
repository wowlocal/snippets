package com.khm.snippets.android.feature.icloud

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.withResumed
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.feature.settings.SettingsPaneScaffold
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.feature.transfer.SubmitButton
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.platform.openWebPage
import com.khm.snippets.android.ui.components.ButtonLevel
import com.khm.snippets.android.ui.components.CodeField
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.Footnote
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.FullScreenDialogScaffold
import com.khm.snippets.android.ui.components.ProblemCard
import com.khm.snippets.android.ui.components.ProgressSteps
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsGroupSpace
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.SnippetsButton
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.bringIntoViewWhen
import com.khm.snippets.android.ui.components.rememberClipboardPaste
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.android.ui.model.StepUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import com.khm.snippets.core.crypto.RecoveryKey

/** `settings/sync/icloud`. In a build without an Apple API token there is no such screen: back to `settings/sync`. */
@Composable
fun ICloudDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, onBack: () -> Unit) {
    val linking = container.iCloud
    val flow = container.iCloudFlow
    if (linking == null || flow == null) {
        LaunchedEffect(Unit) {
            navigator.close(SettingsSyncICloudRoute)
            navigator.closeTo(SettingsSyncRoute)
        }
        return
    }
    val viewModel: ICloudViewModel = viewModel(factory = ICloudViewModel.factory(container, linking, flow))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    CollectEffects(viewModel.opens) { navigator.navigate(it) }
    val context = LocalContext.current
    CollectEffects(viewModel.webPages) { context.openWebPage(it) }
    BackHandler(enabled = state.flow.isBlocking) {}
    ICloudScreen(state, viewModel, layout, onBack)
    ICloudDecisions(state, viewModel)
}

@Composable
private fun ICloudScreen(state: ICloudUiState, actions: ICloudViewModel, layout: WindowLayout, onBack: () -> Unit) {
    SettingsPaneScaffold(
        title = stringResource(R.string.sync_provider_icloud),
        screenTag = ICloudTags.SCREEN,
        layout = layout,
        onBack = onBack,
        nested = true,
        backBlockedReason = if (state.flow.isBlocking) stringResource(R.string.git_back_blocked) else null,
    ) {
        if (state.linked == null) SetUp(state, actions) else Linked(state.linked, state, actions)
    }
}

/** What to know before signing in, and the button (§3). What iCloud cannot do is said here, not after it failed. */
@Composable
private fun SetUp(state: ICloudUiState, actions: ICloudViewModel) {
    Text(
        text = stringResource(R.string.icloud_intro),
        modifier = Modifier
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
            .testTag(ICloudTags.INTRO),
        style = MaterialTheme.typography.bodyMedium,
    )
    SectionHeader(stringResource(R.string.icloud_before_header))
    Need(SnippetsIcon.Devices, R.string.icloud_need_device, ICloudTags.NEED_DEVICE)
    Need(SnippetsIcon.Key, R.string.icloud_need_sign_in, ICloudTags.NEED_SIGN_IN)
    Need(SnippetsIcon.Warning, R.string.icloud_need_adp, ICloudTags.NEED_ADP, isWarning = true)
    SnippetsButton(
        label = stringResource(if (state.isSignedIn) R.string.icloud_code_title else R.string.icloud_sign_in),
        onClick = actions::onPrimary,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact)
            .padding(top = Spacing.l)
            .testTag(ICloudTags.SIGN_IN),
        working = state.flow.isRunning,
    )
    Spacer(Modifier.height(Spacing.s))
    if (state.canChangeAccount) {
        SettingsRow(
            key = ICloudTags.OTHER_ACCOUNT, title = stringResource(R.string.icloud_action_sign_in_other),
            kind = if (state.flow.isRunning) SettingsRowKind.Disabled else SettingsRowKind.Navigation,
            tag = ICloudTags.OTHER_ACCOUNT, onClick = actions::onUseAnotherAccount,
        )
    }
    SettingsRow(
        key = ICloudTags.USE_GIT, title = stringResource(R.string.icloud_use_git),
        kind = if (state.flow.isBlocking) SettingsRowKind.Disabled else SettingsRowKind.Navigation,
        tag = ICloudTags.USE_GIT, onClick = actions::onUseGit,
    )
    StatusArea(state, actions)
}

@Composable
private fun Need(icon: SnippetsIcon, text: Int, tag: String, isWarning: Boolean = false) = Row(
    modifier = Modifier
        .fillMaxWidth()
        .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
        .semantics(mergeDescendants = true) { }
        .testTag(tag),
    verticalAlignment = Alignment.Top,
) {
    Glyph(icon, contentDescription = null, tint = if (isWarning) SnippetsTheme.colors.warning else MaterialTheme.colorScheme.onSurfaceVariant, size = Dimens.settingsRowIcon)
    Spacer(Modifier.width(Dimens.settingsRowIconGap))
    Text(stringResource(text), style = MaterialTheme.typography.bodyMedium)
}

/** What is linked in two lines, the one thing to do, and the rest as plain rows (§7). */
@Composable
private fun Linked(linked: ICloudLinkedUi, state: ICloudUiState, actions: ICloudViewModel) {
    val colors = MaterialTheme.colorScheme
    val isBusy = state.flow.isBlocking

    @Composable
    fun Row(tag: String, title: Int, onClick: () -> Unit, kind: SettingsRowKind = SettingsRowKind.Navigation, working: Boolean = false) = SettingsRow(
        key = tag, title = stringResource(title), kind = if (isBusy) SettingsRowKind.Disabled else kind, working = working, tag = tag, onClick = onClick,
    )
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
            .testTag(ICloudTags.SUMMARY),
    ) {
        Text(
            stringResource(R.string.icloud_linked), modifier = Modifier.testTag(ICloudTags.SUMMARY_STATE),
            style = SnippetsPageStyles.rowName,
        )
        val card = state.card?.takeIf { state.isCardTheStatus }
        if (card != null) {
            StandingProblem(card, actions, Modifier.padding(vertical = Spacing.s), hasActions = false)
        } else {
            Text(
                text = linked.status.resolve(),
                modifier = Modifier
                    .testTag(ICloudTags.SUMMARY_SYNC)
                    .semantics { liveRegion = LiveRegionMode.Polite },
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        if (linked.isVaultMissing) {
            Text(
                linked.vault.resolve(),
                modifier = Modifier
                    .padding(top = Spacing.s)
                    .testTag(ICloudTags.SUMMARY_VAULT),
                style = MaterialTheme.typography.bodyMedium,
            )
        }
    }
    if (linked.needsSignIn) {
        SnippetsButton(
            label = stringResource(R.string.icloud_sign_in_again),
            onClick = actions::onSignInAgain,
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s)
                .testTag(ICloudTags.SIGN_IN_AGAIN),
            working = state.flow.isRunning,
        )
    }
    // Without a sign-in there is nothing to sync yet: the button above is the thing to do.
    val main = if (linked.needsSignIn) SettingsRowKind.Navigation else SettingsRowKind.Action
    if (linked.isActive) {
        Row(ICloudTags.SYNC_NOW, R.string.sync_action_sync_now, actions::onSyncNow, main, working = linked.isSyncing)
    } else {
        Row(ICloudTags.SWITCH, R.string.dialog_switch_confirm, actions::onSwitch, main)
    }
    SettingsGroupSpace()
    if (!linked.needsSignIn) Row(ICloudTags.SIGN_IN_AGAIN, R.string.icloud_sign_in_again, actions::onSignInAgain)
    Row(ICloudTags.RELINK, R.string.icloud_relink, actions::onRelink)
    Row(ICloudTags.UNLINK, R.string.icloud_unlink, actions::onUnlink, SettingsRowKind.Destructive)
    Column(modifier = Modifier.padding(horizontal = Dimens.marginCompact, vertical = Spacing.l)) {
        if (!linked.isVaultMissing) Footnote(linked.vault.resolve(), Modifier.testTag(ICloudTags.SUMMARY_VAULT))
        Footnote(stringResource(R.string.icloud_footer))
    }
    StatusArea(state, actions)
}

@Composable
private fun StatusArea(state: ICloudUiState, actions: ICloudViewModel) = Column(
    modifier = Modifier
        .bringIntoViewWhen(state.flow.isBlocking, state.flow.outcome, state.flow.problem)
        .focusAfterBrowser(state.flow.isBrowserOpen)
        .testTag(ICloudTags.STATUS_AREA)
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
                .testTag(ICloudTags.STATUS)
                .semantics { liveRegion = LiveRegionMode.Polite },
            style = MaterialTheme.typography.bodyMedium,
        )
    }
    state.card?.takeIf { !state.isCardTheStatus }?.let { StandingProblem(it, actions) }
}

/** @param hasActions Without them the screen has a button of its own for what [card] asks. */
@Composable
private fun StandingProblem(card: ICloudCardUi, actions: ICloudViewModel, modifier: Modifier = Modifier, hasActions: Boolean = true) {
    val offered = if (hasActions) card.actions else emptyList()
    ProblemCard(
        problem = ProblemUi(
            code = card.code,
            title = card.title.resolve(),
            message = card.message.resolve(),
            severity = card.severity,
            primaryAction = offered.getOrNull(0)?.let { stringResource(it.label) },
            secondaryAction = offered.getOrNull(1)?.let { stringResource(it.label) },
            tertiaryAction = offered.getOrNull(2)?.let { stringResource(it.label) },
        ),
        tagArea = ICloudTags.AREA,
        onCopyCode = { actions.onCopyCode(card.code) },
        modifier = modifier,
        onPrimaryAction = { offered.getOrNull(0)?.let(actions::onCardAction) },
        onSecondaryAction = { offered.getOrNull(1)?.let(actions::onCardAction) },
        onTertiaryAction = { offered.getOrNull(2)?.let(actions::onCardAction) },
    )
}

/** Coming back from Apple's page (§10): a screen reader goes on at the status, not at the top of the screen. */
@Composable
private fun Modifier.focusAfterBrowser(isBrowserOpen: Boolean): Modifier {
    val focus = remember { FocusRequester() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var wasOpen by remember { mutableStateOf(isBrowserOpen) }
    LaunchedEffect(isBrowserOpen) {
        if (wasOpen && !isBrowserOpen) lifecycle.withResumed { focus.requestFocus() }
        wasOpen = isBrowserOpen
    }
    return focusRequester(focus).focusable()
}

@Composable
private fun ICloudDecisions(state: ICloudUiState, actions: ICloudViewModel) {
    val onAnswer = actions::onAnswer
    when (val decision = state.flow.decision) {
        null -> Unit
        is ICloudDecision.LinkCode -> LinkCodeDialog(
            decision, state.canChangeAccount, canScan = actions.canScan, symbols = actions.code, onChange = actions::onCodeChange, onAnswer = onAnswer,
        )
        is ICloudDecision.MoveVault -> ConfirmDialog(
            tag = ICloudTags.DIALOG_MOVE_VAULT,
            title = stringResource(R.string.icloud_move_title),
            paragraphs = listOf(pluralStringResource(R.plurals.icloud_move_message, decision.secureCount, decision.secureCount)),
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = { onAnswer(ICloudAnswer.Dismiss) },
            confirmLabel = stringResource(R.string.icloud_move_confirm),
            onConfirm = { onAnswer(ICloudAnswer.Confirm) },
        )
        ICloudDecision.Unlink -> ConfirmDialog(
            tag = ICloudTags.DIALOG_UNLINK,
            title = stringResource(R.string.icloud_unlink_title),
            paragraphs = listOf(stringResource(R.string.icloud_unlink_message)),
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = { onAnswer(ICloudAnswer.Dismiss) },
            confirmLabel = stringResource(R.string.icloud_unlink_confirm),
            onConfirm = { onAnswer(ICloudAnswer.Confirm) },
            destructive = true,
        )
    }
}

/**
 * ICLOUD-LINK-CODE (§5). With a scanner, scanning comes first and typing second. What is in the field
 * ([symbols]) lives in [ICloudFlow] and is never saved.
 *
 * @param hasLargeButton The button above the field besides the one in it. For `LinkCodePicturesTest`.
 */
@Composable
internal fun LinkCodeDialog(
    decision: ICloudDecision.LinkCode,
    canChangeAccount: Boolean,
    canScan: Boolean,
    symbols: String,
    hasLargeButton: Boolean = true,
    onChange: (String) -> Unit,
    onAnswer: (ICloudAnswer) -> Unit,
) {
    var problem by remember(decision) { mutableStateOf(decision.problem) }
    val haptics = rememberSnippetsHaptics()
    val hasInput = symbols.isNotEmpty()
    val change = { text: String ->
        onChange(text)
        problem = null
    }
    val submit = { if (hasInput && !decision.isChecking) onAnswer(ICloudAnswer.Code(CodeFormat.grouped(symbols))) }
    val scan = { onAnswer(ICloudAnswer.Scan) }
    val dismiss = { if (!decision.isChecking) onAnswer(ICloudAnswer.Dismiss) }
    LaunchedEffect(decision) { if (decision.problem != null) haptics.perform(SnippetsHaptic.ValidationFailed) }
    SecureWindowEffect(active = hasInput)
    FullScreenDialogHost(onDismissRequest = dismiss, secure = hasInput) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.icloud_code_title),
            onClose = dismiss,
            compact = compact,
            modifier = Modifier.testTag(ICloudTags.CODE),
            closeEnabled = !decision.isChecking,
            bottomBar = {
                SubmitButton(
                    label = stringResource(R.string.icloud_code_submit), compact = compact, tag = ICloudTags.CODE_SUBMIT,
                    enabled = hasInput, working = decision.isChecking, onClick = submit,
                )
            },
        ) {
            Spacer(Modifier.height(Spacing.s))
            Text(stringResource(if (canScan) R.string.icloud_code_body_scan else R.string.icloud_code_body), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(Spacing.xl))
            if (canScan && hasLargeButton) {
                SnippetsButton(
                    label = stringResource(R.string.icloud_code_scan),
                    onClick = scan,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag(ICloudTags.CODE_SCAN),
                    // One filled button at a time: with something in the field that is `Link`.
                    level = if (hasInput) ButtonLevel.Secondary else ButtonLevel.Primary,
                    icon = SnippetsIcon.QrCodeScanner,
                    enabled = !decision.isChecking,
                )
                Spacer(Modifier.height(Spacing.xl))
            }
            CodeField(
                value = symbols,
                onValueChange = change,
                caption = stringResource(if (canScan) R.string.icloud_code_caption_scan else R.string.icloud_code_caption),
                modifier = Modifier.bringIntoViewWhen(problem),
                expectedLength = RecoveryKey.CHARACTER_COUNT,
                onPasteClick = rememberClipboardPaste(change),
                tag = ICloudTags.CODE_FIELD,
                placeholder = stringResource(R.string.git_code_entry_placeholder),
                errorText = problem?.let { ICloudText.codeProblem(it).resolve() },
                enabled = !decision.isChecking,
                keyboardActions = KeyboardActions(onDone = { submit() }),
                leadingAction = if (canScan) {
                    {
                        SnippetsIconButton(
                            icon = SnippetsIcon.QrCodeScanner,
                            contentDescription = stringResource(R.string.icloud_code_scan),
                            onClick = scan,
                            tag = ICloudTags.CODE_FIELD_SCAN,
                            enabled = !decision.isChecking,
                            tint = MaterialTheme.colorScheme.primary,
                        )
                    }
                } else {
                    null
                },
            )
            if (canChangeAccount && (problem == ICloudError.CodeOtherAccount || problem == ICloudError.CodeMissing)) {
                SnippetsButton(
                    label = stringResource(R.string.icloud_action_sign_in_other),
                    onClick = { onAnswer(ICloudAnswer.SignInAgain) },
                    modifier = Modifier.testTag(ICloudTags.CODE_OTHER_ACCOUNT),
                    level = ButtonLevel.Tertiary,
                )
            }
            if (!canScan) {
                Spacer(Modifier.height(Spacing.m))
                Text(
                    stringResource(R.string.icloud_code_qr), color = MaterialTheme.colorScheme.onSurfaceVariant,
                    style = MaterialTheme.typography.bodySmall,
                )
            }
        }
    }
}
