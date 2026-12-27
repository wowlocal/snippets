package com.khm.snippets.android.feature.cloud

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.SecretBlock
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.SecretVariant
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.Spacing
import com.khm.snippets.core.cloud.CloudApproval
import com.khm.snippets.core.cloud.CloudLibraryOption
import com.khm.snippets.core.cloud.CloudProblem
import kotlinx.coroutines.delay

/** Whatever [CloudFlow] asks or shows, over the account screen. */
@Composable
internal fun CloudOverlays(state: CloudUiState, viewModel: CloudViewModel) {
    val shown = state.flow.overlay
    // What a button of this overlay sends says which one it was on.
    val answer: (CloudAnswer) -> Unit = { if (shown != null) viewModel.onAnswer(shown, it) }
    val isWorking = state.flow.isWorking
    val unsavedKey = if (state.isAccountKeyUnsaved) stringResource(R.string.cloud_disconnect_key_unsaved) else null
    when (val overlay = shown) {
        null -> Unit
        is CloudOverlay.Choose -> ChooseSignIn(overlay, isWorking, answer)
        is CloudOverlay.EnterKey -> EnterAccountKey(overlay, isWorking, viewModel.epochSeconds, answer)
        is CloudOverlay.SaveKey -> SaveAccountKey(overlay, viewModel::onCopySecret, answer)
        is CloudOverlay.SignInRequest -> SignInRequest(overlay, viewModel.epochSeconds, viewModel::onCopySecret, answer)
        CloudOverlay.Unlock -> UnlockSheet(state.canScan, answer)
        CloudOverlay.Neither -> Notice(CloudTags.DIALOG_NEITHER, R.string.cloud_neither_title, R.string.cloud_neither_message, answer, R.string.cloud_neither_confirm)
        is CloudOverlay.Pairing -> PairingScreen(overlay, viewModel.epochSeconds, viewModel::onCopySecret, answer)
        is CloudOverlay.EnterKit -> EnterKit(overlay, state.overlayCard, isWorking, state.canScan, viewModel::onCopyCode, answer)
        is CloudOverlay.NoCamera -> NoCameraDialog(overlay.isForKit, answer)
        CloudOverlay.Paste -> PasteInvitation(answer)
        is CloudOverlay.Approve -> ApproveDialog(overlay.approval, answer)
        is CloudOverlay.ShowKit -> ShowKit(overlay, viewModel::onCopySecret, viewModel::onShareKit, answer)
        is CloudOverlay.CheckKit -> CheckKit(overlay, isWorking, answer)
        is CloudOverlay.ShowKey -> ShowAccountKey(overlay, viewModel::onCopySecret, answer)
        CloudOverlay.KeyElsewhere -> Notice(DIALOG_ERROR, R.string.cloud_key_title, R.string.cloud_key_elsewhere, answer)
        CloudOverlay.Interrupted -> Question(
            CloudTags.DIALOG_INTERRUPTED, R.string.cloud_interrupted_title, listOf(stringResource(R.string.cloud_interrupted_message)),
            R.string.cloud_interrupted_confirm, answer, dismiss = R.string.action_not_now,
        )
        CloudOverlay.Unverified -> Question(
            CloudTags.DIALOG_UNVERIFIED, R.string.cloud_unverified_title, listOf(stringResource(R.string.cloud_unverified_message)),
            R.string.cloud_unverified_confirm, answer, dismiss = R.string.action_not_now,
        )
        is CloudOverlay.ChangeAccount -> Question(
            CloudTags.DIALOG_CHANGE_ACCOUNT, R.string.cloud_change_account_title,
            listOfNotNull(
                overlay.libraryId?.let { stringResource(R.string.cloud_change_account_current, it) },
                stringResource(R.string.cloud_change_account_message),
                unsavedKey,
            ),
            R.string.cloud_change_account_confirm, answer,
        )
        CloudOverlay.NoOtherLibrary -> Notice(DIALOG_ERROR, R.string.cloud_library, R.string.cloud_choice_only, answer)
        CloudOverlay.Disconnect -> Question(
            CloudTags.DIALOG_DISCONNECT, R.string.cloud_disconnect_title,
            listOfNotNull(
                stringResource(R.string.cloud_disconnect_message),
                unsavedKey,
                state.kit?.let { stringResource(R.string.cloud_disconnect_kit, it.resolve()) },
            ),
            R.string.cloud_disconnect_confirm, answer, isDestructive = true,
        )
        is CloudOverlay.DisconnectAnyway -> DisconnectAnyway(overlay, answer)
        CloudOverlay.Reset -> Question(
            CloudTags.DIALOG_RESET, R.string.cloud_reset_title, listOf(stringResource(R.string.cloud_reset_message)),
            R.string.cloud_reset_confirm, answer, isDestructive = true,
        )
        CloudOverlay.ResetFailed -> Notice(DIALOG_ERROR, R.string.cloud_reset_failed, R.string.cloud_error_other, answer)
        CloudOverlay.ScreenLockRequired -> AppDialogHost(
            AppDialog.ScreenLockRequired, onConfirm = { answer(CloudAnswer.Confirm) }, onDismiss = { answer(CloudAnswer.Dismiss) },
        )
    }
    state.flow.choice?.let { choice -> LibraryChoice(choice) { viewModel.onChoose(choice, it) } }
}

private const val DIALOG_ERROR = "dialog.error"

@Composable
private fun Question(
    tag: String,
    title: Int,
    paragraphs: List<String>,
    confirm: Int,
    onAnswer: (CloudAnswer) -> Unit,
    dismiss: Int = R.string.action_cancel,
    isDestructive: Boolean = false,
    canConfirm: Boolean = true,
) = ConfirmDialog(
    tag = tag, title = stringResource(title), dismissLabel = stringResource(dismiss),
    onDismiss = { onAnswer(CloudAnswer.Dismiss) }, confirmLabel = stringResource(confirm), onConfirm = { onAnswer(CloudAnswer.Confirm) },
    destructive = isDestructive, mergeContent = true, confirmEnabled = canConfirm,
) {
    paragraphs.forEach { Text(it) }
}

/**
 * What a library may lose, and only after the first question. The button stands where that of the
 * first one was, so it takes no tap before there was time to see that this is another question.
 */
@Composable
private fun DisconnectAnyway(overlay: CloudOverlay.DisconnectAnyway, onAnswer: (CloudAnswer) -> Unit) {
    var canConfirm by remember(overlay) { mutableStateOf(false) }
    LaunchedEffect(overlay) {
        delay(CONFIRM_DELAY_MILLIS)
        canConfirm = true
    }
    val library = overlay.libraryId.orEmpty()
    Question(
        CloudTags.DIALOG_DISCONNECT_ANYWAY,
        if (overlay.isSwitch) R.string.cloud_switch_anyway_title else R.string.cloud_disconnect_anyway_title,
        buildList {
            if (overlay.isGone) add(stringResource(R.string.cloud_disconnect_anyway_gone, library))
            if (overlay.isRefused) add(stringResource(R.string.cloud_disconnect_anyway_refused, library))
            // The kit of a library that is gone is one that cannot be checked: the sentence above says so.
            if (!overlay.isGone || overlay.reason != CloudProblem.KIT_CHANGED) add(stringResource(CloudText.loss(overlay.reason, overlay.hasKit), library))
            overlay.others.forEach { add(stringResource(R.string.cloud_disconnect_anyway_unfinished, it)) }
            // With a saved kit it can be, so only what stays is said.
            val hasSavedKit = overlay.reason == CloudProblem.KIT_UNCONFIRMED && overlay.others.isEmpty()
            add(stringResource(if (hasSavedKit) R.string.cloud_disconnect_anyway_stays else R.string.cloud_disconnect_anyway_message))
        },
        if (overlay.isSwitch) R.string.cloud_switch_anyway_confirm else R.string.cloud_disconnect_anyway_confirm, onAnswer, isDestructive = true, canConfirm = canConfirm,
    )
}

private const val CONFIRM_DELAY_MILLIS = 1_000L

@Composable
private fun Notice(tag: String, title: Int, message: Int, onAnswer: (CloudAnswer) -> Unit, button: Int = R.string.action_ok) = ConfirmDialog(
    tag = tag, title = stringResource(title), paragraphs = listOf(stringResource(message)), dismissLabel = stringResource(button),
    onDismiss = { onAnswer(CloudAnswer.Dismiss) },
)

/** There is always the way without a camera (§7). */
@Composable
internal fun NoCameraDialog(isForKit: Boolean, onAnswer: (CloudAnswer) -> Unit) = Question(
    DIALOG_ERROR, R.string.cloud_camera_title,
    listOf(stringResource(if (isForKit) R.string.cloud_camera_kit else R.string.cloud_camera_device)),
    if (isForKit) R.string.cloud_unlock_code else R.string.cloud_action_paste_invitation, onAnswer, dismiss = R.string.action_ok,
)

/** CLOUD-APPROVE (§8): what this shows has to be the same on the other device. */
@Composable
private fun ApproveDialog(approval: CloudApproval, onAnswer: (CloudAnswer) -> Unit) {
    val isPairing = approval.kind == CloudApproval.Kind.PAIRING
    SecureWindowEffect(active = true)
    ConfirmDialog(
        tag = CloudTags.DIALOG_APPROVE,
        title = stringResource(if (isPairing) R.string.cloud_approve_title else R.string.cloud_approve_sign_in_title),
        dismissLabel = stringResource(R.string.action_cancel),
        onDismiss = { onAnswer(CloudAnswer.Dismiss) },
        confirmLabel = stringResource(R.string.cloud_approve_confirm, approval.confirmationCode),
        onConfirm = { onAnswer(CloudAnswer.Confirm) },
        showsSecret = true,
    ) {
        SecretBlock(approval.confirmationCode, Modifier.testTag(CloudTags.APPROVE_CODE), SecretVariant.Comparison)
        Text(stringResource(R.string.cloud_approve_code, approval.confirmationCode))
        Text(stringResource(if (isPairing) R.string.cloud_approve_message else R.string.cloud_approve_sign_in_message))
    }
}

/** CLOUD-LIBRARY-CHOICE (§10.5). */
@Composable
private fun LibraryChoice(choice: CloudChoice, onChoose: (CloudLibraryChoice) -> Unit) {
    val switchTo = choice.switchTo
    if (switchTo != null) {
        ConfirmDialog(
            tag = CloudTags.LIBRARY_CHOICE,
            title = stringResource(R.string.cloud_choice_switch_title),
            paragraphs = listOf(
                stringResource(R.string.cloud_choice_switch_ids, choice.current?.displayId.orEmpty(), switchTo.displayId),
                stringResource(R.string.cloud_choice_switch_message),
            ),
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = { onChoose(null) },
            confirmLabel = stringResource(R.string.cloud_choice_confirm),
            onConfirm = { onChoose(switchTo.id) },
        )
        return
    }
    var chosen by remember(choice) { mutableStateOf<CloudLibraryOption?>(null) }
    ConfirmDialog(
        tag = CloudTags.LIBRARY_CHOICE,
        title = stringResource(R.string.cloud_choice_title),
        dismissLabel = stringResource(R.string.action_cancel),
        onDismiss = { onChoose(null) },
        confirmLabel = stringResource(R.string.cloud_choice_confirm),
        onConfirm = { chosen?.let { onChoose(it.id) } },
        confirmEnabled = chosen != null,
    ) {
        Text(stringResource(R.string.cloud_choice_message))
        Column(Modifier.selectableGroup()) {
            choice.options.forEachIndexed { index, option ->
                LibraryOption(option, isCurrent = option.id == choice.current?.id, isChosen = option == chosen, CloudTags.library(index)) { chosen = option }
            }
        }
    }
}

@Composable
private fun LibraryOption(option: CloudLibraryOption, isCurrent: Boolean, isChosen: Boolean, tag: String, onSelect: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val note = when {
        !option.isSelectable -> R.string.cloud_choice_read_only
        isCurrent -> R.string.cloud_choice_current
        else -> null
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .selectable(selected = isChosen, enabled = option.isSelectable, role = Role.RadioButton, onClick = onSelect)
            .padding(vertical = Spacing.s)
            .testTag(tag),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = isChosen, onClick = null, enabled = option.isSelectable, modifier = Modifier.padding(end = Spacing.m))
        Column {
            Text(
                text = stringResource(R.string.cloud_choice_option, option.displayId, stringResource(CloudText.role(option.role))),
                color = if (option.isSelectable) colors.onSurface else colors.onSurface.copy(alpha = DISABLED_ALPHA),
                style = MaterialTheme.typography.bodyLarge,
            )
            // Why it cannot be chosen stays readable.
            if (note != null) Text(stringResource(note), style = MaterialTheme.typography.bodyMedium)
        }
    }
}

private const val DISABLED_ALPHA = 0.38f

/** CLOUD-UNLOCK (§4). */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UnlockSheet(canScan: Boolean, onAnswer: (CloudAnswer) -> Unit) {
    val colors = MaterialTheme.colorScheme

    @Composable
    fun Option(tag: String, icon: SnippetsIcon, title: Int, answer: CloudAnswer) = ListItem(
        headlineContent = { Text(stringResource(title)) },
        modifier = Modifier
            .clickable(role = Role.Button) { onAnswer(answer) }
            .testTag(tag),
        leadingContent = { Glyph(icon, contentDescription = null, tint = colors.onSurfaceVariant) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
    ModalBottomSheet(
        onDismissRequest = { onAnswer(CloudAnswer.Dismiss) },
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
        sheetMaxWidth = Dimens.sheetMaxWidth,
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(bottom = Spacing.l)
                .testTag(CloudTags.UNLOCK),
        ) {
            Text(
                text = stringResource(R.string.cloud_unlock_title),
                modifier = Modifier
                    .padding(horizontal = Dimens.marginCompact)
                    .semantics { heading() },
                style = SnippetsPageStyles.title,
            )
            Text(
                text = stringResource(R.string.cloud_unlock_body),
                modifier = Modifier.padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
                color = colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Option(CloudTags.UNLOCK_DEVICE, SnippetsIcon.Devices, R.string.cloud_unlock_device, CloudAnswer.UseApprovedDevice)
            if (canScan) Option(CloudTags.UNLOCK_SCAN, SnippetsIcon.QrCodeScanner, R.string.cloud_unlock_scan, CloudAnswer.Scan)
            Option(CloudTags.UNLOCK_CODE, SnippetsIcon.Key, R.string.cloud_unlock_code, CloudAnswer.EnterCode)
            Option(CloudTags.UNLOCK_NEITHER, SnippetsIcon.Error, R.string.cloud_unlock_neither, CloudAnswer.HaveNeither)
        }
    }
}
