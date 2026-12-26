package com.khm.snippets.android.data

import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.flow.StateFlow
import java.util.UUID

/** What [LibraryRepository.startEmpty] did. */
enum class EmptyStart {
    Started,

    /** The library could be read again. Nothing was replaced. */
    LibraryIsBack,

    /** Where the file was gone, there is one that cannot be read. Nothing was replaced. */
    DamagedFileIsBack,
}

/**
 * The library as the UI reads and changes it: ordinary snippets and the metadata of secure ones,
 * in one list. Every function is main-safe and returns a typed [Outcome]; none throws for an
 * expected failure.
 *
 * Changes are visible in [snapshot] before the function returns. Writing to disk may lag behind
 * (autosave): [flush] waits for it, and [saveProblem] says while it does not work. A change of a
 * secure entry is the exception: it is on disk when the function returns, or it did not happen
 * ([LibraryError.VaultRefused]).
 */
interface LibraryRepository {
    /** The current library. Starts as [LibrarySnapshot.Loading]. */
    val snapshot: StateFlow<LibrarySnapshot>

    /**
     * Set while accepted changes cannot be written. They are in memory, the store keeps trying,
     * and it is null again once everything is on disk.
     */
    val saveProblem: StateFlow<SaveProblem?>

    /**
     * Creates an ordinary, enabled entry without a keyword and returns its id. A blank [draft]
     * reuses the blank draft created last when it is still blank.
     */
    suspend fun create(draft: NewSnippet = NewSnippet()): Outcome<UUID, LibraryError>

    /**
     * Applies [edit] to an ordinary entry or to the metadata of a secure one. A no-op edit
     * succeeds without touching `updatedAt`. Duplicate keywords are allowed: the editor warns.
     *
     * @param base The ordinary entry as it was when the user began to type, for an edit that waited
     *   on screen while sync could change the library. The edit wins, and no body is lost: one that
     *   came meanwhile is kept as a conflict copy, an entry deleted elsewhere comes back, and text
     *   for an entry that was made secure elsewhere is kept as a conflict copy: a secure one while
     *   the vault is open, else an ordinary one with one of the [LocalMerge.typedCopyIds], as Swift
     *   keeps it. An open vault that cannot write refuses the edit with [LibraryError.VaultRefused].
     */
    suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet? = null): Outcome<Unit, LibraryError>

    /**
     * [update] for the metadata of a secure entry: tags that came meanwhile stay. An entry that is
     * gone stays gone, because only [SecureVault.updateBody] has what would bring it back.
     */
    suspend fun updateSecure(id: UUID, edit: SnippetEdit, base: Snippet): Outcome<Unit, LibraryError>

    /** Waits until every accepted change is written. Call on blur, on leaving a screen, on stop. */
    suspend fun flush(): Outcome<Unit, LibraryError>

    /**
     * Removes the entry [id] if it is the remembered blank draft and still has nothing in its
     * name, keyword, content and tags. A single space is somebody's text. Returns true when it
     * was removed.
     */
    suspend fun discardBlankDraft(id: UUID): Boolean

    /**
     * Deletes an entry. An ordinary deletion carries an [UndoToken]; a secure one does not.
     * Deleting a secure entry needs no authentication.
     */
    suspend fun delete(id: UUID): Outcome<Deletion, LibraryError>

    /**
     * Puts back exactly the entry a deletion removed, at its original position, without
     * reverting anything done since. Works once per token.
     */
    suspend fun restore(token: UndoToken): Outcome<Unit, LibraryError>

    /**
     * Copies an ordinary entry: name plus ` Copy` (a blank name stays blank), same keyword,
     * content, tags and pin. The copy is disabled when the source was enabled and has a keyword,
     * so two enabled entries never share one. Returns the id of the copy.
     */
    suspend fun duplicate(id: UUID): Outcome<UUID, LibraryError>

    suspend fun setPinned(id: UUID, pinned: Boolean): Outcome<Unit, LibraryError>

    suspend fun setEnabled(id: UUID, enabled: Boolean): Outcome<Unit, LibraryError>

    /** Removes the tag with the same folded key, else appends [tag]. */
    suspend fun toggleTag(id: UUID, tag: String): Outcome<Unit, LibraryError>

    /** `snippets://share?data=…` for an ordinary entry. A secure entry is refused. */
    suspend fun shareLink(id: UUID): Outcome<String, LibraryError>

    /**
     * Import hook: merges [snippets] by id, then by keyword, as one undoable step. Any conflict
     * refuses the whole import. Returns the number of incoming records.
     */
    suspend fun importSnippets(snippets: List<Snippet>): Outcome<Int, LibraryError>

    /**
     * Installs the entry of a share link the user accepted, disabled whatever [snippet] says. It
     * replaces the ordinary entry with the same id, else the one with the same keyword (keeping
     * that entry's id and creation date), else it is added at the top. Returns the entry's id.
     *
     * @param reviewedReplacement The entry the user was told this replaces, exactly as it was
     *   then, or null. When it is not what would be replaced now, nothing happens
     *   ([LibraryError.ChangedSinceReview]).
     */
    suspend fun importShared(snippet: Snippet, reviewedReplacement: Snippet?): Outcome<UUID, LibraryError>

    /**
     * Whether [snippets] could replace the quarantined library, checked before the user is asked
     * to: no conflict inside the file or with a secure entry. Returns their number; changes
     * nothing.
     */
    suspend fun checkRecovery(snippets: List<Snippet>): Outcome<Int, LibraryError>

    /**
     * The explicit recovery of a quarantined library: [snippets] replace it completely, the
     * unreadable file stays preserved, secure entries are untouched. Returns their number. The
     * library stays quarantined until [SyncRecoveryAction.CheckAgain] was performed.
     */
    suspend fun recoverWith(snippets: List<Snippet>): Outcome<Int, LibraryError>

    /**
     * Starts the quarantined library empty, for whoever fetches the snippets from sync again or
     * wants none of them. A damaged file stays preserved, secure entries are untouched. A library
     * that has come back since the user was asked is not replaced: looking for it and starting
     * empty are one step. As after [recoverWith], [SyncRecoveryAction.CheckAgain] has to follow,
     * unless the answer is [EmptyStart.DamagedFileIsBack].
     */
    suspend fun startEmpty(): Outcome<EmptyStart, LibraryError>

    /**
     * What an earlier run of the app could not save before it ended, oldest first. Only copies
     * that hold something this library does not. Ask once the library is loaded.
     */
    suspend fun unsavedLibraries(): List<UnsavedLibrary>

    /**
     * Brings [copy] back. Into the library it was made from it goes as the newer version, into one
     * that has changed since it is merged and nothing is deleted. Replaces a quarantined library
     * as [recoverWith] does. The copy is gone once the result is saved.
     */
    suspend fun restoreUnsaved(copy: UnsavedLibrary): Outcome<Unit, LibraryError>

    suspend fun discardUnsaved(copy: UnsavedLibrary)

    /** Export hook: the ordinary snippets, in storage order. Secure entries are never included. */
    suspend fun exportableSnippets(): Outcome<List<Snippet>, LibraryError>
}
