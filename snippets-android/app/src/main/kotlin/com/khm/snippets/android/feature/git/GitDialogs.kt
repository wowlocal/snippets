package com.khm.snippets.android.feature.git

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.feature.transfer.SubmitButton
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.ui.components.ButtonLevel
import com.khm.snippets.android.ui.components.CodeField
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.FullScreenDialogScaffold
import com.khm.snippets.android.ui.components.SecretBlock
import com.khm.snippets.android.ui.components.SnippetsButton
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.components.bringIntoViewWhen
import com.khm.snippets.android.ui.components.rememberClipboardPaste
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.CodeFormat
import com.khm.snippets.android.ui.model.SecretVariant
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.git.GitHostGuide

/** The question an operation is waiting on, if any (screens-git.md §4 to §8). */
@Composable
internal fun GitDecisions(decision: GitDecision?, onAnswer: (GitAnswer) -> Unit) {
    @Composable
    fun Confirm(
        tag: String,
        title: Int,
        vararg messages: Int,
        confirm: String? = null,
        dismiss: Int = R.string.action_cancel,
        neutral: Int? = null,
        destructive: Boolean = false,
    ) = ConfirmDialog(
        tag = tag,
        title = stringResource(title),
        paragraphs = messages.map { stringResource(it) },
        dismissLabel = stringResource(dismiss),
        onDismiss = { onAnswer(GitAnswer.Dismiss) },
        confirmLabel = confirm,
        onConfirm = { onAnswer(GitAnswer.Confirm) },
        neutralLabel = neutral?.let { stringResource(it) },
        onNeutral = { onAnswer(GitAnswer.Alternative) },
        destructive = destructive,
    )
    when (decision) {
        null -> Unit
        is GitDecision.HostKey -> HostKeyDialog(decision, onAnswer)
        is GitDecision.CodeEntry -> CodeEntryDialog(decision, onAnswer)
        GitDecision.ForeignBranch -> Confirm(
            GitTags.DIALOG_FOREIGN_BRANCH, R.string.git_foreign_branch_title, R.string.git_foreign_branch_message,
            confirm = stringResource(R.string.git_foreign_branch_confirm, GitHostGuide.SUGGESTED_BRANCH),
        )
        GitDecision.ChooseMode -> Confirm(
            GitTags.DIALOG_MODE, R.string.git_mode_title, R.string.git_mode_message,
            confirm = stringResource(R.string.git_mode_create), neutral = R.string.git_mode_plain,
        )
        GitDecision.ConfirmPlainText -> Confirm(
            GitTags.DIALOG_PLAIN_CONFIRM, R.string.git_plain_confirm_title, R.string.git_plain_confirm_message,
            confirm = stringResource(R.string.git_plain_confirm_create), dismiss = R.string.action_back,
        )
        GitDecision.PublicRepository -> Confirm(
            GitTags.DIALOG_PUBLIC, R.string.git_public_title, R.string.git_public_message, dismiss = R.string.action_ok,
        )
        GitDecision.VisibilityUnknown -> Confirm(
            GitTags.DIALOG_VISIBILITY_UNKNOWN, R.string.git_visibility_unknown_title, R.string.git_visibility_unknown_message,
            confirm = stringResource(R.string.git_visibility_unknown_confirm), destructive = true,
        )
        GitDecision.JoinPlainText -> Confirm(
            GitTags.DIALOG_JOIN_PLAIN, R.string.git_join_plain_title, R.string.git_join_plain_message,
            confirm = stringResource(R.string.git_join_plain_confirm),
        )
        GitDecision.ReplacedLibrary -> Confirm(
            GitTags.DIALOG_REPLACEMENT, R.string.git_replacement_title, R.string.git_replacement_message,
            confirm = stringResource(R.string.git_replacement_confirm),
        )
        is GitDecision.NewCode -> Confirm(
            GitTags.DIALOG_NEW_CODE, R.string.git_new_code_title,
            if (decision.isActive) R.string.git_new_code_message_active else R.string.git_new_code_message_inactive,
            confirm = stringResource(R.string.git_new_code_confirm),
        )
        GitDecision.ReplaceKeys -> Confirm(
            GitTags.DIALOG_REPLACE_KEYS, R.string.git_replace_keys_title, R.string.git_replace_keys_message, R.string.git_replace_keys_history,
            confirm = stringResource(R.string.git_replace_keys_confirm), destructive = true,
        )
        is GitDecision.Remove -> Confirm(
            GitTags.DIALOG_REMOVE, R.string.git_remove_title,
            if (decision.hasLibraryKey) R.string.git_remove_message else R.string.git_remove_message_no_key,
            confirm = stringResource(R.string.git_remove_confirm), destructive = true,
        )
    }
}

/** GIT-HOSTKEY-* (screens-git.md §5). A key is only ever trusted by the button. */
@Composable
private fun HostKeyDialog(decision: GitDecision.HostKey, onAnswer: (GitAnswer) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val isChanged = decision.kind == HostKeyKind.Changed
    val dismiss = { onAnswer(GitAnswer.Dismiss) }
    FullScreenDialogHost(onDismissRequest = dismiss) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(if (isChanged) R.string.git_host_key_changed_title else R.string.git_host_key_title),
            onClose = dismiss,
            compact = compact,
            modifier = Modifier
                .testTag(GitTags.HOST_KEY)
                .semantics { stateDescription = decision.kind.tag },
            closeDescription = stringResource(R.string.action_cancel),
            bottomBar = {
                HostKeyButtons(isChanged, onCancel = dismiss, onTrust = { onAnswer(GitAnswer.Confirm) })
            },
        ) {
            Spacer(Modifier.height(Spacing.s))
            Row(verticalAlignment = Alignment.Top) {
                if (isChanged) {
                    Glyph(SnippetsIcon.Warning, contentDescription = null, tint = colors.error)
                    Spacer(Modifier.width(Spacing.s))
                }
                Text(
                    text = when (decision.kind) {
                        HostKeyKind.Published -> stringResource(
                            if (decision.isListLost) R.string.git_host_key_lost_published else R.string.git_host_key_published,
                            decision.host, decision.publisher.orEmpty(),
                        )
                        HostKeyKind.New ->
                            stringResource(if (decision.isListLost) R.string.git_host_key_lost_new else R.string.git_host_key_new, decision.host)
                        HostKeyKind.Changed -> stringResource(R.string.git_host_key_changed, decision.host)
                    },
                    modifier = Modifier.testTag(GitTags.HOST_KEY_MESSAGE),
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
            Spacer(Modifier.height(Spacing.l))
            if (isChanged) Caption(stringResource(R.string.git_host_key_presented))
            Caption(stringResource(R.string.git_host_key_type, decision.keyType), Modifier.testTag(GitTags.HOST_KEY_TYPE))
            Spacer(Modifier.height(Spacing.xs))
            SecretBlock(decision.fingerprint, Modifier.testTag(GitTags.HOST_KEY_FINGERPRINT), SecretVariant.Fingerprint)
            if (decision.previousFingerprint != null) {
                Spacer(Modifier.height(Spacing.l))
                Caption(stringResource(R.string.git_host_key_previous))
                Spacer(Modifier.height(Spacing.xs))
                SecretBlock(decision.previousFingerprint, Modifier.testTag(GitTags.HOST_KEY_PREVIOUS), SecretVariant.Fingerprint)
            }
            Spacer(Modifier.height(Spacing.l))
            when (decision.kind) {
                HostKeyKind.Published -> Row(modifier = Modifier.testTag(GitTags.HOST_KEY_MATCH).semantics(mergeDescendants = true) { }) {
                    Glyph(SnippetsIcon.Check, contentDescription = null, tint = SnippetsTheme.colors.success)
                    Spacer(Modifier.width(Spacing.s))
                    Text(stringResource(R.string.git_host_key_match, decision.publisher.orEmpty()), style = MaterialTheme.typography.bodyMedium)
                }
                HostKeyKind.New -> Note(stringResource(R.string.git_host_key_new_note))
                HostKeyKind.Changed -> Note(stringResource(R.string.git_host_key_changed_note))
            }
        }
    }
}

/** Side by side, or at a large font one above the other with the prominent one on top. */
@Composable
private fun HostKeyButtons(isChanged: Boolean, onCancel: () -> Unit, onTrust: () -> Unit) {
    @Composable
    fun Cancel(modifier: Modifier = Modifier) = SnippetsButton(
        label = stringResource(R.string.action_cancel), onClick = onCancel, modifier = modifier.testTag(GitTags.HOST_KEY_CANCEL),
        // Refusing a changed key is the safe choice, so it is the prominent one.
        level = if (isChanged) ButtonLevel.Primary else ButtonLevel.Peer,
    )

    @Composable
    fun Trust(modifier: Modifier = Modifier) = SnippetsButton(
        label = stringResource(if (isChanged) R.string.git_host_key_trust_new else R.string.git_host_key_trust),
        onClick = onTrust,
        modifier = modifier.testTag(GitTags.HOST_KEY_TRUST),
        level = if (isChanged) ButtonLevel.Tertiary else ButtonLevel.Primary,
        destructive = isChanged,
    )
    if (LocalDensity.current.fontScale >= Dimens.largeFontScale) {
        Column(modifier = Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Spacing.s)) {
            val whole = Modifier.fillMaxWidth()
            if (isChanged) {
                Cancel(whole)
                Trust(whole)
            } else {
                Trust(whole)
                Cancel(whole)
            }
        }
    } else {
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Cancel()
            Spacer(Modifier.width(Spacing.s))
            Trust()
        }
    }
}

@Composable
private fun Caption(text: String, modifier: Modifier = Modifier) =
    Text(text, modifier = modifier, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.labelLarge)

@Composable
private fun Note(text: String) = Text(text, modifier = Modifier.testTag(GitTags.HOST_KEY_NOTE), style = MaterialTheme.typography.bodyMedium)

/** GIT-CODE-ENTRY (screens-git.md §6). What is typed lives in this composition and is never saved. */
@Composable
private fun CodeEntryDialog(decision: GitDecision.CodeEntry, onAnswer: (GitAnswer) -> Unit) {
    var symbols by remember { mutableStateOf("") }
    // The problem is about the code as it was: it goes with the first change.
    var problem by remember(decision.problem) { mutableStateOf(decision.problem) }
    val haptics = rememberSnippetsHaptics()
    val hasInput = symbols.isNotEmpty()
    val change = { text: String ->
        symbols = CodeFormat.sanitize(text)
        problem = null
    }
    val submit = { if (hasInput && !decision.isChecking) onAnswer(GitAnswer.Code(CodeFormat.grouped(symbols))) }
    val dismiss = { if (!decision.isChecking) onAnswer(GitAnswer.Dismiss) }
    LaunchedEffect(decision.problem) { if (decision.problem != null) haptics.perform(SnippetsHaptic.ValidationFailed) }
    SecureWindowEffect(active = hasInput)
    FullScreenDialogHost(onDismissRequest = dismiss, secure = hasInput) { compact ->
        FullScreenDialogScaffold(
            title = stringResource(R.string.git_code_entry_title),
            onClose = dismiss,
            compact = compact,
            modifier = Modifier.testTag(GitTags.CODE_ENTRY),
            closeEnabled = !decision.isChecking,
            closeDescription = stringResource(R.string.action_cancel),
            bottomBar = {
                SubmitButton(
                    label = stringResource(R.string.git_code_entry_submit), compact = compact, tag = GitTags.CODE_ENTRY_SUBMIT,
                    enabled = hasInput, working = decision.isChecking, onClick = submit,
                )
            },
        ) {
            Spacer(Modifier.height(Spacing.s))
            Text(stringResource(R.string.git_code_entry_body), style = MaterialTheme.typography.bodyLarge)
            Spacer(Modifier.height(Spacing.xs))
            Text(
                stringResource(R.string.git_code_entry_where), color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(Modifier.height(Spacing.xl))
            CodeField(
                value = symbols,
                onValueChange = change,
                caption = stringResource(R.string.git_code_entry_caption),
                modifier = Modifier.bringIntoViewWhen(problem),
                expectedLength = RecoveryKey.CHARACTER_COUNT,
                onPasteClick = rememberClipboardPaste(change),
                tag = GitTags.CODE_ENTRY_FIELD,
                placeholder = stringResource(R.string.git_code_entry_placeholder),
                errorText = problem?.resolve(),
                enabled = !decision.isChecking,
                keyboardActions = KeyboardActions(onDone = { submit() }),
            )
        }
    }
}
