package com.khm.snippets.android.feature.transfer

import androidx.compose.runtime.Immutable
import com.khm.snippets.android.feature.shared.LibraryCommand
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.ui.components.SnippetsHaptic

/** The dialog a transfer is waiting on; at most one. */
@Immutable
sealed interface TransferDialog {
    /** `backup/new-password`. @param includesSecure Chooses the sentence about secure snippets. */
    @Immutable
    data class NewPassword(val includesSecure: Boolean) : TransferDialog

    /** `backup/open-password`. */
    @Immutable
    data class OpenPassword(val working: Boolean = false, val error: UiText? = null) : TransferDialog

    /** `dialog/document-open`: a JSON file another app handed over. */
    @Immutable
    data class ConfirmDocument(val documentName: String, val count: Int) : TransferDialog

    /** `import/raycast`: keep or remove the `!` of the imported keywords. */
    @Immutable
    data object RaycastKeywords : TransferDialog

    /** `import/quarantine-json`. */
    @Immutable
    data class RecoverFromJson(val count: Int) : TransferDialog

    /** `import/quarantine-backup`. */
    @Immutable
    data class RecoverFromBackup(val ordinary: Int, val secure: Int) : TransferDialog

    /** `dialog/error`. */
    @Immutable
    data class Error(val title: UiText, val message: UiText) : TransferDialog

    /** `dialog/screen-lock-required`. */
    @Immutable
    data object ScreenLockRequired : TransferDialog
}

/** What the user is asked to create a document for. */
enum class ExportDocument(val fileName: String, val mimeType: String) {
    Json("Snippets-Export.json", "application/json"),
    Backup("Snippets-Backup.snippetsbackup", BACKUP_MIME_TYPE),
}

const val BACKUP_MIME_TYPE = "application/vnd.khm.snippets.encrypted-backup"

/** One-shot effects of the transfer flows. */
sealed interface TransferEffect {
    /** `ACTION_OPEN_DOCUMENT`. */
    data object PickDocument : TransferEffect

    /** `ACTION_CREATE_DOCUMENT`. */
    data class CreateDocument(val document: ExportDocument) : TransferEffect
    data class ShowSnackbar(val request: SnackbarRequest) : TransferEffect

    /** The progress note goes without a result: something else takes over, or it was cancelled. */
    data object DismissProgress : TransferEffect
    data class Haptic(val haptic: SnippetsHaptic) : TransferEffect
    data class Library(val command: LibraryCommand) : TransferEffect
    data object OpenSecuritySettings : TransferEffect

    /** A wrong password: the text stays and is selected, so typing replaces it. */
    data object SelectPassword : TransferEffect
}
