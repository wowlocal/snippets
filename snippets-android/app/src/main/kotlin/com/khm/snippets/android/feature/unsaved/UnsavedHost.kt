package com.khm.snippets.android.feature.unsaved

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.errorDialog
import com.khm.snippets.android.ui.components.ConfirmDialog

const val UNSAVED_DIALOG_TAG = "dialog.unsaved-changes"

/** Asks about changes an earlier run could not save, over whatever screen is open. Drawn once by the app shell. */
@Composable
fun UnsavedHost(container: AppContainer) {
    val viewModel: UnsavedViewModel = viewModel(factory = UnsavedViewModel.factory(container))
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    CollectEffects(viewModel.snackbars) { snackbars.show(it) }
    when (val shown = dialog) {
        null -> Unit
        is UnsavedDialog.Offer -> ConfirmDialog(
            tag = UNSAVED_DIALOG_TAG,
            title = stringResource(R.string.unsaved_title),
            paragraphs = listOf(
                pluralStringResource(R.plurals.unsaved_message, shown.count, shown.date, shown.time, shown.count),
                stringResource(if (shown.replacesLibrary) R.string.unsaved_message_replaces else R.string.unsaved_message_merges),
            ),
            dismissLabel = stringResource(R.string.action_not_now),
            onDismiss = viewModel::onNotNow,
            confirmLabel = stringResource(R.string.unsaved_restore),
            onConfirm = viewModel::onRestore,
            neutralLabel = stringResource(R.string.unsaved_delete),
            onNeutral = viewModel::onDelete,
        )
        is UnsavedDialog.Error ->
            AppDialogHost(errorDialog(R.string.unsaved_error_title, shown.message), onConfirm = {}, onDismiss = viewModel::onNotNow)
    }
}
