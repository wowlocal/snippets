package com.khm.snippets.android.data.fake

import com.khm.snippets.android.data.Deletion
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
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.interchange.SnippetLinkReview
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.text.FoundationText
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID
import com.khm.snippets.core.merge.FieldMerge
import com.khm.snippets.core.merge.LocalMerge

/**
 * [LibraryRepository] over [FakeLibraryStore]: the store rules of the porting brief (blank
 * drafts, undo tokens, the duplicate rule) without persistence. Deterministic; a test steers it
 * through [FakeControls].
 */
class FakeLibraryRepository(
    private val store: FakeLibraryStore,
    private val controls: FakeControls = FakeControls(),
) : LibraryRepository {
    private class DeletedSnippet(val token: UndoToken, val snippet: Snippet, val index: Int)

    private val undoLock = Any()
    private val deleted = ArrayDeque<DeletedSnippet>()
    private var undoSerial = 0L
    private var blankDraftId: UUID? = null

    private val problem = MutableStateFlow<SaveProblem?>(null)

    /** Copies "of an earlier run", for the dialog that offers them. */
    val unsaved: MutableList<Pair<UnsavedLibrary, List<Snippet>>> = ArrayList()

    override val snapshot: StateFlow<LibrarySnapshot> get() = store.snapshot
    override val saveProblem: StateFlow<SaveProblem?> = problem.asStateFlow()

    /** The vault's side of [update]: whether it kept the text, null when it could not write. */
    internal var keepSecurely: (id: UUID, typed: Snippet) -> Boolean? = { _, _ -> false }

    /** What the next [startEmpty] finds. */
    @Volatile var nextEmptyStart = EmptyStart.Started

    /** What [saveProblem] reports from now on. */
    fun setSaveProblem(value: SaveProblem?) {
        problem.value = value
    }

    override suspend fun create(draft: NewSnippet): Outcome<UUID, LibraryError> = write {
        val tags = SnippetTagging.normalizedTags(draft.tags)
        val keyword = Snippet.sanitizedKeyword(draft.keyword)
        val isBlank = draft.name.isEmpty() && draft.content.isEmpty() && tags.isEmpty() && keyword.isEmpty()
        store.mutate {
            val remembered = blankDraftId?.let { id -> ordinary.firstOrNull { it.id == id } }
            if (isBlank && remembered != null && remembered.isBlankDraft()) {
                return@mutate Outcome.Success(remembered.id)
            }
            val now = store.now()
            val snippet = Snippet(
                name = draft.name, keyword = keyword, content = draft.content, tags = tags,
                isEnabled = draft.isEnabled, createdAt = now, updatedAt = now,
            )
            ordinary.add(0, snippet)
            blankDraftId = if (isBlank) snippet.id else blankDraftId
            Outcome.Success(snippet.id)
        }
    }

    override suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?): Outcome<Unit, LibraryError> = update(id, edit, base, comesBack = true)

    override suspend fun updateSecure(id: UUID, edit: SnippetEdit, base: Snippet): Outcome<Unit, LibraryError> = update(id, edit, base, comesBack = false)

    private suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?, comesBack: Boolean): Outcome<Unit, LibraryError> = write {
        val typed = base?.takeIf { edit.content != null && edit.content != it.content && store.read { id in secure } }?.edited(edit, withContent = true)
        val isKept = typed != null && (keepSecurely(id, typed) ?: return@write Outcome.Failure(LibraryError.VaultRefused(VaultError.WriteFailed)))
        val found = store.mutate {
            val index = ordinaryIndex(id)
            when {
                index >= 0 -> {
                    val (merged, copy) = if (base == null) null to null else LocalMerge.mergeEdit(base, base.edited(edit, withContent = true), ordinary[index])
                    ordinary[index] = merged?.copy(updatedAt = store.now()) ?: ordinary[index].edited(edit, withContent = true)
                    if (copy != null) ordinary += copy
                    true
                }
                id !in secure && base != null && comesBack -> {
                    ordinary.add(0, base.edited(edit, withContent = true))
                    true
                }
                id in secure -> {
                    typed?.takeIf { !isKept }?.let {
                        val copyId = LocalMerge.typedCopyIds(id, it.content).first { copy ->
                            val index = ordinaryIndex(copy)
                            if (index >= 0) ordinary[index].content == it.content else copy !in secure
                        }
                        if (ordinaryIndex(copyId) < 0) ordinary += LocalMerge.typedCopy(id, it, store.now(), copyId)
                    }
                    val record = secure.getValue(id)
                    val tags = edit.tags?.let { if (base == null) it else FieldMerge.mergeTags(base.tags, it, record.shell.tags, localWins = true) }
                    secure[id] = record.copy(shell = record.shell.edited(edit.copy(tags = tags), withContent = false))
                    true
                }
                else -> false
            }
        }
        when {
            !found -> Outcome.Failure(LibraryError.NotFound)
            else -> controls.saveError?.let { Outcome.Failure(it) } ?: Outcome.Success(Unit)
        }
    }

    override suspend fun flush(): Outcome<Unit, LibraryError> {
        controls.pause()
        return controls.saveError?.let { Outcome.Failure(it) } ?: Outcome.Success(Unit)
    }

    override suspend fun discardBlankDraft(id: UUID): Boolean {
        controls.pause()
        if (blankDraftId != id) return false
        return store.mutate {
            val index = ordinaryIndex(id)
            if (index < 0 || !ordinary[index].isBlankDraft()) return@mutate false
            ordinary.removeAt(index)
            blankDraftId = null
            true
        }
    }

    override suspend fun delete(id: UUID): Outcome<Deletion, LibraryError> = write {
        store.mutate {
            val index = ordinaryIndex(id)
            if (index >= 0) {
                val snippet = ordinary.removeAt(index)
                val token = remember(snippet, index)
                return@mutate Outcome.Success(Deletion(id, snippet.displayName, wasSecure = false, undo = token))
            }
            val record = secure.remove(id) ?: return@mutate Outcome.Failure(LibraryError.NotFound)
            Outcome.Success(Deletion(id, record.shell.displayName, wasSecure = true, undo = null))
        }
    }

    override suspend fun restore(token: UndoToken): Outcome<Unit, LibraryError> = write {
        val entry = synchronized(undoLock) {
            deleted.firstOrNull { it.token == token }?.also { deleted.remove(it) }
        } ?: return@write Outcome.Failure(LibraryError.UndoUnavailable)
        store.mutate {
            if (ordinaryIndex(entry.snippet.id) < 0 && entry.snippet.id !in secure) {
                ordinary.add(minOf(entry.index, ordinary.size), entry.snippet)
            }
        }
        Outcome.Success(Unit)
    }

    override suspend fun duplicate(id: UUID): Outcome<UUID, LibraryError> = write {
        store.mutate {
            val index = ordinaryIndex(id)
            if (index < 0) {
                return@mutate Outcome.Failure(if (id in secure) LibraryError.NotAvailableForSecure else LibraryError.NotFound)
            }
            val source = ordinary[index]
            val trimmedName = FoundationText.trimWhitespaceAndNewlines(source.name)
            val now = store.now()
            val copy = Snippet(
                name = if (trimmedName.isEmpty()) "" else "$trimmedName Copy",
                keyword = source.keyword,
                content = source.content,
                tags = source.tags,
                // Two enabled entries must never share a keyword.
                isEnabled = source.isEnabled && source.normalizedKeyword.isEmpty(),
                isPinned = source.isPinned,
                createdAt = now,
                updatedAt = now,
            )
            ordinary.add(index + 1, copy)
            Outcome.Success(copy.id)
        }
    }

    override suspend fun setPinned(id: UUID, pinned: Boolean): Outcome<Unit, LibraryError> =
        update(id, SnippetEdit(isPinned = pinned))

    override suspend fun setEnabled(id: UUID, enabled: Boolean): Outcome<Unit, LibraryError> =
        update(id, SnippetEdit(isEnabled = enabled))

    override suspend fun toggleTag(id: UUID, tag: String): Outcome<Unit, LibraryError> {
        val entry = store.snapshot.value.entry(id) ?: return Outcome.Failure(LibraryError.NotFound)
        val key = SnippetTagging.filterKey(tag)
        val current = entry.snippet.tags
        val without = current.filterNot { SnippetTagging.filterKey(it) == key }
        return update(id, SnippetEdit(tags = if (without.size == current.size) current + tag else without))
    }

    override suspend fun shareLink(id: UUID): Outcome<String, LibraryError> {
        controls.pause()
        val entry = store.snapshot.value.entry(id) ?: return Outcome.Failure(LibraryError.NotFound)
        if (entry.isSecure) return Outcome.Failure(LibraryError.NotAvailableForSecure)
        return Outcome.Success(SnippetDeepLink.url(entry.snippet, isSecure = false))
    }

    override suspend fun importSnippets(snippets: List<Snippet>): Outcome<Int, LibraryError> = write {
        if (snippets.isEmpty()) return@write Outcome.Failure(LibraryError.EmptyImport)
        store.mutate {
            val conflicts = ImportRules.conflicts(snippets, ordinary, secure.values.map { it.shell })
            if (conflicts.isNotEmpty()) return@mutate Outcome.Failure(LibraryError.ImportConflicts(conflicts))
            for (incoming in snippets) ImportRules.upsert(ImportRules.normalized(incoming), ordinary)
            Outcome.Success(snippets.size)
        }
    }

    override suspend fun importShared(snippet: Snippet, reviewedReplacement: Snippet?): Outcome<UUID, LibraryError> = write {
        store.mutate {
            if (SnippetLinkReview.replacementTarget(snippet, ordinary) != reviewedReplacement) {
                return@mutate Outcome.Failure(LibraryError.ChangedSinceReview)
            }
            val conflicts = ImportRules.conflicts(listOf(snippet), ordinary, secure.values.map { it.shell })
            if (conflicts.isNotEmpty()) return@mutate Outcome.Failure(LibraryError.ImportConflicts(conflicts))
            Outcome.Success(ImportRules.upsert(ImportRules.normalized(snippet).copy(isEnabled = false), ordinary))
        }
    }

    override suspend fun checkRecovery(snippets: List<Snippet>): Outcome<Int, LibraryError> {
        controls.pause()
        if (store.snapshot.value.availability != LibraryAvailability.Quarantined) return Outcome.Failure(LibraryError.RecoveryNotRequired)
        val conflicts = store.read { ImportRules.conflicts(snippets, emptyList(), secure.values.map { it.shell }) }
        return if (conflicts.isEmpty()) Outcome.Success(snippets.size) else Outcome.Failure(LibraryError.ImportConflicts(conflicts))
    }

    /** Ends the quarantine at once: there is no `Check Again` behind [FakeSyncController]. */
    override suspend fun recoverWith(snippets: List<Snippet>): Outcome<Int, LibraryError> {
        val checked = checkRecovery(snippets)
        if (checked is Outcome.Failure) return checked
        controls.writeError?.let { return Outcome.Failure(it) }
        store.mutate {
            ordinary.clear()
            snippets.mapTo(ordinary, ImportRules::normalized)
            availability = LibraryAvailability.Ready
        }
        return checked
    }

    override suspend fun startEmpty(): Outcome<EmptyStart, LibraryError> = when (nextEmptyStart) {
        EmptyStart.Started -> when (val started = recoverWith(emptyList())) {
            is Outcome.Success -> Outcome.Success(EmptyStart.Started)
            is Outcome.Failure -> started
        }
        EmptyStart.LibraryIsBack -> {
            store.mutate { availability = LibraryAvailability.Ready }
            Outcome.Success(EmptyStart.LibraryIsBack)
        }
        EmptyStart.DamagedFileIsBack -> Outcome.Success(EmptyStart.DamagedFileIsBack)
    }

    override suspend fun unsavedLibraries(): List<UnsavedLibrary> {
        controls.pause()
        return unsaved.map { it.first }
    }

    override suspend fun restoreUnsaved(copy: UnsavedLibrary): Outcome<Unit, LibraryError> {
        controls.pause()
        controls.writeError?.let { return Outcome.Failure(it) }
        val snippets = unsaved.firstOrNull { it.first === copy }?.second ?: return Outcome.Failure(LibraryError.NotFound)
        store.mutate {
            for (snippet in snippets) ImportRules.upsert(ImportRules.normalized(snippet), ordinary)
            availability = LibraryAvailability.Ready
        }
        discardUnsaved(copy)
        return Outcome.Success(Unit)
    }

    override suspend fun discardUnsaved(copy: UnsavedLibrary) {
        unsaved.removeAll { it.first === copy }
    }

    override suspend fun exportableSnippets(): Outcome<List<Snippet>, LibraryError> {
        controls.pause()
        if (store.snapshot.value.availability != LibraryAvailability.Ready) return Outcome.Failure(LibraryError.RecoveryRequired)
        return Outcome.Success(store.read { ordinary.toList() })
    }

    private fun remember(snippet: Snippet, index: Int): UndoToken = synchronized(undoLock) {
        deleted.removeAll { it.snippet.id == snippet.id }
        val token = UndoToken(snippet.id, ++undoSerial)
        deleted.addLast(DeletedSnippet(token, snippet, index))
        while (deleted.size > MAX_UNDO_TOKENS) deleted.removeFirst()
        token
    }

    private suspend fun <T> write(block: suspend () -> Outcome<T, LibraryError>): Outcome<T, LibraryError> {
        controls.pause()
        if (store.snapshot.value.availability != LibraryAvailability.Ready) {
            return Outcome.Failure(LibraryError.RecoveryRequired)
        }
        controls.writeError?.let { return Outcome.Failure(it) }
        return block()
    }

    private fun Snippet.edited(edit: SnippetEdit, withContent: Boolean): Snippet {
        val changed = copy(
            name = edit.name ?: name,
            keyword = edit.keyword?.let(Snippet::sanitizedKeyword) ?: keyword,
            content = if (withContent) edit.content ?: content else content,
            tags = edit.tags?.let(SnippetTagging::normalizedTags) ?: tags,
            isEnabled = edit.isEnabled ?: isEnabled,
            isPinned = edit.isPinned ?: isPinned,
        )
        return if (changed == this) this else changed.copy(updatedAt = store.now())
    }

    private fun Snippet.isBlankDraft(): Boolean =
        name.isEmpty() && normalizedKeyword.isEmpty() && content.isEmpty() && tags.isEmpty()

    private companion object {
        const val MAX_UNDO_TOKENS = 50
    }
}
