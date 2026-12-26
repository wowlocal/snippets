package com.khm.snippets.android.feature.sync

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncSwitchPhase
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.SwitchState
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.ProgressDialog
import com.khm.snippets.android.ui.components.ProgressSteps
import com.khm.snippets.android.ui.model.StepState
import com.khm.snippets.android.ui.model.StepUi
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.Dispatchers

/** ALERT-SWITCH, -PROGRESS and -ATTENTION (screens-settings-data.md §5), over whatever screen is open. */
@Composable
fun SwitchHost(container: AppContainer) {
    val switcher = container.switcher
    val state by switcher.state.collectAsStateWithLifecycle()
    val resources = LocalResources.current
    val view = LocalView.current
    LaunchedEffect(switcher, resources, view) {
        // Success is silent to the eye: the status row has it.
        switcher.finished.collect { provider ->
            @Suppress("DEPRECATION")
            view.announceForAccessibility(resources.getString(R.string.switch_done, SyncPresentation.providerName(provider).resolve(resources)))
        }
    }
    val snackbars = LocalAppSnackbars.current
    LaunchedEffect(switcher, snackbars) {
        switcher.turnOffRefused.collect { snackbars.show(SnackbarRequest(uiText(R.string.sync_turn_off_failed))) }
    }
    when (val shown = state) {
        null -> Unit
        is SwitchState.Confirm -> SwitchConfirmDialog(shown, switcher::confirm, switcher::dismiss)
        is SwitchState.Running -> SwitchProgressDialog(shown)
        is SwitchState.NeedsAttention -> {
            val status by container.sync.status.collectAsStateWithLifecycle(context = Dispatchers.Main.immediate)
            ConfirmDialog(
                tag = SyncTags.DIALOG_SWITCH_ATTENTION,
                title = stringResource(R.string.switch_attention_title),
                paragraphs = listOf(
                    stringResource(
                        R.string.switch_attention_message,
                        SyncPresentation.switchFailure(shown.error, shown.provider, status, container.timeFormatter).resolve(),
                    ),
                ),
                dismissLabel = stringResource(R.string.action_ok),
                onDismiss = switcher::dismiss,
            )
        }
    }
}

@Composable
private fun SwitchConfirmDialog(state: SwitchState.Confirm, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    val name = SyncPresentation.providerName(state.provider).resolve()
    val destination = SyncPresentation.destination(state.provider).resolve()
    val count = pluralStringResource(R.plurals.library_count, state.snippetCount, state.snippetCount)
    val from = state.from?.let { SyncPresentation.providerName(it).resolve() }
    ConfirmDialog(
        tag = SyncTags.DIALOG_SWITCH,
        title = stringResource(if (from == null) R.string.dialog_switch_start_title else R.string.switch_title, name),
        paragraphs = listOfNotNull(
            if (from == null) {
                stringResource(R.string.dialog_switch_start_message, count, destination)
            } else {
                stringResource(R.string.switch_message, count, destination, name, from)
            },
            if ((state.provider as? SyncProvider.Git)?.isPlainText == true) stringResource(R.string.dialog_switch_plain_text) else null,
        ),
        dismissLabel = stringResource(R.string.action_cancel),
        onDismiss = onDismiss,
        confirmLabel = stringResource(R.string.dialog_switch_confirm),
        onConfirm = onConfirm,
    )
}

@Composable
private fun SwitchProgressDialog(state: SwitchState.Running) {
    ProgressDialog(
        tag = SyncTags.DIALOG_SWITCH_PROGRESS,
        title = stringResource(R.string.switch_progress_title, SyncPresentation.providerName(state.provider).resolve()),
    ) {
        Column(modifier = Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Spacing.m)) {
            val phase = state.phase
            if (phase == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                Text(
                    text = stringResource(R.string.switch_no_phases),
                    modifier = Modifier
                        .testTag(SyncTags.SWITCH_NO_PHASES)
                        .semantics { liveRegion = LiveRegionMode.Polite },
                )
            } else {
                ProgressSteps(
                    SyncSwitchPhase.entries.map { step ->
                        val label = stringResource(labelOf(step))
                        when {
                            step < phase -> StepUi(label, StepState.Done)
                            step == phase -> StepUi(stringResource(R.string.switch_step_running, label), StepState.Running)
                            else -> StepUi(label, StepState.Pending)
                        }
                    },
                )
            }
        }
    }
}

private fun labelOf(phase: SyncSwitchPhase): Int = when (phase) {
    SyncSwitchPhase.CheckingDestination -> R.string.switch_step_destination
    SyncSwitchPhase.ComparingLibraries -> R.string.switch_step_comparing
    SyncSwitchPhase.UploadingChanges -> R.string.switch_step_uploading
    SyncSwitchPhase.VerifyingSync -> R.string.switch_step_verifying
}
