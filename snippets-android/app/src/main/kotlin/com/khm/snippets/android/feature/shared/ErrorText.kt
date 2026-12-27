package com.khm.snippets.android.feature.shared

import com.khm.snippets.android.R
import com.khm.snippets.android.data.ImportConflict
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.SaveProblem
import com.khm.snippets.android.data.VaultError

/** The sentence for a vault failure (screens-secure.md §9, D16). A cancellation never gets here. */
fun vaultErrorText(error: VaultError): UiText = when (error) {
    VaultError.Locked -> uiText(R.string.error_vault_locked)
    VaultError.NoKey -> uiText(R.string.error_vault_no_key)
    VaultError.KeyNotOnDevice -> uiText(R.string.error_vault_key_not_on_device)
    VaultError.GitVaultSetupRequired -> uiText(R.string.error_vault_git_setup_required)
    VaultError.ICloudVaultSetupRequired -> uiText(R.string.error_vault_icloud_setup_required)
    VaultError.CloudVaultUndecided -> uiText(R.string.error_vault_cloud_undecided)
    VaultError.ScreenLockRequired -> uiText(R.string.dialog_screen_lock_message)
    VaultError.AuthenticationNotApproved -> uiText(R.string.error_auth_not_approved)
    is VaultError.AuthenticationBlocked -> UiText.Raw(error.systemMessage)
    VaultError.NewerMetadata -> uiText(R.string.error_vault_newer_metadata)
    VaultError.KeywordExists -> uiText(R.string.error_vault_keyword_exists)
    VaultError.SnippetMissing -> uiText(R.string.error_snippet_missing)
    VaultError.InvalidText -> uiText(R.string.error_vault_invalid_text)
    VaultError.RecoveryKeyTypo -> uiText(R.string.error_recovery_key_typo)
    is VaultError.RecoveryKeyInvalidCharacter -> uiText(R.string.error_recovery_key_character, error.character)
    is VaultError.RecoveryKeyWrongLength -> uiText(R.string.error_recovery_key_length, error.expected, error.actual)
    VaultError.NoRecoveryKey -> uiText(R.string.error_recovery_key_none)
    VaultError.RecoveryKeyMismatch -> uiText(R.string.error_recovery_key_mismatch)
    VaultError.SyncIsOn -> uiText(R.string.error_vault_sync_is_on)
    VaultError.SyncIsFinishing -> uiText(R.string.error_vault_sync_is_finishing)
    VaultError.WriteFailed -> uiText(R.string.error_vault_write_failed)
    VaultError.SetupChanged, VaultError.Unknown -> uiText(R.string.error_generic)
}

/** The sentence for a library failure. */
fun libraryErrorText(error: LibraryError): UiText = when (error) {
    LibraryError.NotFound -> uiText(R.string.error_snippet_missing)
    LibraryError.RecoveryRequired -> uiText(R.string.error_library_recovery_required)
    LibraryError.WriteFailed -> uiText(R.string.error_library_write_failed)
    is LibraryError.VaultRefused -> vaultErrorText(error.error)
    LibraryError.EmptyImport -> uiText(R.string.error_import_empty)
    is LibraryError.ImportConflicts -> importConflictText(error.conflicts)
    LibraryError.ChangedSinceReview -> uiText(R.string.error_link_library_changed)
    LibraryError.RecoveryNotRequired -> uiText(R.string.error_recovery_not_required)
    LibraryError.NotAvailableForSecure,
    LibraryError.UndoUnavailable,
    -> uiText(R.string.error_generic)
}

/** Why typed changes are not saved yet, for the banner that says so until they are. */
fun saveProblemText(problem: SaveProblem): UiText = uiText(
    when (problem) {
        SaveProblem.Busy -> R.string.error_library_write_failed
        SaveProblem.Storage -> R.string.error_library_storage
        SaveProblem.FileUnreadable -> R.string.error_library_file_damaged
        SaveProblem.NotWritable -> R.string.error_library_not_writable
    },
)

/** `Import conflict: …` for one, a bulleted list for several (screens-settings-data.md §10.2). */
fun importConflictText(conflicts: List<ImportConflict>): UiText {
    val single = conflicts.singleOrNull()
    if (single != null) return uiText(R.string.error_import_conflict, conflictText(single))
    return UiText.Lines(listOf(uiText(R.string.error_import_conflicts)) + conflicts.map { uiText(R.string.error_import_conflict_item, conflictText(it)) })
}

private fun conflictText(conflict: ImportConflict): UiText = when (conflict) {
    is ImportConflict.DuplicateId -> uiText(R.string.import_conflict_duplicate_id, conflict.firstName, conflict.secondName)
    is ImportConflict.DuplicateKeyword -> uiText(R.string.import_conflict_duplicate_keyword, conflict.keyword, conflict.firstName, conflict.secondName)
    is ImportConflict.IdIsSecure -> uiText(R.string.import_conflict_id_secure, conflict.incomingName)
    is ImportConflict.KeywordIsSecure ->
        uiText(R.string.import_conflict_keyword_secure, conflict.incomingName, conflict.keyword, conflict.secureName)
    is ImportConflict.KeywordIsTaken ->
        uiText(R.string.import_conflict_keyword_taken, conflict.incomingName, conflict.idMatchName, conflict.keyword, conflict.ownerName)
    is ImportConflict.SecureIdIsOrdinary -> uiText(R.string.import_conflict_secure_id, conflict.incomingName, conflict.ordinaryName)
    is ImportConflict.KeywordBelongsToSecure ->
        uiText(R.string.import_conflict_belongs_to_secure, conflict.keyword, conflict.secureName)
    is ImportConflict.KeywordBelongsToOrdinary ->
        uiText(R.string.import_conflict_belongs_to_ordinary, conflict.keyword, conflict.ordinaryName)
    is ImportConflict.SecureKeywordIsTaken ->
        uiText(R.string.import_conflict_secure_keyword, conflict.incomingName, conflict.keyword, conflict.ownerName)
}
