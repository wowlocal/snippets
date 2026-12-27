package com.khm.snippets.android.feature.processtext

import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.LibraryQuery
import com.khm.snippets.android.data.LibraryQueryEngine
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.feature.library.LibraryRowMapper
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.CopyResult
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.InsertResult
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.errorDialog
import com.khm.snippets.android.feature.shared.toUuidOrNull
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.feature.shared.vaultErrorText
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.ui.model.SnippetRowUi
import com.khm.snippets.core.diagnostics.DiagnosticDeliveryOutcome
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticKeyword
import com.khm.snippets.core.diagnostics.DiagnosticSelection
import com.khm.snippets.core.diagnostics.DiagnosticSnippetKind
import com.khm.snippets.core.diagnostics.Diagnostics
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** What the list area of Insert Snippet shows. */
enum class ProcessTextContent { Loading, Rows, EmptyLibrary, NoMatch, Unreadable }

/**
 * @param showsSecure A secure body was approved: the window must not be captured from now on.
 */
@Immutable
data class ProcessTextUiState(
    val content: ProcessTextContent = ProcessTextContent.Loading,
    val rows: List<SnippetRowUi> = emptyList(),
    val showsSecure: Boolean = false,
    val dialog: AppDialog? = null,
)

sealed interface ProcessTextEffect {
    /** Hands [text] to the calling app, which replaces the selection. */
    class Return(val text: String) : ProcessTextEffect {
        override fun toString(): String = "Return(<hidden>)"
    }

    /** The text is on the clipboard: say so in a toast and close. */
    data class Copied(val message: UiText) : ProcessTextEffect
    data class ShowSnackbar(val message: UiText) : ProcessTextEffect
    data object OpenSecuritySettings : ProcessTextEffect
}

/**
 * PROCESS-TEXT (screens-system.md §1): the library's search over every entry, and one choice.
 *
 * @param initialQuery The selection, when it was short enough to be a search ([queryOf]).
 * @param isReadOnly The calling app cannot take a replacement: a choice is copied instead.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ProcessTextViewModel(
    initialQuery: String,
    val isReadOnly: Boolean,
    library: LibraryRepository,
    private val queryEngine: LibraryQueryEngine,
    private val operations: SnippetOperations,
    time: TimeFormatter,
    private val diagnostics: Diagnostics,
    private val defaultDispatcher: CoroutineDispatcher,
) : ViewModel() {
    private val snapshot = library.snapshot
    private val mapper = LibraryRowMapper(time)
    private val state = MutableStateFlow(ProcessTextUiState())
    private val effectChannel = EffectChannel<ProcessTextEffect>()
    private val queryText = MutableStateFlow(initialQuery)
    private var isChoosing = false

    val uiState: StateFlow<ProcessTextUiState> = state.asStateFlow()
    val effects: Flow<ProcessTextEffect> = effectChannel.flow

    /** Memory only: it starts as text of another app, which never reaches saved state. */
    var query: String by mutableStateOf(initialQuery)
        private set

    init {
        viewModelScope.launch {
            combine(snapshot, queryText, ::Pair).mapLatest { (library, text) ->
                val result = queryEngine.search(library, LibraryQuery(text))
                // No tags and no time in this list; the row draws nothing for them.
                val rows = withContext(defaultDispatcher) { result.rows.map { mapper.row(it).copy(tags = emptyList(), time = "") } }
                val content = when {
                    library.availability == LibraryAvailability.Loading -> ProcessTextContent.Loading
                    library.availability == LibraryAvailability.Quarantined -> ProcessTextContent.Unreadable
                    rows.isNotEmpty() -> ProcessTextContent.Rows
                    library.entries.isEmpty() -> ProcessTextContent.EmptyLibrary
                    else -> ProcessTextContent.NoMatch
                }
                content to rows
            }.collect { (content, rows) -> state.update { it.copy(content = content, rows = rows) } }
        }
    }

    fun onQueryChange(text: String) {
        query = text
        queryText.value = text
    }

    fun onChoose(id: String) {
        val uuid = id.toUuidOrNull() ?: return
        // One choice at a time: a second tap must not stack a second prompt.
        if (isChoosing) return
        isChoosing = true
        val entry = snapshot.value.entry(uuid)
        viewModelScope.launch {
            try {
                if (isReadOnly) copy(entry, operations.copy(uuid)) else insert(entry, operations.textToInsert(uuid, ::protectWindow))
            } finally {
                isChoosing = false
            }
        }
    }

    private fun protectWindow() = state.update { it.copy(showsSecure = true) }

    private fun insert(entry: LibraryEntry?, result: InsertResult) {
        when (result) {
            is InsertResult.Text -> if (result.text.length > MAXIMUM_RESULT_LENGTH) {
                record(entry, DiagnosticDeliveryOutcome.FAILED)
                showDialog(errorDialog(R.string.error_title_copy, uiText(R.string.process_text_too_large)))
            } else {
                record(entry, DiagnosticDeliveryOutcome.INSERTED)
                effectChannel.send(ProcessTextEffect.Return(result.text))
            }
            is InsertResult.NothingToInsert -> nothing(entry, result.name)
            InsertResult.Cancelled -> record(entry, DiagnosticDeliveryOutcome.CANCELLED)
            InsertResult.Missing -> missing(entry)
            InsertResult.ClipboardUnreadable -> unreadable(entry)
            is InsertResult.Failed -> failed(entry, result.error)
        }
    }

    private fun copy(entry: LibraryEntry?, result: CopyResult) {
        when (result) {
            is CopyResult.Copied -> {
                record(entry, DiagnosticDeliveryOutcome.COPIED)
                val message = if (result.wasSecure) R.string.process_text_copied_secure else R.string.process_text_copied
                effectChannel.send(ProcessTextEffect.Copied(uiText(message, result.name)))
            }
            is CopyResult.NothingToCopy -> nothing(entry, result.name)
            CopyResult.Cancelled -> record(entry, DiagnosticDeliveryOutcome.CANCELLED)
            CopyResult.Missing -> missing(entry)
            CopyResult.ClipboardUnreadable -> unreadable(entry)
            is CopyResult.Failed -> failed(entry, result.error)
        }
    }

    private fun nothing(entry: LibraryEntry?, name: String) {
        record(entry, DiagnosticDeliveryOutcome.EMPTY)
        state.update { it.copy(showsSecure = false) }
        effectChannel.send(ProcessTextEffect.ShowSnackbar(uiText(R.string.snackbar_nothing_to_copy, name)))
    }

    private fun missing(entry: LibraryEntry?) {
        record(entry, DiagnosticDeliveryOutcome.MISSING)
        showDialog(errorDialog(R.string.error_title_copy, uiText(R.string.error_snippet_missing)))
    }

    private fun unreadable(entry: LibraryEntry?) {
        record(entry, DiagnosticDeliveryOutcome.FAILED)
        showDialog(errorDialog(R.string.error_title_copy, uiText(R.string.error_clipboard_unreadable)))
    }

    private fun failed(entry: LibraryEntry?, error: VaultError) {
        record(entry, DiagnosticDeliveryOutcome.FAILED)
        when (error) {
            VaultError.ScreenLockRequired -> showDialog(AppDialog.ScreenLockRequired)
            VaultError.NoKey, VaultError.KeyNotOnDevice, VaultError.GitVaultSetupRequired, VaultError.ICloudVaultSetupRequired ->
                effectChannel.send(ProcessTextEffect.ShowSnackbar(uiText(R.string.process_text_cannot_open)))
            is VaultError.AuthenticationBlocked -> effectChannel.send(ProcessTextEffect.ShowSnackbar(UiText.Raw(error.systemMessage)))
            else -> showDialog(errorDialog(R.string.error_title_copy, vaultErrorText(error)))
        }
    }

    private fun showDialog(dialog: AppDialog) = state.update { it.copy(dialog = dialog, showsSecure = false) }

    fun onDismissDialog() = state.update { it.copy(dialog = null) }

    fun onConfirmDialog(dialog: AppDialog) {
        onDismissDialog()
        if (dialog == AppDialog.ScreenLockRequired) effectChannel.send(ProcessTextEffect.OpenSecuritySettings)
    }

    private fun record(entry: LibraryEntry?, outcome: DiagnosticDeliveryOutcome) {
        val kind = entry?.let { if (it.isSecure) DiagnosticSnippetKind.SECURE else DiagnosticSnippetKind.ORDINARY }
        diagnostics.record(
            DiagnosticEvent.TextAction(
                outcome,
                if (isReadOnly) DiagnosticSelection.READ_ONLY else DiagnosticSelection.EDITABLE,
                kind,
                entry?.takeIf { it.isSecure }?.let { DiagnosticKeyword(it.keyword) },
            ),
        )
    }

    companion object {
        const val MAXIMUM_QUERY_LENGTH = 100

        /** An activity result travels in one binder transaction, which ends at about a megabyte. */
        const val MAXIMUM_RESULT_LENGTH = 250_000

        /**
         * The selection as a search, when it is one line of at most 100 characters. Nothing past
         * that is ever read, and the selection is kept nowhere else.
         */
        fun queryOf(selection: CharSequence?): String {
            if (selection == null || selection.length > MAXIMUM_QUERY_LENGTH) return ""
            val text = selection.toString().trim()
            return if (text.any { it == '\n' || it == '\r' }) "" else text
        }

        fun factory(container: AppContainer, initialQuery: String, isReadOnly: Boolean): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                ProcessTextViewModel(
                    initialQuery = initialQuery,
                    isReadOnly = isReadOnly,
                    library = container.library,
                    queryEngine = container.newQueryEngine(),
                    operations = container.operations,
                    time = container.timeFormatter,
                    diagnostics = container.diagnostics,
                    defaultDispatcher = container.dispatchers.default,
                )
            }
        }
    }
}
