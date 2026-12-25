package com.khm.snippets.android.feature.settings

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.DiagnosticsArchive
import com.khm.snippets.android.data.DiagnosticsError
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.errorDialog
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.Documents
import com.khm.snippets.android.ui.components.ConfirmDialog
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.core.diagnostics.DiagnosticsSummary
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

@Immutable
data class DiagnosticsUiState(
    val confirmsExport: Boolean = false,
    val confirmsDeletion: Boolean = false,
    val isWorking: Boolean = false,
    val dialog: AppDialog? = null,
)

sealed interface DiagnosticsEffect {
    /** `ACTION_CREATE_DOCUMENT` for the export. */
    data object CreateDocument : DiagnosticsEffect
    data class ShowSnackbar(val request: SnackbarRequest) : DiagnosticsEffect
}

/** SET-DIAG: exporting and deleting the retained logs, each behind a confirmation. */
class DiagnosticsViewModel(
    private val archive: DiagnosticsArchive,
    private val documents: Documents,
    overlays: Overlays,
) : ViewModel() {
    private val state = MutableStateFlow(DiagnosticsUiState())
    private val effectChannel = EffectChannel<DiagnosticsEffect>()

    val uiState: StateFlow<DiagnosticsUiState> = state.asStateFlow()
    val summary: StateFlow<DiagnosticsSummary> = archive.summary
    val effects: Flow<DiagnosticsEffect> = effectChannel.flow

    init {
        viewModelScope.launch { overlays.dismissals.collect { onDismiss() } }
    }

    fun onExport() = state.update { it.copy(confirmsExport = true) }

    fun onDelete() = state.update { it.copy(confirmsDeletion = true) }

    fun onDismiss() = state.update { it.copy(confirmsExport = false, confirmsDeletion = false, dialog = null) }

    fun onConfirmExport() {
        onDismiss()
        effectChannel.send(DiagnosticsEffect.CreateDocument)
    }

    /** The save picker answered; null is a cancelled picker, which is silent. */
    fun onDocumentCreated(uri: String?) {
        if (uri == null) return
        viewModelScope.launch {
            state.update { it.copy(isWorking = true) }
            val result = archive.export { documents.openForWriting(uri) }
            state.update { it.copy(isWorking = false) }
            when (result) {
                is Outcome.Success -> effectChannel.send(
                    DiagnosticsEffect.ShowSnackbar(
                        SnackbarRequest(uiText(R.string.diagnostics_exported), action = SnackbarAction.ShareDocument(uri, LOG_MIME_TYPE)),
                    ),
                )
                is Outcome.Failure -> {
                    documents.discard(uri)
                    showError(R.string.diagnostics_error_export_title, result.error)
                }
            }
        }
    }

    fun onConfirmDeletion() {
        onDismiss()
        viewModelScope.launch {
            when (val result = archive.deleteAll()) {
                is Outcome.Success -> effectChannel.send(DiagnosticsEffect.ShowSnackbar(SnackbarRequest(uiText(R.string.diagnostics_deleted))))
                is Outcome.Failure -> showError(R.string.diagnostics_error_delete_title, result.error)
            }
        }
    }

    private fun showError(title: Int, error: DiagnosticsError) {
        val message = when (error) {
            DiagnosticsError.Unavailable -> R.string.diagnostics_unavailable
            DiagnosticsError.InvalidLog -> R.string.diagnostics_error_invalid
            DiagnosticsError.TooLarge -> R.string.diagnostics_error_too_large
            DiagnosticsError.CannotWrite -> R.string.transfer_error_write
        }
        state.update { it.copy(dialog = errorDialog(title, uiText(message))) }
    }

    companion object {
        const val LOG_FILE_NAME = "Snippets-Diagnostics.jsonl"
        const val LOG_MIME_TYPE = "application/x-ndjson"

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { DiagnosticsViewModel(container.diagnosticsArchive, container.documents, container.overlays) }
        }
    }
}

@Composable
fun DiagnosticsSettingsDestination(container: AppContainer, layout: WindowLayout, highlight: SettingsHighlight, onBack: () -> Unit) {
    val viewModel: DiagnosticsViewModel = viewModel(factory = DiagnosticsViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val summary by viewModel.summary.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val creator = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(DiagnosticsViewModel.LOG_MIME_TYPE)) { uri: Uri? ->
        viewModel.onDocumentCreated(uri?.toString())
    }
    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            DiagnosticsEffect.CreateDocument -> creator.launch(DiagnosticsViewModel.LOG_FILE_NAME)
            is DiagnosticsEffect.ShowSnackbar -> snackbars.show(effect.request)
        }
    }

    val rows = setOf(SettingsRows.LOGS, SettingsRows.EXPORT_LOGS, SettingsRows.DELETE_LOGS)
    val flashed = rememberFlashedRow(highlight, SettingsPane.Diagnostics, rows)
    val notice = stringResource(R.string.diagnostics_privacy)
    SettingsPaneScaffold(stringResource(R.string.settings_diagnostics), SettingsTags.DIAGNOSTICS, layout, onBack) {
        FlashableRow(SettingsRows.LOGS, flashed) { highlighted ->
            SettingsRow(
                key = SettingsRows.LOGS,
                title = stringResource(R.string.diagnostics_logs),
                kind = SettingsRowKind.Value,
                detail = if (summary.isAvailable) {
                    stringResource(R.string.diagnostics_logs_detail, logsText(summary).resolve())
                } else {
                    stringResource(R.string.diagnostics_unavailable)
                },
                detailIsError = !summary.isAvailable,
                highlighted = highlighted,
            )
        }
        FlashableRow(SettingsRows.EXPORT_LOGS, flashed) { highlighted ->
            SettingsRow(
                key = SettingsRows.EXPORT_LOGS,
                title = stringResource(R.string.diagnostics_export),
                kind = SettingsRowKind.Action,
                icon = SnippetsIcon.FileSave,
                detail = notice,
                working = state.isWorking,
                highlighted = highlighted,
                onClick = viewModel::onExport,
            )
        }
        FlashableRow(SettingsRows.DELETE_LOGS, flashed) { highlighted ->
            SettingsRow(
                key = SettingsRows.DELETE_LOGS,
                title = stringResource(R.string.diagnostics_delete),
                kind = SettingsRowKind.Destructive,
                icon = SnippetsIcon.Delete,
                highlighted = highlighted,
                onClick = viewModel::onDelete,
            )
        }
    }
    if (state.confirmsExport) {
        ConfirmDialog(
            tag = SettingsTags.DIALOG_EXPORT_LOGS,
            title = stringResource(R.string.diagnostics_export_title),
            paragraphs = listOf(notice, stringResource(R.string.diagnostics_export_read)),
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = viewModel::onDismiss,
            confirmLabel = stringResource(R.string.diagnostics_export_confirm),
            onConfirm = viewModel::onConfirmExport,
        )
    }
    if (state.confirmsDeletion) {
        ConfirmDialog(
            tag = SettingsTags.DIALOG_DELETE_LOGS,
            title = stringResource(R.string.diagnostics_delete_title),
            paragraphs = listOf(stringResource(R.string.diagnostics_delete_message)),
            dismissLabel = stringResource(R.string.action_cancel),
            onDismiss = viewModel::onDismiss,
            confirmLabel = stringResource(R.string.diagnostics_delete_confirm),
            onConfirm = viewModel::onConfirmDeletion,
            destructive = true,
        )
    }
    AppDialogHost(state.dialog, onConfirm = { viewModel.onDismiss() }, onDismiss = viewModel::onDismiss)
}
