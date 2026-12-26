package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.Deletion
import com.khm.snippets.android.data.ImportConflict
import com.khm.snippets.android.data.EmptyStart
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SaveProblem
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.UndoToken
import com.khm.snippets.android.data.UnsavedLibrary
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticFailure
import com.khm.snippets.core.diagnostics.DiagnosticFailureFamily
import com.khm.snippets.core.diagnostics.DiagnosticStorageArea
import com.khm.snippets.core.diagnostics.DiagnosticStorageOperation
import com.khm.snippets.core.diagnostics.DiagnosticStorageState
import com.khm.snippets.core.diagnostics.Diagnostics
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.search.SnippetLibraryProjection
import com.khm.snippets.core.store.DeletionToken
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.LibraryState
import com.khm.snippets.core.store.LibraryStore
import com.khm.snippets.core.store.LinkReview
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreFailure
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.store.UnsavedCopy
import com.khm.snippets.core.store.WriteFailure
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.Collections
import java.util.LinkedHashMap
import java.util.Locale
import java.util.UUID
import com.khm.snippets.core.store.ImportConflict as StoreConflict

/**
 * [LibraryRepository] over `core.store.LibraryStore`.
 *
 * The store shows a change the moment its function returns; what is added here is the
 * [LibrarySnapshot] of it (display order, tag counts), which is built off the main thread and
 * published before the call returns. Changes that come from elsewhere (the vault, later sync)
 * arrive through [LibraryStore.state].
 *
 * Every call goes to the store before anything suspends, so calls started one after the other
 * take effect in that order: a [flush] covers the edits called before it.
 *
 * @param scope Follows the store for as long as the process lives.
 * @param keepSecurely Puts text typed for an entry that is secure now into the vault, if that is open.
 */
class CoreLibraryRepository(
    private val store: LibraryStore,
    scope: CoroutineScope,
    private val keepSecurely: (id: UUID, typed: Snippet) -> Boolean,
    private val diagnostics: Diagnostics = Diagnostics.None,
    private val dispatcher: CoroutineDispatcher = Dispatchers.Default,
    private val tagOrder: () -> Comparator<String> = { SnippetLibraryProjection.collatingTagOrder(Locale.getDefault()) },
) : LibraryRepository {
    private val building = Mutex()
    private val published = MutableStateFlow(LibrarySnapshot.Loading)
    private val problem = MutableStateFlow<SaveProblem?>(null)

    /** The newest tokens only, as the store keeps them. */
    private val undoTokens: MutableMap<UndoToken, DeletionToken> = Collections.synchronizedMap(
        object : LinkedHashMap<UndoToken, DeletionToken>() {
            override fun removeEldestEntry(eldest: Map.Entry<UndoToken, DeletionToken>): Boolean = size > MAXIMUM_UNDO_TOKENS
        },
    )

    @Volatile
    private var undoSerial = 0L

    override val snapshot: StateFlow<LibrarySnapshot> = published.asStateFlow()
    override val saveProblem: StateFlow<SaveProblem?> = problem.asStateFlow()

    init {
        scope.launch(dispatcher) {
            store.state.collect { state ->
                follow(state)
                show()
            }
        }
    }

    override suspend fun create(draft: NewSnippet): Outcome<UUID, LibraryError> =
        changing { store.create(draft.name, draft.content, draft.tags, draft.keyword, draft.isEnabled) }

    override suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?): Outcome<Unit, LibraryError> {
        val changes = SnippetChanges(edit.name, edit.keyword, edit.content, edit.tags, edit.isEnabled, edit.isPinned)
        val result = changing { store.update(id, changes, base, keepSecurely = keepSecurely) }
        // Without a base there is nothing to keep the body for. The entry moved into the vault while its editor still had the ordinary body.
        if (edit.content != null && result == Outcome.Failure(LibraryError.NotAvailableForSecure)) {
            return changing { store.update(id, changes.copy(content = null)) }
        }
        return result
    }

    override suspend fun updateSecure(id: UUID, edit: SnippetEdit, base: Snippet): Outcome<Unit, LibraryError> = changing {
        store.update(id, SnippetChanges(edit.name, edit.keyword, null, edit.tags, edit.isEnabled, edit.isPinned), base, comesBack = false)
    }

    override suspend fun flush(): Outcome<Unit, LibraryError> = store.flush().toOutcome()

    override suspend fun discardBlankDraft(id: UUID): Boolean = store.discardBlankDraft(id).also { show() }

    override suspend fun delete(id: UUID): Outcome<Deletion, LibraryError> = when (val result = changing { store.delete(id) }) {
        is Outcome.Failure -> result
        is Outcome.Success -> {
            val deletion = result.value
            Outcome.Success(Deletion(deletion.id, deletion.name, deletion.wasSecure, deletion.undo?.let { issue(id, it) }))
        }
    }

    private fun issue(id: UUID, token: DeletionToken): UndoToken = synchronized(undoTokens) {
        undoSerial += 1
        UndoToken(id, undoSerial).also { undoTokens[it] = token }
    }

    /** `Success` also when the entry is there again already: it is newer and stays as it is. */
    override suspend fun restore(token: UndoToken): Outcome<Unit, LibraryError> {
        val stored = undoTokens.remove(token) ?: return Outcome.Failure(LibraryError.UndoUnavailable)
        return changing { store.restore(stored) }.asUnit()
    }

    override suspend fun duplicate(id: UUID): Outcome<UUID, LibraryError> = changing { store.duplicate(id) }

    override suspend fun setPinned(id: UUID, pinned: Boolean): Outcome<Unit, LibraryError> = changing { store.setPinned(id, pinned) }

    override suspend fun setEnabled(id: UUID, enabled: Boolean): Outcome<Unit, LibraryError> = changing { store.setEnabled(id, enabled) }

    override suspend fun toggleTag(id: UUID, tag: String): Outcome<Unit, LibraryError> = changing { store.toggleTag(id, tag) }

    override suspend fun shareLink(id: UUID): Outcome<String, LibraryError> = store.shareLink(id).toOutcome()

    override suspend fun importSnippets(snippets: List<Snippet>): Outcome<Int, LibraryError> = changing { store.importSnippets(snippets) }

    override suspend fun importShared(snippet: Snippet, reviewedReplacement: Snippet?): Outcome<UUID, LibraryError> =
        changing { store.acceptLink(LinkReview(SnippetDeepLink.Kind.SHARE, snippet.copy(isEnabled = false), reviewedReplacement)) }

    override suspend fun checkRecovery(snippets: List<Snippet>): Outcome<Int, LibraryError> = store.checkRecoveryCandidate(snippets).toOutcome()

    override suspend fun recoverWith(snippets: List<Snippet>): Outcome<Int, LibraryError> = changing { store.replaceQuarantinedLibrary(snippets) }

    override suspend fun startEmpty(): Outcome<EmptyStart, LibraryError> = when (val result = changing { store.startEmptyLibrary() }) {
        is Outcome.Failure -> result
        is Outcome.Success -> Outcome.Success(
            when (result.value) {
                LibraryStore.EmptyStart.STARTED -> EmptyStart.Started
                LibraryStore.EmptyStart.LIBRARY_IS_BACK -> EmptyStart.LibraryIsBack
                LibraryStore.EmptyStart.DAMAGED_FILE_IS_BACK -> EmptyStart.DamagedFileIsBack
            },
        )
    }

    override suspend fun unsavedLibraries(): List<UnsavedLibrary> =
        store.unsavedCopies().map { UnsavedLibrary(AppleTime.fromUnixMillis(it.savedAtMillis), it.snippets.size, it) }

    override suspend fun restoreUnsaved(copy: UnsavedLibrary): Outcome<Unit, LibraryError> {
        val stored = copy.handle as? UnsavedCopy ?: return Outcome.Failure(LibraryError.NotFound)
        if (store.state.value.phase != LibraryPhase.QUARANTINED) return changing { store.restoreUnsaved(stored) }
        return changing { store.replaceQuarantinedLibrary(stored.snippets) }.asUnit().also {
            if (it is Outcome.Success) store.discardUnsaved(stored)
        }
    }

    override suspend fun discardUnsaved(copy: UnsavedLibrary) {
        (copy.handle as? UnsavedCopy)?.let { store.discardUnsaved(it) }
    }

    override suspend fun exportableSnippets(): Outcome<List<Snippet>, LibraryError> = store.exportableSnippets().toOutcome()

    private suspend fun <T> changing(change: suspend () -> StoreResult<T>): Outcome<T, LibraryError> {
        val result = change()
        show()
        return result.toOutcome()
    }

    /** Publishes the store's current library, unless that has been done. */
    internal suspend fun show() {
        if (store.state.value.revision <= published.value.revision) return
        withContext(dispatcher) {
            building.withLock {
                val state = store.state.value
                if (state.revision <= published.value.revision) return@withLock
                published.value = LibrarySnapshot.build(
                    ordinary = state.ordinary,
                    secureShells = state.secureShells,
                    revision = state.revision,
                    availability = when (state.phase) {
                        LibraryPhase.LOADING -> LibraryAvailability.Loading
                        LibraryPhase.READY -> LibraryAvailability.Ready
                        LibraryPhase.QUARANTINED -> LibraryAvailability.Quarantined
                    },
                    tagOrder = tagOrder(),
                    isMissing = state.isMissing,
                )
            }
        }
    }

    private var lastPhase = LibraryPhase.LOADING

    /** Says in the log and in [saveProblem] what the store reports, once per change. */
    private fun follow(state: LibraryState) {
        if (state.phase == LibraryPhase.QUARANTINED && lastPhase != LibraryPhase.QUARANTINED) {
            diagnostics.record(DiagnosticEvent.StorageState(DiagnosticStorageArea.LIBRARY, DiagnosticStorageState.QUARANTINED))
        }
        lastPhase = state.phase
        val before = problem.value
        val now = state.writeFailure?.let { problemOf(it.cause) }
        if (now == before) return
        problem.value = now
        diagnostics.record(
            if (now != null) {
                DiagnosticEvent.StorageFailure(DiagnosticStorageArea.LIBRARY, DiagnosticStorageOperation.WRITE, failureOf(now))
            } else {
                DiagnosticEvent.StorageState(DiagnosticStorageArea.LIBRARY, DiagnosticStorageState.RECOVERED)
            },
        )
    }

    private fun failureOf(problem: SaveProblem) = DiagnosticFailure(
        if (problem == SaveProblem.Storage) DiagnosticFailureFamily.IO else DiagnosticFailureFamily.OTHER,
        problem.ordinal,
    )

    private fun problemOf(cause: WriteFailure.Cause): SaveProblem = when (cause) {
        WriteFailure.Cause.BUSY -> SaveProblem.Busy
        WriteFailure.Cause.IO -> SaveProblem.Storage
        WriteFailure.Cause.UNREADABLE -> SaveProblem.FileUnreadable
        WriteFailure.Cause.NOT_REPRESENTABLE -> SaveProblem.NotWritable
    }

    private companion object {
        const val MAXIMUM_UNDO_TOKENS = 50
    }
}

private fun Outcome<*, LibraryError>.asUnit(): Outcome<Unit, LibraryError> = when (this) {
    is Outcome.Success -> Outcome.Success(Unit)
    is Outcome.Failure -> this
}

private fun <T> StoreResult<T>.toOutcome(): Outcome<T, LibraryError> = when (this) {
    is StoreResult.Success -> Outcome.Success(value)
    is StoreResult.Failure -> Outcome.Failure(errorOf(reason))
}

private fun errorOf(failure: StoreFailure): LibraryError = when (failure) {
    StoreFailure.NotLoaded, StoreFailure.RecoveryRequired -> LibraryError.RecoveryRequired
    StoreFailure.RecoveryNotRequired -> LibraryError.RecoveryNotRequired
    StoreFailure.NotFound -> LibraryError.NotFound
    StoreFailure.NotAvailableForSecure -> LibraryError.NotAvailableForSecure
    StoreFailure.UndoUnavailable -> LibraryError.UndoUnavailable
    StoreFailure.EmptyImport -> LibraryError.EmptyImport
    is StoreFailure.ImportConflicts -> LibraryError.ImportConflicts(failure.conflicts.map(::conflictOf))
    // The app reads links itself; a refused one never reaches the store.
    is StoreFailure.InvalidLink, StoreFailure.LinkReviewOutdated -> LibraryError.ChangedSinceReview
    is StoreFailure.WriteFailed -> LibraryError.WriteFailed
    is StoreFailure.VaultRefused -> when (val error = vaultErrorOf(failure.cause)) {
        VaultError.SnippetMissing -> LibraryError.NotFound
        else -> LibraryError.VaultRefused(error)
    }
}

private fun conflictOf(conflict: StoreConflict): ImportConflict = when (conflict) {
    is StoreConflict.RepeatedId -> ImportConflict.DuplicateId(conflict.firstName, conflict.secondName)
    is StoreConflict.RepeatedKeyword -> ImportConflict.DuplicateKeyword(conflict.keyword, conflict.firstName, conflict.secondName)
    is StoreConflict.IdIsSecure -> ImportConflict.IdIsSecure(conflict.name)
    is StoreConflict.KeywordIsSecure -> ImportConflict.KeywordIsSecure(conflict.name, conflict.keyword, conflict.secureName)
    is StoreConflict.KeywordIsTaken ->
        ImportConflict.KeywordIsTaken(conflict.name, conflict.idMatchName, conflict.keyword, conflict.ownerName)
}
