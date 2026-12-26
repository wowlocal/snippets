package com.khm.snippets.android.feature.transfer

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.ImeAction
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.requestFocusIfAttached
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.FullScreenDialogScaffold
import com.khm.snippets.android.ui.components.PasswordField
import com.khm.snippets.android.ui.components.SnippetsButton
import com.khm.snippets.android.ui.theme.Dimens
import kotlinx.coroutines.android.awaitFrame

/** `backup/new-password` (screens-settings-data.md §10.1). */
@Composable
fun NewBackupPasswordDialog(
    includesSecure: Boolean,
    password: String,
    confirmation: String,
    showsMismatch: Boolean,
    canSubmit: Boolean,
    onPasswordChange: (String) -> Unit,
    onConfirmationChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
) {
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = onClose, secure = true) { compact ->
        var passwordVisible by remember { mutableStateOf(false) }
        var confirmationVisible by remember { mutableStateOf(false) }
        val firstFocus = remember { FocusRequester() }
        val confirmFocus = remember { FocusRequester() }
        FullScreenDialogScaffold(
            title = stringResource(R.string.backup_new_title),
            onClose = onClose,
            compact = compact,
            modifier = Modifier.testTag(TransferTags.NEW_PASSWORD_SCREEN),
            bottomBar = { SubmitButton(stringResource(R.string.backup_new_submit), compact, TransferTags.SUBMIT, enabled = canSubmit, onClick = onSubmit) },
        ) {
            DialogBody(stringResource(if (includesSecure) R.string.backup_new_body_secure else R.string.backup_new_body))
            PasswordField(
                value = password,
                onValueChange = onPasswordChange,
                caption = stringResource(R.string.backup_password_caption),
                passwordVisible = passwordVisible,
                onPasswordVisibleChange = { passwordVisible = it },
                modifier = Modifier.focusRequester(firstFocus),
                tag = TransferTags.PASSWORD,
                supportingText = stringResource(R.string.backup_password_rule),
                isNewPassword = true,
                imeAction = ImeAction.Next,
                keyboardActions = KeyboardActions(onNext = { confirmFocus.requestFocusIfAttached() }),
            )
            Spacer(Modifier.height(Dimens.fieldGap))
            PasswordField(
                value = confirmation,
                onValueChange = onConfirmationChange,
                caption = stringResource(R.string.backup_confirm_caption),
                passwordVisible = confirmationVisible,
                onPasswordVisibleChange = { confirmationVisible = it },
                modifier = Modifier.focusRequester(confirmFocus),
                tag = TransferTags.CONFIRM,
                errorText = if (showsMismatch) stringResource(R.string.backup_mismatch) else null,
                isNewPassword = true,
                keyboardActions = KeyboardActions(onDone = { if (canSubmit) onSubmit() }),
            )
        }
        FocusWhenShown(firstFocus)
    }
}

/**
 * `backup/open-password` (screens-settings-data.md §10.2). A wrong password keeps the dialog and
 * its text; while the backup opens, back and `X` are blocked.
 *
 * @param selectAll Grows whenever the text is to be selected, so typing replaces it.
 */
@Composable
fun OpenBackupPasswordDialog(
    password: String,
    working: Boolean,
    error: String?,
    selectAll: Int,
    onPasswordChange: (String) -> Unit,
    onSubmit: () -> Unit,
    onClose: () -> Unit,
) {
    SecureWindowEffect(active = true)
    FullScreenDialogHost(onDismissRequest = { if (!working) onClose() }, secure = true) { compact ->
        var visible by remember { mutableStateOf(false) }
        val focus = remember { FocusRequester() }
        FullScreenDialogScaffold(
            title = stringResource(R.string.backup_open_title),
            onClose = onClose,
            compact = compact,
            modifier = Modifier.testTag(TransferTags.OPEN_PASSWORD_SCREEN),
            closeEnabled = !working,
            bottomBar = {
                SubmitButton(
                    label = stringResource(R.string.backup_open_submit),
                    compact = compact,
                    tag = TransferTags.OPEN_SUBMIT,
                    enabled = password.isNotEmpty(),
                    working = working,
                    onClick = onSubmit,
                )
            },
        ) {
            DialogBody(stringResource(R.string.backup_open_body))
            PasswordField(
                value = password,
                onValueChange = onPasswordChange,
                caption = stringResource(R.string.backup_password_caption),
                passwordVisible = visible,
                onPasswordVisibleChange = { visible = it },
                modifier = Modifier.focusRequester(focus),
                tag = TransferTags.OPEN_PASSWORD,
                errorText = error,
                enabled = !working,
                keyboardActions = KeyboardActions(onDone = { if (password.isNotEmpty()) onSubmit() }),
                selectAll = selectAll,
            )
        }
        FocusWhenShown(focus)
        LaunchedEffect(selectAll) { if (selectAll > 0) focus.requestFocusIfAttached() }
    }
}

/** Both dialogs are about one field: it is ready for typing. */
@Composable
private fun FocusWhenShown(field: FocusRequester) {
    LaunchedEffect(field) {
        awaitFrame()
        field.requestFocusIfAttached()
    }
}

@Composable
internal fun DialogBody(text: String) {
    Text(text = text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyLarge)
    Spacer(Modifier.height(Dimens.formSectionGap))
}

/** The one primary button at the bottom: full width when compact, end-aligned in a floating dialog. */
@Composable
internal fun SubmitButton(
    label: String,
    compact: Boolean,
    tag: String,
    enabled: Boolean,
    onClick: () -> Unit,
    working: Boolean = false,
) {
    Box(modifier = Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterEnd) {
        SnippetsButton(
            label = label,
            onClick = onClick,
            modifier = Modifier
                .then(if (compact) Modifier.fillMaxWidth() else Modifier)
                .testTag(tag),
            enabled = enabled,
            working = working,
        )
    }
}
