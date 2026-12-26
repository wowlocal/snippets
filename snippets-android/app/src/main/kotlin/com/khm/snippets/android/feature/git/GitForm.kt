package com.khm.snippets.android.feature.git

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.ui.components.LabeledField
import com.khm.snippets.android.ui.components.PasswordField
import com.khm.snippets.android.ui.components.SecretBlock
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.SnippetsButton
import com.khm.snippets.android.ui.components.rememberClipboardPaste
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.SecretVariant
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing

/**
 * The connection form (screens-git.md §2): the address decides whether a token or this device's
 * SSH key is asked for.
 *
 * @param isChange A library is connected already: the button updates it.
 */
@Composable
internal fun ColumnScope.GitForm(
    state: GitUiState,
    form: GitViewModel,
    actions: GitActions,
    focus: Map<GitField, FocusRequester>,
    isChange: Boolean,
) {
    val focusManager = LocalFocusManager.current
    val enabled = !state.flow.isRunning
    val connect = {
        focusManager.clearFocus()
        actions.onConnect()
    }
    val visible = buildList {
        add(GitField.Repository)
        add(GitField.Branch)
        if (form.showsUsername) add(GitField.Username)
        if (!form.usesSsh) add(GitField.Token)
    }

    fun imeAction(field: GitField) = if (field == visible.last()) ImeAction.Go else ImeAction.Next
    val keyboardActions = KeyboardActions(onNext = { focusManager.moveFocus(FocusDirection.Next) }, onGo = { connect() })

    @Composable
    fun Field(field: GitField, value: String, caption: Int, placeholder: Int, tag: String, keyboard: KeyboardType, modifier: Modifier = Modifier) =
        LabeledField(
            value = value,
            onValueChange = { actions.onFieldChange(field, it) },
            caption = stringResource(caption),
            modifier = modifier
                .focusRequester(focus.getValue(field))
                .leaving { actions.onFieldLeft(field) },
            tag = tag,
            placeholder = stringResource(placeholder),
            errorText = form.errorOf(field)?.resolve(),
            enabled = enabled,
            keyboardOptions = KeyboardOptions(KeyboardCapitalization.None, autoCorrectEnabled = false, keyboard, imeAction(field)),
            keyboardActions = keyboardActions,
        )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact),
        verticalArrangement = Arrangement.spacedBy(Dimens.fieldGap),
    ) {
        Field(
            GitField.Repository, form.repository, R.string.git_field_repository, R.string.git_field_repository_placeholder,
            GitTags.REPOSITORY, KeyboardType.Uri,
        )
        Field(GitField.Branch, form.branch, R.string.git_field_branch, R.string.git_field_branch_placeholder, GitTags.BRANCH, KeyboardType.Text)
        if (GitField.Username in visible) {
            Field(
                GitField.Username, form.username, R.string.git_field_username, R.string.git_field_username_placeholder,
                GitTags.USERNAME, KeyboardType.Text, Modifier.semantics { contentType = ContentType.Username },
            )
        }
        if (GitField.Token in visible) TokenField(state, form, actions, focus.getValue(GitField.Token), enabled, keyboardActions)
    }
    if (form.usesSsh) SshKeySection(state.publicKey, form, actions, enabled)
    SnippetsButton(
        label = stringResource(
            when {
                state.flow.isRunning -> R.string.git_working
                isChange -> R.string.git_update
                else -> R.string.git_connect
            },
        ),
        onClick = connect,
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.l)
            .testTag(GitTags.CONNECT),
        working = state.flow.isRunning,
    )
}

@Composable
private fun TokenField(
    state: GitUiState,
    form: GitViewModel,
    actions: GitActions,
    focus: FocusRequester,
    enabled: Boolean,
    keyboardActions: KeyboardActions,
) {
    var visible by remember { mutableStateOf(false) }
    Column {
        PasswordField(
            value = form.token,
            onValueChange = { actions.onFieldChange(GitField.Token, it) },
            caption = stringResource(R.string.git_field_token),
            passwordVisible = visible,
            onPasswordVisibleChange = { visible = it },
            modifier = Modifier
                .focusRequester(focus)
                .leaving { actions.onFieldLeft(GitField.Token) },
            tag = GitTags.TOKEN,
            placeholder = stringResource(if (state.hasSavedToken) R.string.git_field_token_saved else R.string.git_field_token_placeholder),
            errorText = form.errorOf(GitField.Token)?.resolve(),
            enabled = enabled,
            imeAction = ImeAction.Go,
            keyboardActions = keyboardActions,
            onPasteClick = rememberClipboardPaste(actions::onPasteToken),
            showDescription = stringResource(R.string.git_field_token_show),
            hideDescription = stringResource(R.string.git_field_token_hide),
        )
        Column(
            modifier = Modifier
                .padding(top = Spacing.s)
                .semantics(mergeDescendants = true) { }
                .testTag(GitTags.TOKEN_HELP),
        ) {
            if (state.showsTokenHelp) Footnote(stringResource(GitFailureText.tokenHelp(form.repository)))
            Footnote(stringResource(R.string.git_token_stored))
        }
        if (state.showsTokenHelp && form.tokenPage != null) {
            SettingsRow(
                key = GitTags.TOKEN_LINK, title = stringResource(R.string.git_token_link, form.hostName), kind = SettingsRowKind.Link,
                tag = GitTags.TOKEN_LINK, startInset = Dimens.marginCompact, onClick = actions::onOpenTokenPage,
            )
        }
    }
}

@Composable
private fun SshKeySection(key: PublicKeyUi, form: GitViewModel, actions: GitActions, enabled: Boolean) {
    Column(modifier = Modifier.testTag(GitTags.SSH_SECTION)) {
        SectionHeader(stringResource(R.string.git_ssh_header))
        when (key) {
            PublicKeyUi.Loading -> Unit
            PublicKeyUi.Unavailable -> Row(
                modifier = Modifier
                    .padding(horizontal = Dimens.marginCompact)
                    .semantics(mergeDescendants = true) { }
                    .testTag(GitTags.SSH_UNAVAILABLE),
                verticalAlignment = Alignment.Top,
            ) {
                Glyph(SnippetsIcon.Error, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                Spacer(Modifier.width(Spacing.s))
                Text(stringResource(R.string.git_ssh_unavailable), style = MaterialTheme.typography.bodyMedium)
            }
            is PublicKeyUi.Available -> {
                Column(
                    modifier = Modifier.padding(horizontal = Dimens.marginCompact),
                    verticalArrangement = Arrangement.spacedBy(Spacing.s),
                ) {
                    Text(stringResource(R.string.git_ssh_steps), style = MaterialTheme.typography.bodyMedium)
                    SecretBlock(key.line, modifier = Modifier.testTag(GitTags.SSH_PUBLIC_KEY), variant = SecretVariant.PublicKey)
                    Footnote(stringResource(R.string.git_ssh_suggested_title, GitServices.KEY_COMMENT))
                }
                val kind = if (enabled) SettingsRowKind.Action else SettingsRowKind.Disabled
                SettingsRow(
                    GitTags.SSH_COPY, stringResource(R.string.git_ssh_copy), kind = kind, tag = GitTags.SSH_COPY, onClick = actions::onCopyPublicKey,
                )
                if (form.deployKeyPage != null) {
                    SettingsRow(
                        GitTags.SSH_DEPLOY_LINK, stringResource(R.string.git_ssh_deploy_link, form.hostName),
                        kind = if (enabled) SettingsRowKind.Link else SettingsRowKind.Disabled, tag = GitTags.SSH_DEPLOY_LINK,
                        onClick = actions::onOpenDeployKeyPage,
                    )
                }
                SettingsRow(
                    GitTags.SSH_SHARE, stringResource(R.string.git_ssh_share), kind = kind, tag = GitTags.SSH_SHARE,
                    onClick = actions::onSharePublicKey,
                )
                Column(modifier = Modifier.padding(horizontal = Dimens.marginCompact)) { Footnote(stringResource(R.string.git_ssh_footer)) }
            }
        }
    }
}

@Composable
private fun Footnote(text: String) =
    Text(text = text, color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)

/** Calls [onLeft] when the field loses the focus it had. */
@Composable
private fun Modifier.leaving(onLeft: () -> Unit): Modifier {
    var hadFocus by remember { mutableStateOf(false) }
    return onFocusChanged {
        if (hadFocus && !it.hasFocus) onLeft()
        hadFocus = it.hasFocus
    }
}
