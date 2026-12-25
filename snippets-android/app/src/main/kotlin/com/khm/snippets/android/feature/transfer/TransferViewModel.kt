package com.khm.snippets.android.feature.transfer

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.createSavedStateHandle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.BackupError
import com.khm.snippets.android.data.BackupFile
import com.khm.snippets.android.data.BackupResult
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryBackup
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.OpenedBackup
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.LibraryCommand
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.importConflictText
import com.khm.snippets.android.feature.shared.libraryErrorText
import com.khm.snippets.android.feature.shared.uiPlural
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.feature.shared.vaultErrorText
import com.khm.snippets.android.platform.DocumentRead
import com.khm.snippets.android.platform.Documents
import com.khm.snippets.android.ui.components.SnackbarKind
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.core.backup.EncryptedBackup
import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticIncomingOutcome
import com.khm.snippets.core.diagnostics.DiagnosticIncomingSource
import com.khm.snippets.core.diagnostics.DiagnosticTransferOperation
import com.khm.snippets.core.diagnostics.DiagnosticTransferOutcome
import com.khm.snippets.core.diagnostics.DiagnosticTransferReason
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.interchange.PreparedSnippetImport
import com.khm.snippets.core.interchange.SnippetExport
import com.khm.snippets.core.interchange.SnippetImportParser
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.text.FoundationText
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Import, Export for Sharing, encrypted backup and quarantine recovery
 * (screens-settings-data.md §8 to §11), for every place that starts them. One flow runs at a
 * time; a new one replaces whatever the old one was asking.
 *
 * Passwords are snapshot state here and nowhere else: never saved, copied into a `CharArray`
 * for the one derivation, dropped when the dialog goes. What survives process death is which
 * document was being opened, so its password can be asked for again.
 */
class TransferViewModel(
    private val savedState: SavedStateHandle,
    private val library: LibraryRepository,
    private val backup: LibraryBackup,
    private val documents: Documents,
    private val overlays: Overlays,
    private val diagnostics: Diagnostics,
    private val clock: MonotonicClock,
    private val defaultDispatcher: CoroutineDispatcher,
    requests: TransferRequests,
) : ViewModel() {
    private val state = MutableStateFlow<TransferDialog?>(null)
    private val effectChannel = EffectChannel<TransferEffect>()
    private var job: Job? = null
    private var startedAt = 0L

    // What the open dialog is about. Memory only.
    private var pendingImport: PreparedSnippetImport? = null
    private var pendingRecovery: List<Snippet>? = null
    private var pendingBackupData: ByteArray? = null
    private var openedBackup: OpenedBackup? = null
    private var finishedBackup: BackupFile? = null

    val dialog: StateFlow<TransferDialog?> = state.asStateFlow()
    val effects: Flow<TransferEffect> = effectChannel.flow

    var password: String by mutableStateOf("")
        private set
    var confirmation: String by mutableStateOf("")
        private set

    /** The confirmation field was left or completed, so a difference may be pointed out. */
    val showsMismatch: Boolean get() = password.isNotEmpty() && confirmation.isNotEmpty() && password != confirmation

    val canCreateBackup: Boolean
        get() = FoundationText.characterCount(password) >= EncryptedBackup.MINIMUM_EXPORT_PASSWORD_CHARACTERS &&
            password.isNotBlank() && password == confirmation

    init {
        viewModelScope.launch { requests.flow.collect(::start) }
        viewModelScope.launch { overlays.dismissals.collect { onDismiss() } }
        // The process died with a password dialog up: ask again, with empty fields.
        savedState.get<String>(KEY_OPENING)?.let { uri -> launchFlow { load(uri, fromOutside = false) } }
        if (savedState.get<Boolean>(KEY_NEW_PASSWORD) == true) askForNewPassword()
    }

    private fun start(request: TransferRequest) {
        onDismiss()
        when (request) {
            TransferRequest.Import -> effectChannel.send(TransferEffect.PickDocument)
            TransferRequest.ExportForSharing ->
                if (isQuarantined()) {
                    showError(R.string.transfer_error_export_title, uiText(R.string.error_library_recovery_required))
                } else {
                    effectChannel.send(TransferEffect.CreateDocument(ExportDocument.Json))
                }
            TransferRequest.EncryptedBackup ->
                if (isQuarantined()) {
                    showError(R.string.transfer_error_backup_title, uiText(R.string.transfer_error_backup_quarantined))
                } else {
                    askForNewPassword()
                }
            is TransferRequest.OpenDocument -> launchFlow { load(request.uri, fromOutside = true) }
        }
    }

    // region Import

    /** The document picker answered; null is a cancelled picker, which is silent. */
    fun onDocumentPicked(uri: String?) {
        if (uri != null) launchFlow { load(uri, fromOutside = false) }
    }

    private suspend fun load(uri: String, fromOutside: Boolean) {
        startedAt = clock.nowMillis()
        progress(R.string.transfer_reading)
        val content = when (val read = documents.read(uri, SnippetImportParser.MAXIMUM_FILE_BYTES)) {
            DocumentRead.Unreadable -> return failImport(R.string.transfer_error_unreadable, DiagnosticTransferReason.UNREADABLE_FILE)
            DocumentRead.TooLarge -> return failTooLarge(BACKUP_LIMIT_MB)
            is DocumentRead.Content -> read
        }
        // Identified by its content, not by its name or type.
        if (withContext(defaultDispatcher) { EncryptedBackup.isEncryptedBackup(content.data) }) {
            savedState[KEY_OPENING] = uri
            pendingBackupData = content.data
            effectChannel.send(TransferEffect.DismissProgress)
            return show(TransferDialog.OpenPassword())
        }
        val prepared = try {
            withContext(defaultDispatcher) { SnippetImportParser.parseBounded(content.data) }
        } catch (_: SnippetImportParser.TooLarge) {
            return failTooLarge(JSON_LIMIT_MB)
        } catch (_: SnippetImportParser.InvalidFormat) {
            return failImport(R.string.transfer_error_format, DiagnosticTransferReason.UNSUPPORTED_FORMAT)
        }
        pendingImport = prepared
        effectChannel.send(TransferEffect.DismissProgress)
        // A recovery has a confirmation of its own; one question is enough.
        if (fromOutside && !isQuarantined()) {
            show(TransferDialog.ConfirmDocument(content.name, prepared.snippets.size))
        } else {
            chooseKeywords(prepared)
        }
    }

    fun onConfirmDocument() {
        val prepared = pendingImport ?: return onDismiss()
        diagnostics.record(DiagnosticEvent.IncomingContent(DiagnosticIncomingSource.DOCUMENT, DiagnosticIncomingOutcome.ACCEPTED))
        launchFlow { chooseKeywords(prepared) }
    }

    private suspend fun chooseKeywords(prepared: PreparedSnippetImport) {
        if (prepared.hasRaycastExclamationKeywords) show(TransferDialog.RaycastKeywords) else apply(prepared.snippets)
    }

    fun onRaycastChoice(keepPrefix: Boolean) {
        val prepared = pendingImport ?: return onDismiss()
        launchFlow { apply(prepared.snippets(preservingExclamationPrefix = keepPrefix)) }
    }

    private suspend fun apply(snippets: List<Snippet>) {
        state.value = null
        if (isQuarantined()) {
            when (val checked = library.checkRecovery(snippets)) {
                is Outcome.Success -> {
                    pendingRecovery = snippets
                    show(TransferDialog.RecoverFromJson(checked.value))
                }
                is Outcome.Failure -> failLibrary(R.string.transfer_error_recover_title, checked.error, DiagnosticTransferOperation.RECOVER_JSON)
            }
            return
        }
        when (val result = overlays.whileWorking { library.importSnippets(snippets) }) {
            is Outcome.Success -> {
                succeeded(DiagnosticTransferOperation.IMPORT_JSON, result.value, null)
                snackbar(uiPlural(R.plurals.transfer_imported, result.value))
                effectChannel.send(TransferEffect.Library(LibraryCommand.ScrollToTop))
                reset()
            }
            is Outcome.Failure -> failLibrary(R.string.transfer_error_import_title, result.error, DiagnosticTransferOperation.IMPORT_JSON)
        }
    }

    fun onConfirmJsonRecovery() {
        val snippets = pendingRecovery ?: return onDismiss()
        launchFlow {
            state.value = null
            when (val result = overlays.whileWorking { library.recoverWith(snippets) }) {
                is Outcome.Success -> {
                    succeeded(DiagnosticTransferOperation.RECOVER_JSON, result.value, null)
                    snackbar(uiPlural(R.plurals.transfer_recovered_json, result.value))
                    reset()
                }
                is Outcome.Failure -> failLibrary(R.string.transfer_error_recover_title, result.error, DiagnosticTransferOperation.RECOVER_JSON)
            }
        }
    }

    // endregion

    // region Passwords

    fun onPasswordChange(text: String) {
        password = text
        val shown = state.value
        if (shown is TransferDialog.OpenPassword && shown.error != null) state.value = shown.copy(error = null)
    }

    fun onConfirmationChange(text: String) {
        confirmation = text
    }

    private fun askForNewPassword() {
        savedState[KEY_NEW_PASSWORD] = true
        show(TransferDialog.NewPassword(includesSecure = library.snapshot.value.counts.secure > 0))
    }

    /** `Create Backup`: the owner check, the archive, then the place to save it. */
    fun onCreateBackup() {
        if (state.value !is TransferDialog.NewPassword || !canCreateBackup) return
        val characters = password.toCharArray()
        closePasswordDialog()
        launchFlow {
            startedAt = clock.nowMillis()
            progress(R.string.transfer_preparing_backup)
            val result = try {
                overlays.whileWorking { backup.create(characters) }
            } finally {
                characters.fill('\u0000')
            }
            when (result) {
                is BackupResult.Success -> {
                    finishedBackup = result.value
                    effectChannel.send(TransferEffect.CreateDocument(ExportDocument.Backup))
                }
                BackupResult.Cancelled -> cancelled(DiagnosticTransferOperation.EXPORT_BACKUP)
                is BackupResult.Failure ->
                    failBackup(R.string.transfer_error_backup_title, result.error, DiagnosticTransferOperation.EXPORT_BACKUP)
            }
        }
    }

    /** `Open Backup`. The dialog stays, with its text, until the backup is imported or refused for good. */
    fun onOpenBackup() {
        val shown = state.value as? TransferDialog.OpenPassword ?: return
        val data = pendingBackupData ?: return onDismiss()
        if (password.isEmpty() || shown.working) return
        val characters = password.toCharArray()
        state.value = TransferDialog.OpenPassword(working = true)
        launchFlow {
            startedAt = clock.nowMillis()
            progress(R.string.transfer_opening_backup)
            val result = try {
                overlays.whileWorking { backup.open(data, characters) }
            } finally {
                characters.fill('\u0000')
            }
            when (result) {
                is BackupResult.Success -> {
                    openedBackup?.close()
                    openedBackup = result.value
                    if (isQuarantined()) {
                        effectChannel.send(TransferEffect.DismissProgress)
                        closePasswordDialog()
                        show(TransferDialog.RecoverFromBackup(result.value.counts.ordinary, result.value.counts.secure))
                    } else {
                        restore(result.value, recovery = false)
                    }
                }
                BackupResult.Cancelled -> state.value = TransferDialog.OpenPassword()
                is BackupResult.Failure -> if (result.error == BackupError.WrongPassword) {
                    failed(DiagnosticTransferOperation.IMPORT_BACKUP, DiagnosticTransferReason.WRONG_PASSWORD)
                    effectChannel.send(TransferEffect.DismissProgress)
                    effectChannel.send(TransferEffect.Haptic(SnippetsHaptic.ValidationFailed))
                    state.value = TransferDialog.OpenPassword(error = uiText(R.string.transfer_error_wrong_password))
                    effectChannel.send(TransferEffect.SelectPassword)
                } else {
                    failBackup(R.string.transfer_error_open_backup_title, result.error, DiagnosticTransferOperation.IMPORT_BACKUP)
                }
            }
        }
    }

    fun onConfirmBackupRecovery() {
        val opened = openedBackup ?: return onDismiss()
        launchFlow {
            state.value = null
            restore(opened, recovery = true)
        }
    }

    private suspend fun restore(opened: OpenedBackup, recovery: Boolean) {
        val operation = if (recovery) DiagnosticTransferOperation.RECOVER_BACKUP else DiagnosticTransferOperation.IMPORT_BACKUP
        when (val result = overlays.whileWorking { backup.restore(opened, replaceQuarantined = recovery) }) {
            is BackupResult.Success -> {
                val counts = result.value
                succeeded(operation, counts.ordinary, counts.secure)
                closePasswordDialog()
                val total = counts.ordinary + counts.secure
                val message = if (recovery) R.plurals.transfer_recovered_backup else R.plurals.transfer_imported_backup
                // The noun follows the last number, as in the sentence it closes.
                snackbar(UiText.Plural(message, if (counts.secure == 0) total else counts.secure, listOf(counts.ordinary, counts.secure)))
                effectChannel.send(TransferEffect.Library(LibraryCommand.ScrollToTop))
                reset()
            }
            BackupResult.Cancelled -> {
                diagnostics.record(DiagnosticEvent.LibraryTransfer(operation, DiagnosticTransferOutcome.CANCELLED, elapsed()))
                effectChannel.send(TransferEffect.DismissProgress)
                // Silent: back to the question that was open.
                state.value = if (recovery) TransferDialog.RecoverFromBackup(opened.counts.ordinary, opened.counts.secure) else TransferDialog.OpenPassword()
            }
            is BackupResult.Failure -> failBackup(
                if (recovery) R.string.transfer_error_recover_title else R.string.transfer_error_open_backup_title,
                result.error,
                operation,
            )
        }
    }

    private fun closePasswordDialog() {
        password = ""
        confirmation = ""
        savedState.remove<Boolean>(KEY_NEW_PASSWORD)
        savedState.remove<String>(KEY_OPENING)
        state.value = null
    }

    // endregion

    // region Export

    /** The save picker answered; null is a cancelled picker, which is silent. */
    fun onDocumentCreated(document: ExportDocument, uri: String?) {
        if (uri == null) {
            finishedBackup = null
            effectChannel.send(TransferEffect.DismissProgress)
            return
        }
        launchFlow {
            when (document) {
                ExportDocument.Json -> exportJson(uri)
                ExportDocument.Backup -> saveBackup(uri)
            }
        }
    }

    private suspend fun exportJson(uri: String) {
        startedAt = clock.nowMillis()
        val snippets = when (val result = library.exportableSnippets()) {
            is Outcome.Success -> result.value
            is Outcome.Failure -> {
                documents.discard(uri)
                return failLibrary(R.string.transfer_error_export_title, result.error, DiagnosticTransferOperation.EXPORT_JSON)
            }
        }
        val data = try {
            withContext(defaultDispatcher) { SnippetExport.encode(snippets) }
        } catch (_: SnippetLibraryCodec.NotEncodable) {
            null
        }
        if (data == null || !documents.write(uri, data)) {
            documents.discard(uri)
            failed(DiagnosticTransferOperation.EXPORT_JSON, DiagnosticTransferReason.CANNOT_WRITE)
            return showError(R.string.transfer_error_export_title, uiText(R.string.transfer_error_write))
        }
        succeeded(DiagnosticTransferOperation.EXPORT_JSON, snippets.size, null)
        snackbar(uiPlural(R.plurals.transfer_exported, snippets.size))
    }

    private suspend fun saveBackup(uri: String) {
        val file = finishedBackup
        finishedBackup = null
        // Null: the process died behind the picker, and the archive with it.
        if (file == null || !documents.write(uri, file.data)) {
            documents.discard(uri)
            failed(DiagnosticTransferOperation.EXPORT_BACKUP, DiagnosticTransferReason.CANNOT_WRITE)
            return showError(R.string.transfer_error_backup_title, uiText(R.string.transfer_error_write))
        }
        succeeded(DiagnosticTransferOperation.EXPORT_BACKUP, file.counts.ordinary, file.counts.secure)
        snackbar(uiText(R.string.transfer_backup_saved, file.counts.ordinary, file.counts.secure))
    }

    // endregion

    /** `Cancel`, `X`, back or `OK`: the flow ends and everything it held is dropped. */
    fun onDismiss() {
        val shown = state.value
        if (shown is TransferDialog.OpenPassword && shown.working) return
        if (shown is TransferDialog.ConfirmDocument) {
            diagnostics.record(DiagnosticEvent.IncomingContent(DiagnosticIncomingSource.DOCUMENT, DiagnosticIncomingOutcome.CANCELLED))
        }
        closePasswordDialog()
        reset()
    }

    fun onOpenSecuritySettings() {
        onDismiss()
        effectChannel.send(TransferEffect.OpenSecuritySettings)
    }

    override fun onCleared() = reset()

    private fun reset() {
        pendingImport = null
        pendingRecovery = null
        pendingBackupData = null
        openedBackup?.close()
        openedBackup = null
    }

    private fun launchFlow(block: suspend () -> Unit) {
        job?.cancel()
        job = viewModelScope.launch { block() }
    }

    private fun isQuarantined() = library.snapshot.value.availability == LibraryAvailability.Quarantined

    private fun show(dialog: TransferDialog) {
        state.value = dialog
    }

    private fun progress(message: Int) =
        effectChannel.send(TransferEffect.ShowSnackbar(SnackbarRequest(uiText(message), SnackbarKind.Progress)))

    private fun snackbar(message: UiText) = effectChannel.send(TransferEffect.ShowSnackbar(SnackbarRequest(message)))

    // region Failures

    private fun showError(title: Int, message: UiText) {
        effectChannel.send(TransferEffect.DismissProgress)
        closePasswordDialog()
        show(TransferDialog.Error(uiText(title), message))
        reset()
    }

    private fun failImport(message: Int, reason: DiagnosticTransferReason) {
        failed(DiagnosticTransferOperation.IMPORT_JSON, reason)
        showError(R.string.transfer_error_import_title, uiText(message))
    }

    private fun failTooLarge(megabytes: Int) {
        failed(DiagnosticTransferOperation.IMPORT_JSON, DiagnosticTransferReason.TOO_LARGE)
        showError(R.string.transfer_error_import_title, uiText(R.string.transfer_error_too_large, uiText(R.string.transfer_size_mb, megabytes)))
    }

    private fun failLibrary(title: Int, error: LibraryError, operation: DiagnosticTransferOperation) {
        failed(
            operation,
            when (error) {
                is LibraryError.ImportConflicts -> DiagnosticTransferReason.CONFLICTS
                LibraryError.RecoveryRequired, LibraryError.RecoveryNotRequired -> DiagnosticTransferReason.RECOVERY_REQUIRED
                LibraryError.WriteFailed -> DiagnosticTransferReason.CANNOT_WRITE
                else -> DiagnosticTransferReason.OTHER
            },
        )
        showError(title, libraryErrorText(error))
    }

    private fun failBackup(title: Int, error: BackupError, operation: DiagnosticTransferOperation) {
        failed(
            operation,
            when (error) {
                BackupError.WrongPassword -> DiagnosticTransferReason.WRONG_PASSWORD
                BackupError.NotABackup, is BackupError.UnsupportedVersion -> DiagnosticTransferReason.UNSUPPORTED_FORMAT
                BackupError.Damaged -> DiagnosticTransferReason.DAMAGED
                BackupError.DifferentVault, BackupError.DifferentKeys -> DiagnosticTransferReason.OTHER_VAULT
                is BackupError.Conflicts -> DiagnosticTransferReason.CONFLICTS
                BackupError.RecoveryRequired, BackupError.RecoveryNotRequired -> DiagnosticTransferReason.RECOVERY_REQUIRED
                is BackupError.Vault -> DiagnosticTransferReason.AUTHENTICATION
                BackupError.Unknown -> DiagnosticTransferReason.OTHER
            },
        )
        val vault = (error as? BackupError.Vault)?.error
        when {
            vault == VaultError.ScreenLockRequired -> {
                effectChannel.send(TransferEffect.DismissProgress)
                closePasswordDialog()
                reset()
                show(TransferDialog.ScreenLockRequired)
            }
            // Lockout and hardware messages: the system's own words, in a snackbar.
            vault is VaultError.AuthenticationBlocked -> {
                effectChannel.send(TransferEffect.Haptic(SnippetsHaptic.Rejected))
                snackbar(UiText.Raw(vault.systemMessage))
                onDismissAfterFailure()
            }
            else -> showError(title, backupErrorText(error))
        }
    }

    private fun onDismissAfterFailure() {
        closePasswordDialog()
        reset()
    }

    private fun backupErrorText(error: BackupError): UiText = when (error) {
        BackupError.WrongPassword -> uiText(R.string.transfer_error_wrong_password)
        BackupError.NotABackup -> uiText(R.string.transfer_error_not_a_backup)
        is BackupError.UnsupportedVersion -> uiText(R.string.transfer_error_backup_version, error.version)
        BackupError.Damaged -> uiText(R.string.transfer_error_damaged)
        BackupError.DifferentVault -> uiText(R.string.transfer_error_other_vault)
        BackupError.DifferentKeys -> uiText(R.string.transfer_error_other_keys)
        is BackupError.Conflicts -> importConflictText(error.conflicts)
        BackupError.RecoveryRequired -> uiText(R.string.transfer_error_backup_quarantined)
        BackupError.RecoveryNotRequired -> uiText(R.string.error_recovery_not_required)
        is BackupError.Vault -> vaultErrorText(error.error)
        BackupError.Unknown -> uiText(R.string.error_generic)
    }

    private fun elapsed() = clock.nowMillis() - startedAt

    private fun succeeded(operation: DiagnosticTransferOperation, ordinary: Int, secure: Int?) =
        diagnostics.record(DiagnosticEvent.LibraryTransfer(operation, DiagnosticTransferOutcome.SUCCEEDED, elapsed(), ordinary, secure))

    private fun failed(operation: DiagnosticTransferOperation, reason: DiagnosticTransferReason) =
        diagnostics.record(DiagnosticEvent.LibraryTransfer(operation, DiagnosticTransferOutcome.FAILED, elapsed(), reason = reason))

    private fun cancelled(operation: DiagnosticTransferOperation) {
        diagnostics.record(DiagnosticEvent.LibraryTransfer(operation, DiagnosticTransferOutcome.CANCELLED, elapsed()))
        effectChannel.send(TransferEffect.DismissProgress)
    }

    // endregion

    companion object {
        private const val KEY_OPENING = "transfer.opening"
        private const val KEY_NEW_PASSWORD = "transfer.new-password"
        private const val BYTES_PER_MB = 1024 * 1024
        private const val BACKUP_LIMIT_MB = SnippetImportParser.MAXIMUM_FILE_BYTES / BYTES_PER_MB
        private const val JSON_LIMIT_MB = SnippetImportParser.MAXIMUM_JSON_BYTES / BYTES_PER_MB

        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                TransferViewModel(
                    savedState = createSavedStateHandle(),
                    library = container.library,
                    backup = container.backup,
                    documents = container.documents,
                    overlays = container.overlays,
                    diagnostics = container.diagnostics,
                    clock = container.clock,
                    defaultDispatcher = container.dispatchers.default,
                    requests = container.transfers,
                )
            }
        }
    }
}
