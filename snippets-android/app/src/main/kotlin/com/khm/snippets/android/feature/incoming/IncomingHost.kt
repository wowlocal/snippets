package com.khm.snippets.android.feature.incoming

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing

/** Test tags of the link review (screens-system.md §3.3). */
object IncomingTags {
    const val DIALOG_LINK = "dialog.link-review"
    const val REPLACE_WARNING = "link.replace-warning"
    const val NAME = "link.name"
    const val KEYWORD = "link.keyword"
    const val TAGS = "link.tags"
    const val PREVIEW = "link.preview"
    const val NOTE = "link.note"
}

/** Handles what arrives from outside, over whatever screen is open. Drawn once by the app shell. */
@Composable
fun IncomingHost(container: AppContainer, navigator: AppNavigator) {
    val viewModel: IncomingViewModel = viewModel(factory = IncomingViewModel.factory(container))
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current

    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            is IncomingEffect.OpenEditor -> navigator.openFromOutside(effect.id, effect.focusBody)
            IncomingEffect.ShowLibrary -> navigator.returnToLibrary()
            IncomingEffect.OpenICloud -> navigator.openICloud()
            is IncomingEffect.ShowSnackbar -> snackbars.show(effect.request)
        }
    }
    LaunchedEffect(dialog != null) {
        if (dialog != null) {
            keyboard?.hide()
            focusManager.clearFocus()
        }
    }

    when (val shown = dialog) {
        null -> Unit
        is IncomingDialog.LinkReview -> LinkReviewDialog(shown.review, onAccept = viewModel::onAcceptLink, onDismiss = viewModel::onDismiss)
        is IncomingDialog.Error -> AppDialogHost(AppDialog.Error(shown.title, shown.message), onConfirm = {}, onDismiss = viewModel::onDismiss)
        IncomingDialog.ClipboardEmpty -> AppDialogHost(AppDialog.ClipboardEmpty, onConfirm = {}, onDismiss = viewModel::onDismiss)
    }
}

/** LINK-REVIEW: everything the link carries, before anything is stored. */
@Composable
fun LinkReviewDialog(review: LinkReviewUi, onAccept: () -> Unit, onDismiss: () -> Unit) {
    val replaced = review.replacedName.orEmpty()
    ConfirmDialog(
        tag = IncomingTags.DIALOG_LINK,
        title = stringResource(
            when (review.kind) {
                LinkReviewKind.Create -> R.string.link_title_create
                LinkReviewKind.Import -> R.string.link_title_import
                LinkReviewKind.Replace -> R.string.link_title_replace
            },
        ),
        dismissLabel = stringResource(R.string.action_cancel),
        onDismiss = onDismiss,
        confirmLabel = when (review.kind) {
            LinkReviewKind.Create -> stringResource(R.string.link_accept_create)
            LinkReviewKind.Import -> stringResource(R.string.link_accept_import)
            LinkReviewKind.Replace -> stringResource(R.string.link_accept_replace, replaced)
        },
        onConfirm = onAccept,
        destructive = review.kind == LinkReviewKind.Replace,
    ) {
        if (review.kind == LinkReviewKind.Replace) {
            Text(stringResource(R.string.link_replace_warning, replaced), modifier = Modifier.testTag(IncomingTags.REPLACE_WARNING))
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(stringResource(R.string.link_name, review.name), modifier = Modifier.testTag(IncomingTags.NAME))
            Text(
                text = if (review.keyword.isEmpty()) stringResource(R.string.link_keyword_none) else stringResource(R.string.link_keyword, review.keyword),
                modifier = Modifier.testTag(IncomingTags.KEYWORD),
            )
            Text(
                text = stringResource(R.string.link_tags, review.tags.joinToString().ifEmpty { stringResource(R.string.link_tags_none) }),
                modifier = Modifier.testTag(IncomingTags.TAGS),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Text(stringResource(R.string.link_preview))
            Text(
                text = review.preview.ifEmpty { stringResource(R.string.link_preview_empty) },
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceContainerLow, MaterialTheme.shapes.medium)
                    .padding(Dimens.linkPreviewPadding)
                    .testTag(IncomingTags.PREVIEW),
                color = MaterialTheme.colorScheme.onSurface,
                style = SnippetsTheme.typography.monoBody,
            )
        }
        Text(
            text = stringResource(if (review.kind == LinkReviewKind.Create) R.string.link_note_create else R.string.link_note_import),
            modifier = Modifier.testTag(IncomingTags.NOTE),
        )
    }
}
