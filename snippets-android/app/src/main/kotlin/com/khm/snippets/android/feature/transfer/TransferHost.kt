package com.khm.snippets.android.feature.transfer

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.SnackbarKind
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics

/**
 * The import, export and backup flows, on top of whichever screen started them: the system
 * document pickers and the dialogs in between. Drawn once by the app shell.
 */
@Composable
fun TransferHost(container: AppContainer) {
    val viewModel: TransferViewModel = viewModel(factory = TransferViewModel.factory(container))
    val dialog by viewModel.dialog.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val haptics = rememberSnippetsHaptics()
    val context = LocalContext.current
    var selectPassword by remember { mutableIntStateOf(0) }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        viewModel.onDocumentPicked(uri?.toString())
    }
    val jsonCreator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ExportDocument.Json.mimeType)) { uri: Uri? ->
        viewModel.onDocumentCreated(ExportDocument.Json, uri?.toString())
    }
    val backupCreator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(ExportDocument.Backup.mimeType)) { uri: Uri? ->
        viewModel.onDocumentCreated(ExportDocument.Backup, uri?.toString())
    }

    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            TransferEffect.PickDocument -> picker.launch(IMPORT_MIME_TYPES)
            is TransferEffect.CreateDocument -> when (effect.document) {
                ExportDocument.Json -> jsonCreator.launch(effect.document.fileName)
                ExportDocument.Backup -> backupCreator.launch(effect.document.fileName)
            }
            is TransferEffect.ShowSnackbar -> snackbars.show(effect.request)
            TransferEffect.DismissProgress -> snackbars.dismiss(SnackbarKind.Progress)
            is TransferEffect.Haptic -> haptics.perform(effect.haptic)
            is TransferEffect.Library -> container.libraryCommands.send(effect.command)
            TransferEffect.OpenSecuritySettings -> context.openSecuritySettings()
            TransferEffect.SelectPassword -> selectPassword += 1
        }
    }

    TransferDialogs(dialog, viewModel, selectPassword)
}

@Composable
private fun TransferDialogs(dialog: TransferDialog?, viewModel: TransferViewModel, selectPassword: Int) {
    val cancel = stringResource(R.string.action_cancel)
    when (dialog) {
        null -> Unit
        is TransferDialog.NewPassword -> NewBackupPasswordDialog(
            includesSecure = dialog.includesSecure,
            password = viewModel.password,
            confirmation = viewModel.confirmation,
            showsMismatch = viewModel.showsMismatch,
            canSubmit = viewModel.canCreateBackup,
            onPasswordChange = viewModel::onPasswordChange,
            onConfirmationChange = viewModel::onConfirmationChange,
            onSubmit = viewModel::onCreateBackup,
            onClose = viewModel::onDismiss,
        )
        is TransferDialog.OpenPassword -> OpenBackupPasswordDialog(
            password = viewModel.password,
            working = dialog.working,
            error = dialog.error?.resolve(),
            selectAll = selectPassword,
            onPasswordChange = viewModel::onPasswordChange,
            onSubmit = viewModel::onOpenBackup,
            onClose = viewModel::onDismiss,
        )
        is TransferDialog.ConfirmDocument -> ConfirmDialog(
            tag = TransferTags.DIALOG_DOCUMENT,
            title = stringResource(R.string.transfer_document_title),
            paragraphs = listOf(pluralStringResource(R.plurals.transfer_document_message, dialog.count, dialog.documentName, dialog.count)),
            dismissLabel = cancel,
            onDismiss = viewModel::onDismiss,
            confirmLabel = stringResource(R.string.transfer_document_confirm),
            onConfirm = viewModel::onConfirmDocument,
        )
        TransferDialog.RaycastKeywords -> ConfirmDialog(
            tag = TransferTags.DIALOG_RAYCAST,
            title = stringResource(R.string.transfer_raycast_title),
            paragraphs = listOf(stringResource(R.string.transfer_raycast_message)),
            dismissLabel = cancel,
            onDismiss = viewModel::onDismiss,
            // Stacked in the order of the design: Remove, Keep, Cancel.
            confirmLabel = stringResource(R.string.transfer_raycast_remove),
            onConfirm = { viewModel.onRaycastChoice(keepPrefix = false) },
            neutralLabel = stringResource(R.string.transfer_raycast_keep),
            onNeutral = { viewModel.onRaycastChoice(keepPrefix = true) },
        )
        is TransferDialog.RecoverFromJson -> ConfirmDialog(
            tag = TransferTags.DIALOG_RECOVER_JSON,
            title = stringResource(R.string.transfer_recover_json_title),
            paragraphs = listOf(pluralStringResource(R.plurals.transfer_recover_json_message, dialog.count, dialog.count)),
            dismissLabel = cancel,
            onDismiss = viewModel::onDismiss,
            confirmLabel = stringResource(R.string.transfer_recover_json_confirm),
            onConfirm = viewModel::onConfirmJsonRecovery,
            destructive = true,
        )
        is TransferDialog.RecoverFromBackup -> ConfirmDialog(
            tag = TransferTags.DIALOG_RECOVER_BACKUP,
            title = stringResource(R.string.transfer_recover_backup_title),
            paragraphs = listOf(
                pluralStringResource(R.plurals.transfer_recover_backup_message, dialog.secure, dialog.ordinary, dialog.secure),
            ),
            dismissLabel = cancel,
            onDismiss = viewModel::onDismiss,
            confirmLabel = stringResource(R.string.transfer_recover_backup_confirm),
            onConfirm = viewModel::onConfirmBackupRecovery,
            destructive = true,
        )
        is TransferDialog.Error -> AppDialogHost(AppDialog.Error(dialog.title, dialog.message), onConfirm = {}, onDismiss = viewModel::onDismiss)
        TransferDialog.ScreenLockRequired ->
            AppDialogHost(AppDialog.ScreenLockRequired, onConfirm = { viewModel.onOpenSecuritySettings() }, onDismiss = viewModel::onDismiss)
    }
}

/** What Import offers. A provider that does not know our type calls a backup `octet-stream`. */
private val IMPORT_MIME_TYPES = arrayOf("application/json", BACKUP_MIME_TYPE, "application/octet-stream")
