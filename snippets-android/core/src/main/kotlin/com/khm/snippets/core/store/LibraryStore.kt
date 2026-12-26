package com.khm.snippets.core.store

import com.khm.snippets.core.backup.OrdinaryLibraryHost
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.interchange.SnippetLinkReview
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.library.LibraryQuarantine
import com.khm.snippets.core.library.LibraryWriter
import com.khm.snippets.core.library.SyncHistory
import com.khm.snippets.core.merge.FieldMerge
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.state.DurableFileIo
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.state.SyncStateLoad
import com.khm.snippets.core.state.wellFormed
import com.khm.snippets.core.text.FoundationText
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Collections
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** How long the store waits before and between writes. */
data class StoreTiming(
    /** From the last edit to its write. */
    val saveDelayMillis: Long = 300,
    /** From the first unsaved edit to a write, however fast the user types. Swift has no such bound. */
    val maximumSaveDelayMillis: Long = 2_000,
    /** Multiplied by the number of failures in a row. */
    val retryDelayMillis: Long = 250,
    val maximumRetryDelayMillis: Long = 2_000,
    /** How long an ordinary write waits for the library guard. */
    val lockTimeoutMillis: Long = 250,
    /** The same for [LibraryStore.flush], after which nothing may come. */
    val flushLockTimeoutMillis: Long = 5_000,
    val flushPauseMillis: Long = 100,
)

/**
 * The one live owner of the user's snippets (`SnippetStore.swift` with
 * `SnippetStore(configuration: .iOS)`).
 *
 * ## What an answer means
 *
 * A change is in [state] when its function returns, and nothing can take it back but
 * another change. It is **not** on disk yet: it is saved in the background, one write for
 * a burst of edits, at once for everything that is not typing. [flush] is the
 * acknowledgement: when it succeeds, every change called before it is in `snippets.json`.
 *
 * ## What a failed write shows
 *
 * The change stays in [state], [LibraryState.writeFailure] is set from the second failure
 * in a row (the first is a hiccup), and the store tries again until it succeeds. A failed
 * [flush] says so at once and puts the whole library into a recovery file, which
 * [unsavedCopies] offers at the next launch if no later write succeeded.
 *
 * ## The order of one change
 *
 * Memory and undo; the unsaved mark and its scheduled write; the user's deletion and
 * restoration intents; [state]; [StoreSyncDelegate.libraryDidChange]. All under one lock,
 * so observers see changes in the order they were made.
 *
 * ## Threads
 *
 * Every `suspend` function is main-safe, and calls started one after the other take
 * effect in that order. Two locks exist and are always taken in this order, before the
 * library guard: `writes` (one writer of the file) and `memory` (the library itself; held
 * during file access only by [readForSync], [changeOnDisk] and secure metadata changes,
 * which is what running on the main actor gives Swift). The plain functions of
 * [OrdinaryLibraryHost] block. Pre-lock hooks and state listeners of the vault session run
 * under the session's lock, which a change here may be waiting for: they must not call
 * the store.
 *
 * @param scope runs the autosave. It should live as long as the process; without it only
 *   [flush] saves.
 * @param now seconds since 2001.
 * @param monotonicMillis measures the age of the oldest unsaved edit.
 */
class LibraryStore(
    private val locations: StorageLocations,
    private val scope: CoroutineScope,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val io: DurableFileIo = DurableFileIo.Default,
    private val timing: StoreTiming = StoreTiming(),
    private val now: () -> Double = AppleTime::now,
    private val monotonicMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) : OrdinaryLibraryHost {

    private val inOrder: CoroutineDispatcher = dispatcher.limitedParallelism(1)
    private val writes = ReentrantLock(true)
    private val memory = ReentrantLock()

    private val marker = LibraryQuarantineMarker(locations, io)
    private val unsaved = UnsavedCopies(locations, io) // under `writes`
    private val primary = PrimaryFile(LibraryWriter(locations, io)) // under `writes`

    // Everything below is guarded by `memory`.
    private var phase = LibraryPhase.LOADING
    private var wasMissing = false
    private var snippets: List<Snippet> = emptyList()
    private var shells: List<Snippet> = emptyList()
    private var secure: SecureRows? = null
    private var seenSecureRevision = 0L
    private var revision = 0L

    /** Counts every version of [snippets]. */
    private var generation = 0L

    /** The newest generation known to be in `snippets.json`. */
    private var savedGeneration = 0L

    /** The last failure since the last successful write. */
    private var lastFailure: WriteFailure? = null

    /** [lastFailure] once it is worth showing. */
    private var writeFailure: WriteFailure? = null
    private var unsavedSince = 0L
    private var autosave: Job? = null

    private val history = UndoHistory()
    private val deletions = DeletionUndo()

    private class BlankDraft(val id: UUID, val undoDepth: Int, val undoTop: List<Snippet>?)

    private var blankDraft: BlankDraft? = null

    /** The reviewed links that were accepted: the id each review minted, and the id of the snippet it became. */
    private val acceptedLinks = HashMap<UUID, UUID>()

    private val published = MutableStateFlow(LibraryState(LibraryPhase.LOADING, emptyList(), emptyList(), 0, null))

    val state: StateFlow<LibraryState> = published.asStateFlow()

    /** See [StoreSyncDelegate]. Set it before the first change that sync has to hear about. */
    @Volatile
    var syncDelegate: StoreSyncDelegate? = null

    /** The id of this install, from `Sync/state.json`. Valid once [load] has begun to open the vault. */
    @Volatile
    var deviceId: String = Hlc.FOREIGN_DEVICE
        private set

    val hasUnsavedChanges: Boolean get() = memory.withLock { isUnsaved }

    private val isUnsaved: Boolean get() = savedGeneration < generation

    // Loading

    /**
     * Reads the library, once. The order of a launch is fixed here: the folders, the
     * device id, the vault, the move a crash interrupted, and only then `snippets.json`.
     *
     * A library that cannot be read is preserved and quarantined, never shown as empty
     * ([LibraryQuarantine]).
     *
     * @param openVault builds the vault store, which needs the device id. Called on the
     *   store's dispatcher. If it throws, the store is still [LibraryPhase.LOADING].
     */
    suspend fun load(openVault: (deviceId: String) -> SecureRows? = { null }): LibraryState = withContext(dispatcher) {
        writes.withLock {
            if (published.value.phase != LibraryPhase.LOADING) return@withLock
            locations.createAllDirectories()
            deviceId = adoptDeviceId()
            val rows = openVault(deviceId)
            rows?.reconcileInterruptedMove()
            keepFirstRunCopy()
            read(rows)
            if (rows != null) followVault(rows)
        }
        published.value
    }

    /** Without a usable `state.json` a random id serves: it only names this device's edits (`adoptDeviceIdentity`). */
    private fun adoptDeviceId(): String =
        when (val loaded = SyncStateFile(locations, io).loadOrCreate(timing.lockTimeoutMillis)) {
            is SyncStateLoad.Loaded -> loaded.state.deviceId
            is SyncStateLoad.Fresh -> loaded.state.deviceId
            is SyncStateLoad.Unsupported -> Hlc.makeDeviceId()
        }

    /** One copy of the library as the first launch that finds one saw it (`seedFirstRunBackupIfNeeded`). Best effort. */
    private fun keepFirstRunCopy() {
        if (locations.backupsFolder.list().orEmpty().any { it.startsWith(FIRST_RUN_PREFIX) }) return
        val data = (io.read(locations.snippetsFile) as? FileRead.Bytes)?.data ?: return
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date(AppleTime.displayUnixMillis(now())))
        try {
            io.writeAtomically(data, File(locations.backupsFolder, "$FIRST_RUN_PREFIX$stamp.json"), locations.tmpFolder)
        } catch (_: IOException) {
        }
    }

    // Swift reads the file with the import parser, which also takes a Raycast export for the
    // library. Every later write reads it with the codec and refuses it, so such a library
    // could never be saved. Here the codec decides, and such a file is quarantined.
    //
    // Swift also starts with an empty library when the file is gone, and sync then sends a few
    // missing records as deletions. Here a file that sync knows to have held snippets is
    // quarantined like a damaged one. Without such history this is a new install.
    private fun read(rows: SecureRows?) {
        val quarantine = LibraryQuarantine(locations, io)
        var quarantined = quarantine.isQuarantined()
        val found = try {
            val file = primary.read().also(primary::remember)
            if (!file.fileExisted && !quarantined && SyncHistory(locations, io).namesOrdinarySnippets()) {
                quarantine.quarantineUnreadable(timing.lockTimeoutMillis, deviceId, now())
                quarantined = true // Whatever could be written down: the next launch finds the same.
            }
            file.snippets
        } catch (_: LibraryWriter.Failure.Unreadable) {
            when (val outcome = quarantine.quarantineUnreadable(timing.lockTimeoutMillis, deviceId, now())) {
                is LibraryQuarantine.Outcome.Repaired -> {
                    quarantined = outcome.markerPresent
                    primary.read().also(primary::remember).snippets
                }
                else -> {
                    quarantined = true
                    emptyList()
                }
            }
        }
        val isMissing = quarantined && quarantine.wasMissing()
        memory.withLock {
            secure = rows
            refreshShells()
            phase = if (quarantined) LibraryPhase.QUARANTINED else LibraryPhase.READY
            wasMissing = isMissing
            install(found)
            if (snippets != found) didChangeMemory(urgent = true)
            publish()
        }
    }

    /**
     * The one place that sets [snippets]. In a library that can be changed no id is there
     * twice, whatever [next] came from. A quarantined one is shown as its file has it:
     * nothing may be written yet, so [finishRecovery] repairs it.
     */
    private fun install(next: List<Snippet>) {
        snippets = frozen(if (phase == LibraryPhase.READY) withDistinctIds(next) else next)
    }

    /**
     * A damaged file can hold one id twice. Every merge keeps only the first, so the
     * second gets an id of its own, or goes when it says the same. Not in Swift.
     */
    private fun withDistinctIds(found: List<Snippet>): List<Snippet> {
        val byId = HashMap<UUID, Snippet>()
        val distinct = found.mapNotNull { snippet ->
            val first = byId.putIfAbsent(snippet.id, snippet) ?: return@mapNotNull snippet
            if (first == snippet) null else snippet.copy(id = UUID.randomUUID())
        }
        return if (byId.size == found.size) found else distinct
    }

    private fun followVault(rows: SecureRows) {
        scope.launch(dispatcher) {
            rows.revision.collect { current ->
                memory.withLock {
                    if (current <= seenSecureRevision) return@withLock
                    if (refreshShells()) publish()
                    syncDelegate?.libraryDidChange(ChangeOrigin.LOCAL)
                }
            }
        }
    }

    // Changing

    /**
     * Creates a snippet at the front of the library: enabled and without a keyword, unless a
     * reviewed creation link brings one (then `isEnabled` is false, in the same step).
     *
     * With nothing in it, it is a blank draft: it is remembered so that asking again gives
     * the same one while it is still blank, and so that [discardBlankDraft] can take it out.
     */
    suspend fun create(
        name: String = "",
        content: String = "",
        tags: List<String> = emptyList(),
        keyword: String = "",
        isEnabled: Boolean = true,
    ): StoreResult<UUID> =
        change {
            val time = now()
            val snippet = Snippet(
                name = name, keyword = keyword, content = content, tags = tags, isEnabled = isEnabled, createdAt = time, updatedAt = time,
            ).wellFormed()
            if (snippet.isBlankDraft) currentBlankDraft()?.let { return@change success(it.id) }
            history.willAct(snippets)
            blankDraft = if (snippet.isBlankDraft) BlankDraft(snippet.id, history.depth, history.top) else null
            commit(listOf(snippet) + snippets)
            success(snippet.id)
        }

    /** Whether a draft is blank is a fact about the snippet, asked again every time. */
    private fun currentBlankDraft(): Snippet? =
        blankDraft?.let { draft -> snippets.firstOrNull { it.id == draft.id } }?.takeIf { it.isBlankDraft }

    /**
     * Removes the remembered draft if it is still blank, and every trace that could bring
     * it back. It is not an undo step.
     */
    suspend fun discardBlankDraft(id: UUID): Boolean = change {
        val draft = blankDraft?.takeIf { it.id == id } ?: return@change success(false)
        val isBlank = currentBlankDraft() != null
        blankDraft = null
        if (!isBlank) return@change success(false)
        val without = snippets.filter { it.id != id }
        history.eraseDraft(id, draft.undoDepth, draft.undoTop, without)
        commit(without)
        success(true)
    } == StoreResult.Success(true)

    /**
     * Applies [changes] to an ordinary snippet, or to the metadata of a secure one. One
     * that changes nothing leaves `updatedAt` alone. A keyword that another snippet has is
     * allowed: the editor warns.
     *
     * @param base the ordinary snippet the user made the changes on, for text that waited on
     *   screen while sync could change the library underneath it. Then the changes are merged
     *   ([LocalMerge.mergeEdit]): a body that nobody has seen here becomes a conflict copy, a
     *   snippet that was deleted meanwhile comes back, and typing for one that has moved into the
     *   vault is kept as a copy, one however often it is offered. Without it the changes go over
     *   whatever is there.
     * @param keepSecurely puts such typing into the vault as a copy beside the snippet, and answers
     *   whether it did: `false` when the vault is not open, and then the copy is ordinary. What it
     *   throws refuses the whole edit. Blocks; runs inside the change.
     * @param comesBack whether a snippet that was deleted meanwhile does, as an ordinary one: not one
     *   that was secure, whose body only the vault can bring back.
     * @return [StoreFailure.NotAvailableForSecure] when [changes] has a body for a secure
     *   snippet and there is no [base]; nothing is changed then.
     */
    suspend fun update(
        id: UUID,
        changes: SnippetChanges,
        base: Snippet? = null,
        comesBack: Boolean = true,
        keepSecurely: ((id: UUID, typed: Snippet) -> Boolean)? = null,
    ): StoreResult<Unit> {
        val seen = base?.wellFormed()
        val edit = seen?.with(changes)
        return changeRow(
            id,
            secure = { shell ->
                if (seen == null || edit == null) return@changeRow changeSecure(shell, changes)
                if (!FoundationText.canonicalEquals(edit.content, seen.content)) {
                    var isSecured = false
                    vaultChange { isSecured = keepSecurely?.invoke(id, edit) == true }?.let { return@changeRow it }
                    if (isSecured) vaultDidChange() else addTypedCopy(id, edit)
                }
                val tags = changes.tags?.let { FieldMerge.mergeTags(seen.tags, edit.tags, shell.tags, localWins = true) }
                changeSecure(shell, changes.copy(content = null, tags = tags))
            },
            missing = {
                val restored = if (seen == null || edit == null || !comesBack) null else LocalMerge.mergeEdit(seen, edit, current = null).first
                if (restored == null) return@changeRow failure(StoreFailure.NotFound)
                history.willEdit(snippets)
                commit(listOf(restored.copy(updatedAt = now())) + snippets, urgent = false, restored = setOf(id))
                success(Unit)
            },
        ) { index ->
            val existing = snippets[index]
            val isUnseen = seen != null && !LocalMerge.payloadEquals(seen, existing)
            val (updated, copy) = if (isUnseen) LocalMerge.mergeEdit(seen!!, edit!!, existing) else existing.with(changes) to null
            if (updated == null || updated == existing) return@changeRow success(Unit)
            history.willEdit(snippets)
            val next = replacing(index, updated.copy(updatedAt = now()))
            commit(if (copy == null || next.any { it.id == copy.id }) next else next + copy, urgent = false)
            success(Unit)
        }
    }

    /** Unless it is there already. A copy that was edited or made secure since is another snippet. */
    private fun addTypedCopy(id: UUID, typed: Snippet) {
        val copyId = LocalMerge.typedCopyIds(id, typed.content).first { candidate ->
            val existing = snippets.firstOrNull { it.id == candidate }
            if (existing != null) existing.content == typed.content else shells.none { it.id == candidate }
        }
        if (snippets.any { it.id == copyId }) return
        val copy = LocalMerge.typedCopy(id, typed, now(), copyId)
        history.willEdit(snippets)
        commit(snippets + copy, restored = setOf(copy.id))
    }

    /** As [update], as an action of its own: one undo step and an immediate write. */
    suspend fun setPinned(id: UUID, pinned: Boolean): StoreResult<Unit> = act(id) { SnippetChanges(isPinned = pinned) }

    suspend fun setEnabled(id: UUID, enabled: Boolean): StoreResult<Unit> = act(id) { SnippetChanges(isEnabled = enabled) }

    /** Removes the tag with the same filter key, or else adds [tag] at the end. */
    suspend fun toggleTag(id: UUID, tag: String): StoreResult<Unit> = act(id) { snippet ->
        val key = SnippetTagging.filterKey(wellFormed(tag))
        val position = snippet.tags.indexOfFirst { SnippetTagging.filterKey(it) == key }
        SnippetChanges(tags = if (position < 0) snippet.tags + tag else snippet.tags.filterIndexed { index, _ -> index != position })
    }

    private suspend fun act(id: UUID, changes: (Snippet) -> SnippetChanges): StoreResult<Unit> =
        changeRow(id, secure = { shell -> changeSecure(shell, changes(shell)) }) { index ->
            val existing = snippets[index]
            val updated = existing.with(changes(existing))
            if (updated == existing) return@changeRow success(Unit)
            history.willAct(snippets)
            commit(replacing(index, updated.copy(updatedAt = now())))
            success(Unit)
        }

    /** Deletes a snippet. An ordinary one can be brought back with [Deletion.undo]. */
    suspend fun delete(id: UUID): StoreResult<Deletion> = changeRow(
        id,
        secure = { shell ->
            vaultChange { it.delete(id) } ?: run {
                syncDelegate?.userDidDeleteSnippets(setOf(id))
                vaultDidChange()
                success(Deletion(id, shell.displayName, wasSecure = true, undo = null))
            }
        },
    ) { index ->
        val deleted = snippets[index]
        history.willAct(snippets)
        val token = deletions.remember(deleted, index)
        commit(snippets.filterIndexed { position, _ -> position != index }, deleted = setOf(id))
        success(Deletion(id, deleted.displayName, wasSecure = false, undo = token))
    }

    /**
     * Puts back exactly the snippet [token] stands for, where it was, and nothing else.
     * The token is spent whatever the answer.
     *
     * @return `false` when a snippet with that id is there again already (an undo, sync, a
     *   move into the vault): it is newer and stays as it is.
     */
    suspend fun restore(token: DeletionToken): StoreResult<Boolean> = change {
        val deletion = deletions.take(token) ?: return@change failure(StoreFailure.UndoUnavailable)
        val id = deletion.snippet.id
        if (snippets.any { it.id == id } || secure?.isSecure(id) == true) return@change success(false)
        history.willAct(snippets)
        val restored = ArrayList(snippets).apply { add(minOf(deletion.index, size), deletion.snippet) }
        commit(restored, restored = setOf(id))
        success(true)
    }

    /**
     * Copies an ordinary snippet and puts the copy after it: the trimmed name plus
     * ` Copy` (no name stays no name), the same keyword, content, tags and pin. It is
     * disabled when the source is enabled and has a keyword, so the two never compete.
     */
    suspend fun duplicate(id: UUID): StoreResult<UUID> =
        changeRow(id, secure = { failure(StoreFailure.NotAvailableForSecure) }) { index ->
            val source = snippets[index]
            val name = FoundationText.trimWhitespaceAndNewlines(source.name)
            val keyword = source.normalizedKeyword
            val time = now()
            val copy = source.copy(
                id = UUID.randomUUID(),
                name = if (name.isEmpty()) "" else "$name Copy",
                keyword = keyword,
                isEnabled = source.isEnabled && keyword.isEmpty(),
                createdAt = time,
                updatedAt = time,
            )
            history.willAct(snippets)
            commit(ArrayList(snippets).apply { add(index + 1, copy) })
            success(copy.id)
        }

    // Undo

    /** Until [commitEditTransaction], field edits form one undo step. Call when a field gains focus. */
    suspend fun beginEditTransaction() {
        change { success(history.beginTransaction(snippets)) }
    }

    suspend fun commitEditTransaction() {
        change { success(history.commitTransaction(snippets)) }
    }

    /** Takes back the last step, whatever it was. `false` when there is none. */
    suspend fun undo(): StoreResult<Boolean> = change { success(travel(history.undo(snippets))) }

    suspend fun redo(): StoreResult<Boolean> = change { success(travel(history.redo(snippets))) }

    private fun travel(snapshot: List<Snippet>?): Boolean {
        if (snapshot != null) commitReplacement(snapshot)
        return snapshot != null
    }

    // Import, export and links

    /** What [importSnippets] would do now, or why it would refuse. Changes nothing. */
    suspend fun previewImport(incoming: List<Snippet>): StoreResult<ImportPreview> = withImport(incoming) { imported ->
        val added = ImportPlanner.merge(imported, snippets).size - snippets.size
        ImportPreview(imported.size, added, imported.size - added)
    }

    /**
     * Merges the records of a JSON or Raycast import as one undo step, or refuses all of
     * them. An encrypted backup goes through
     * [com.khm.snippets.core.backup.EncryptedBackupService], with this store as its host.
     *
     * @return the number of incoming records.
     */
    suspend fun importSnippets(incoming: List<Snippet>): StoreResult<Int> = withImport(incoming) { imported ->
        history.willAct(snippets)
        commit(ImportPlanner.merge(imported, snippets))
        imported.size
    }

    /**
     * A [change] with [incoming] ready to be merged. A file may hold megabytes, so its own
     * records are checked and normalized before the lock is taken; still in the order of
     * the calls.
     */
    private suspend fun <T> withImport(incoming: List<Snippet>, block: (List<Snippet>) -> T): StoreResult<T> =
        withContext(inOrder) {
            val checked = refusable { ImportPlanner.check(incoming) }
            memory.withLock {
                notReady() ?: when (checked) {
                    is StoreResult.Failure -> checked
                    is StoreResult.Success -> refusable {
                        ImportPlanner.checkAgainst(checked.value, snippets, shells)
                        if (checked.value.isEmpty()) throw ImportPlanner.Refused(StoreFailure.EmptyImport)
                        block(checked.value)
                    }
                }
            }
        }

    /** The ordinary snippets in storage order, for [com.khm.snippets.core.interchange.SnippetExport]. Never a secure one. */
    suspend fun exportableSnippets(): StoreResult<List<Snippet>> = change { success(snippets) }

    suspend fun shareLink(id: UUID): StoreResult<String> =
        changeRow(id, secure = { failure(StoreFailure.NotAvailableForSecure) }) { index ->
            success(SnippetDeepLink.url(snippets[index], isSecure = false))
        }

    /** Reads a received link and finds what it would replace. Changes nothing. */
    suspend fun reviewLink(url: String): StoreResult<LinkReview> {
        // Somebody else wrote the link and may have made it long: nothing waits while it is read.
        val parsed = withContext(dispatcher) {
            try {
                success(SnippetDeepLink.receive(url, now))
            } catch (failure: SnippetDeepLink.Failure) {
                failure(StoreFailure.InvalidLink(failure.error))
            }
        }
        return change {
            when (parsed) {
                is StoreResult.Failure -> parsed
                is StoreResult.Success -> success(review(parsed.value))
            }
        }
    }

    private fun review(received: SnippetDeepLink.Received): LinkReview {
        val replaced = when (received.kind) {
            SnippetDeepLink.Kind.CREATION -> null
            SnippetDeepLink.Kind.SHARE -> SnippetLinkReview.replacementTarget(received.snippet, snippets)
        }
        return LinkReview(received.kind, received.staged, replaced)
    }

    /**
     * Stores what the user reviewed, disabled. A creation link always makes a new snippet.
     * A share link is refused with [StoreFailure.LinkReviewOutdated] unless it still
     * replaces exactly the record the review showed, or still none.
     *
     * One review is stored once. Accepting it again (a double tap) changes nothing and gives
     * the first answer, also when the snippet has since been edited, undone or deleted.
     *
     * @return the id of the stored snippet.
     */
    suspend fun acceptLink(review: LinkReview): StoreResult<UUID> = change {
        acceptedLinks[review.incoming.id]?.let { return@change success(it) }
        val accepted = store(review)
        if (accepted is StoreResult.Success) acceptedLinks[review.incoming.id] = accepted.value
        accepted
    }

    private fun store(review: LinkReview): StoreResult<UUID> {
        // One step. Swift inserts the snippet and then sets its keyword, which is two.
        if (review.kind == SnippetDeepLink.Kind.CREATION) {
            history.willAct(snippets)
            commit(listOf(review.incoming) + snippets)
            return success(review.incoming.id)
        }
        if (SnippetLinkReview.replacementTarget(review.incoming, snippets) != review.replaced) {
            return failure(StoreFailure.LinkReviewOutdated)
        }
        return refusable {
            val imported = ImportPlanner.prepare(listOf(review.incoming), snippets, shells)
            history.willAct(snippets)
            commit(ImportPlanner.merge(imported, snippets))
            review.replaced?.id ?: review.incoming.id
        }
    }

    // Saving

    /**
     * Waits until every change called before this one is in `snippets.json`.
     *
     * On failure the changes are still in memory and still being retried, and the library
     * is in a recovery file if one could be written ([WriteFailure.isSetAside]). It blocks
     * for up to three lock timeouts, so call it from a scope that outlives the screen.
     */
    suspend fun flush(): StoreResult<Unit> {
        withContext(inOrder) { }
        return withContext(dispatcher) {
            when (val failure = save()) {
                null -> success(Unit)
                else -> failure(StoreFailure.WriteFailed(failure))
            }
        }
    }

    /** `flushPendingWrites`: three patient attempts, then the recovery file. */
    private fun save(): WriteFailure? = writes.withLock {
        if (settle(timing.flushLockTimeoutMillis, timing.flushPauseMillis)) return@withLock null
        memory.withLock {
            val isSetAside = unsaved.write(snippets, primary.known.digest, now())
            val failure = checkNotNull(lastFailure).copy(isSetAside = isSetAside)
            lastFailure = failure
            writeFailure = failure
            publish(contentChanged = false)
            failure
        }
    }

    /**
     * Writes until everything that is in memory now is on disk, in at most three attempts.
     * Edits made meanwhile may stay unsaved. Requires `writes`.
     */
    private fun settle(lockTimeoutMillis: Long, pauseMillis: Long): Boolean {
        val target = memory.withLock { generation }
        repeat(FLUSH_ATTEMPTS) { attempt ->
            if (attempt > 0) Thread.sleep(pauseMillis)
            writeOnce(lockTimeoutMillis)
            if (memory.withLock { savedGeneration >= target }) return true
        }
        return false
    }

    /** One read-merge-write of the current library. Requires `writes`; `memory` may be held. */
    private fun writeOnce(lockTimeoutMillis: Long) {
        val (request, requested) = memory.withLock {
            if (!isUnsaved || phase != LibraryPhase.READY) return
            snippets to generation
        }
        try {
            val written = primary.write(request, lockTimeoutMillis)
            memory.withLock { didWrite(written, request, requested) }
            unsaved.discardOwn()
        } catch (refused: PrimaryFile.Refused) {
            memory.withLock { didNotWrite(refused.reason) }
        }
    }

    private fun didWrite(written: PrimaryFile.Written, request: List<Snippet>, requested: Long) {
        lastFailure = null
        val hadFailure = writeFailure != null
        writeFailure = null
        savedGeneration = requested
        unsavedSince = monotonicMillis()

        val merge = written.merge
        val before = snippets
        val merged = when {
            merge == null -> before
            generation == requested -> merge.snippets
            // The user went on editing. What was written is now the other side of a merge
            // whose ancestor is what was asked for.
            else -> LocalMerge.mergeLocal(request, before, written.snippets).snippets
        }
        val changed = merged != before
        if (changed) adoptMerged(merged)
        if (snippets == written.snippets) savedGeneration = generation
        if (isUnsaved) schedule(saveDelay())
        if (changed || hadFailure) publish(contentChanged = changed)
        if (changed) syncDelegate?.libraryDidChange(ChangeOrigin.EXTERNAL)
    }

    private fun didNotWrite(cause: WriteFailure.Cause) {
        val previous = lastFailure
        val failure = WriteFailure(cause, (previous?.consecutive ?: 0) + 1, previous?.isSetAside ?: false)
        lastFailure = failure
        schedule(minOf(timing.retryDelayMillis * failure.consecutive, timing.maximumRetryDelayMillis))
        if (failure.consecutive < SHOWN_FAILURES) return
        writeFailure = failure
        publish(contentChanged = false)
    }

    private fun saveDelay(): Long {
        val untilDeadline = unsavedSince + timing.maximumSaveDelayMillis - monotonicMillis()
        return minOf(timing.saveDelayMillis, maxOf(0, untilDeadline))
    }

    /** Replaces the scheduled write. One that is running finishes: it does not suspend. */
    private fun schedule(delayMillis: Long) {
        autosave?.cancel()
        autosave = scope.launch(dispatcher) {
            delay(delayMillis)
            writes.withLock { writeOnce(timing.lockTimeoutMillis) }
        }
    }

    // What an earlier process could not save

    /**
     * Libraries that an earlier process could not save, oldest first, if they hold
     * anything this library does not. Ask after [load]. Copies with nothing new are deleted.
     */
    suspend fun unsavedCopies(): List<UnsavedCopy> = withContext(dispatcher) {
        writes.withLock {
            unsaved.list().filter { copy ->
                memory.withLock {
                    val isNews = phase != LibraryPhase.READY || recovered(copy) != snippets
                    if (!isNews) unsaved.remove(copy.file)
                    isNews
                }
            }
        }
    }

    /**
     * Brings [copy] back as one undo step and deletes the file once the result is saved.
     *
     * If `snippets.json` is still the one the copy was meant to replace, the library
     * becomes the copy, deletions included. Otherwise the two are merged and nothing is
     * deleted; where both have a different body, one of them becomes a conflict copy.
     */
    suspend fun restoreUnsaved(copy: UnsavedCopy): StoreResult<Unit> = withContext(dispatcher) {
        exclusively(inReview = false) {
            val library = recovered(copy)
            if (library != snippets) {
                history.willAct(snippets)
                commitReplacement(library)
            }
            if (!settle(timing.lockTimeoutMillis, 0)) return@exclusively notWritten()
            unsaved.remove(copy.file)
            success(Unit)
        }
    }

    /** Deletes [copy]: the user does not want it. */
    suspend fun discardUnsaved(copy: UnsavedCopy) = withContext(dispatcher) {
        writes.withLock { unsaved.remove(copy.file) }
    }

    private fun recovered(copy: UnsavedCopy): List<Snippet> {
        val ordinary = copy.snippets.filter { secure?.isSecure(it.id) != true }
        val isSuccessor = !isUnsaved && copy.baseDigest == UnsavedCopies.shortDigest(primary.known.digest)
        return if (isSuccessor) ordinary else LocalMerge.mergeLocal(emptyList(), snippets, ordinary).snippets
    }

    // Quarantine

    /**
     * Checks a complete export before the user is asked to replace the quarantined library
     * with it.
     *
     * @return how many snippets the library would have.
     */
    suspend fun checkRecoveryCandidate(candidate: List<Snippet>): StoreResult<Int> = withContext(inOrder) {
        memory.withLock {
            notQuarantined() ?: refusable { ImportPlanner.prepare(candidate, emptyList(), shells).size }
        }
    }

    /**
     * Replaces the quarantined library with [candidate], completely; it may be empty. The
     * unreadable bytes are kept beside it. The library stays quarantined until
     * [finishRecovery]: only sync's Check Again may end the quarantine.
     */
    suspend fun replaceQuarantinedLibrary(candidate: List<Snippet>): StoreResult<Int> = withContext(dispatcher) {
        writes.withLock {
            memory.withLock {
                notQuarantined()?.let { return@withLock it }
                refusable {
                    val replacement = ImportPlanner.prepare(candidate, emptyList(), shells)
                    try {
                        primary.replaceQuarantined(replacement, timing.lockTimeoutMillis)
                    } catch (refused: PrimaryFile.Refused) {
                        throw ImportPlanner.Refused(StoreFailure.WriteFailed(WriteFailure(refused.reason, 1)))
                    }
                    adoptCandidate(replacement, ChangeOrigin.LOCAL)
                    replacement.size
                }
            }
        }
    }

    /** What [startEmptyLibrary] did. In every case the library stays quarantined until Check Again. */
    enum class EmptyStart {
        /** The library is empty. A damaged file is kept beside it. */
        STARTED,

        /** A library that can be read was there. It was read, and nothing was replaced. */
        LIBRARY_IS_BACK,

        /**
         * Where there was no file, there is one now, and it cannot be read. It stays as it is, and
         * the library is no longer [LibraryState.isMissing]: the user has to be asked about that one.
         */
        DAMAGED_FILE_IS_BACK,
    }

    /**
     * Starts the quarantined library empty. Looking for a file and writing one are one step: a
     * library that came back since the user was asked is never replaced.
     */
    suspend fun startEmptyLibrary(): StoreResult<EmptyStart> = withContext(dispatcher) {
        writes.withLock {
            memory.withLock {
                notQuarantined()?.let { return@withLock it }
                val isStarted = try {
                    primary.startEmpty(replacesDamaged = !wasMissing, timing.lockTimeoutMillis)
                } catch (refused: PrimaryFile.Refused) {
                    return@withLock failure(StoreFailure.WriteFailed(WriteFailure(refused.reason, 1)))
                }
                success(
                    when {
                        isStarted -> EmptyStart.STARTED.also { adoptCandidate(emptyList(), ChangeOrigin.LOCAL) }
                        adoptPresent() -> EmptyStart.LIBRARY_IS_BACK
                        else -> EmptyStart.DAMAGED_FILE_IS_BACK.also {
                            wasMissing = false
                            publish(contentChanged = false)
                        }
                    },
                )
            }
        }
    }

    /**
     * Reads a library that was put back while this one is quarantined
     * (`adoptRecoveredLibraryIfPresent`), for Check Again. It does not end the quarantine.
     *
     * @return whether there is a readable library, also when none is quarantined.
     */
    suspend fun adoptRecoveredLibrary(): Boolean = withContext(dispatcher) {
        writes.withLock {
            memory.withLock { if (phase != LibraryPhase.QUARANTINED) phase == LibraryPhase.READY else adoptPresent() }
        }
    }

    private fun adoptPresent(): Boolean {
        val found = try {
            primary.read()
        } catch (_: LibraryWriter.Failure.Unreadable) {
            return false
        }
        if (!found.fileExisted) return false
        primary.remember(found)
        if (found.snippets != snippets) adoptCandidate(found.snippets, ChangeOrigin.EXTERNAL)
        return true
    }

    /**
     * Ends the quarantine, after sync has made its merge fence durable and removed the
     * quarantine marker (`finalizeRecoveredLibraryReview`). Refused while the marker exists.
     */
    suspend fun finishRecovery(): Boolean = withContext(dispatcher) {
        memory.withLock {
            if (marker.exists()) return@withLock false
            if (phase == LibraryPhase.QUARANTINED) {
                phase = LibraryPhase.READY
                val candidate = snippets
                install(candidate)
                val isRepaired = snippets != candidate
                if (isRepaired) didChangeMemory(urgent = true)
                publish()
                if (isRepaired) syncDelegate?.libraryDidChange(ChangeOrigin.LOCAL)
            }
            phase == LibraryPhase.READY
        }
    }

    private fun adoptCandidate(candidate: List<Snippet>, origin: ChangeOrigin) {
        history.clear()
        blankDraft = null
        install(candidate)
        generation += 1
        savedGeneration = generation
        publish()
        syncDelegate?.libraryDidChange(origin)
    }

    private fun notQuarantined(): StoreResult.Failure? = when (phase) {
        LibraryPhase.LOADING -> failure(StoreFailure.NotLoaded)
        LibraryPhase.READY -> failure(StoreFailure.RecoveryNotRequired)
        LibraryPhase.QUARANTINED -> null
    }

    // For the sync bridge, and for moves between the two files

    /**
     * Makes memory durable and runs [read] while neither the store nor any change to it
     * can move the library. What [read] sees is one instant: the files, the store and the
     * deletion intents its delegate has been told.
     *
     * Sync may only describe what is in `snippets.json`: a journal that knows an edit the
     * file lacks would undo it after a crash. So when the write fails, [read] does not run,
     * and no recovery file is made (`flushPendingWritesForSync`).
     *
     * [read] blocks every change while it runs: read files in it and do the rest later. It
     * must not call the store.
     *
     * @param inReview allows the restored candidate of a quarantined library to be read,
     *   for Check Again only.
     */
    suspend fun <T> readForSync(inReview: Boolean = false, read: (DurableLibrary) -> T): StoreResult<T> =
        withContext(dispatcher) { exclusively(inReview) { success(read(DurableLibrary(snippets, generation))) } }

    /**
     * Runs [change], which writes `snippets.json` or `vault.json` itself in a
     * [com.khm.snippets.core.library.LibraryTransaction]: a move into or out of the vault,
     * or the records of a sync round. The store's writes and every other change wait, so
     * this is also how writes are suspended and resumed.
     *
     * Memory is durable before [change] runs; if that fails, [change] does not run.
     * Afterwards both halves are read again, **also when [change] throws** (its exception
     * then propagates), and published together, once.
     *
     * A keyword that [change] gave to a second enabled snippet disables the older one of
     * the two ([LocalMerge.resolveKeywordCollisions]). That is a local edit without a new
     * `updatedAt`; the round's next [readForSync] sees it. It only ever turns snippets
     * off, and by the dates every device has, so devices do not answer each other for ever.
     *
     * @param change must not call the store. It passes `notifyChange = false` to the vault
     *   store, and reloads it when it wrote `vault.json` underneath it.
     */
    suspend fun <T> changeOnDisk(origin: ChangeOrigin, change: () -> T): StoreResult<T> = withContext(dispatcher) {
        exclusively(inReview = false) {
            try {
                success(change())
            } finally {
                reload(origin)
            }
        }
    }

    /** Requires neither lock. [block] runs with both, on a library that is saved. */
    private fun <T> exclusively(inReview: Boolean, block: () -> StoreResult<T>): StoreResult<T> = writes.withLock {
        // Most of the work happens here, while changes still go on.
        if (!settle(timing.lockTimeoutMillis, 0)) return@withLock notWritten()
        memory.withLock {
            val isReview = inReview && phase == LibraryPhase.QUARANTINED
            if (!isReview) notReady()?.let { return@withLock it }
            // A change may have slipped in between.
            if (!settle(timing.lockTimeoutMillis, 0)) return@withLock notWritten()
            block()
        }
    }

    private fun notWritten(): StoreResult.Failure =
        failure(StoreFailure.WriteFailed(memory.withLock { checkNotNull(lastFailure) }))

    /** Takes over what is on disk now (`reloadFromDiskIfNeeded`) and announces it once. Requires both locks. */
    private fun reload(origin: ChangeOrigin) {
        val changedOrdinary = reloadOrdinary()
        val changedShells = refreshShells()
        if (!changedOrdinary && !changedShells) return
        publish()
        syncDelegate?.libraryDidChange(origin)
    }

    private fun reloadOrdinary(): Boolean {
        val found = try {
            primary.read()
        } catch (_: LibraryWriter.Failure.Unreadable) {
            return false // Never adopted and never written over; the next launch quarantines it.
        }
        if (!found.fileExisted || found.digest == primary.known.digest) return false
        if (phase == LibraryPhase.QUARANTINED) {
            primary.remember(found)
            history.clear()
            install(found.snippets)
            generation += 1
            savedGeneration = generation
            return true
        }

        val before = snippets
        val hadUnsaved = isUnsaved
        val merged = if (hadUnsaved) {
            LocalMerge.mergeLocal(primary.known.snippets, before, found.snippets).snippets
        } else {
            // Nothing of our own to merge. Only the collision rule remains, and the file's
            // order stays, where Swift would write the library again to restore its own.
            val known = before.associateBy { it.id }
            val touched = found.snippets.filter { snippet -> known[snippet.id]?.let { LocalMerge.payloadEquals(it, snippet) } != true }
            withDistinctIds(LocalMerge.resolveKeywordCollisions(found.snippets, touched.mapTo(HashSet()) { it.id }).first)
        }
        primary.remember(found)
        val changed = merged != before
        if (changed) adoptMerged(merged)
        if (merged == found.snippets) {
            savedGeneration = generation
        } else {
            // Also when memory did not change: the file did, and says something else now.
            if (!hadUnsaved && !changed) generation += 1
            schedule(timing.saveDelayMillis)
        }
        return changed
    }

    private fun adoptMerged(merged: List<Snippet>) {
        if (!isUnsaved) unsavedSince = monotonicMillis()
        history.rebase(snippets, merged)
        install(merged)
        generation += 1
    }

    // OrdinaryLibraryHost: what encrypted backups need. Blocking.

    /** Also before [load]: nothing may be exported or merged then either. */
    override val isLibraryQuarantined: Boolean get() = memory.withLock { phase != LibraryPhase.READY }

    /**
     * Saves pending changes.
     *
     * @throws SecureSnippetStore.Failure.Transaction when that failed. Swift goes on, and
     *   the backup it then writes silently lacks the last edits.
     */
    override fun flushPendingWrites() {
        check(!memory.isHeldByCurrentThread) { "called from inside a change" }
        if (save() != null) throw SecureSnippetStore.Failure.Transaction("pending changes could not be saved; try again")
    }

    override fun reloadAfterExternalWrite() {
        writes.withLock { memory.withLock { reload(ChangeOrigin.EXTERNAL) } }
    }

    // Plumbing. Everything below requires `memory`, except `change` and `changeRow`.

    private suspend fun <T> change(block: () -> StoreResult<T>): StoreResult<T> = withContext(inOrder) {
        memory.withLock { notReady() ?: block() }
    }

    /**
     * [change] of the row [id], ordinary or secure. A secure change writes the vault, so
     * it waits for a running write of the library instead of timing out on its guard.
     */
    private suspend fun <T> changeRow(
        id: UUID,
        secure: (shell: Snippet) -> StoreResult<T>,
        missing: () -> StoreResult<T> = { failure(StoreFailure.NotFound) },
        ordinary: (index: Int) -> StoreResult<T>,
    ): StoreResult<T> = withContext(inOrder) {
        fun attempt(withVault: Boolean): StoreResult<T>? = memory.withLock {
            notReady()?.let { return@withLock it }
            val index = snippets.indexOfFirst { it.id == id }
            if (index >= 0) return@withLock ordinary(index)
            val shell = shells.firstOrNull { it.id == id } ?: return@withLock missing()
            if (withVault) secure(shell) else null
        }
        attempt(withVault = false) ?: writes.withLock { checkNotNull(attempt(withVault = true)) }
    }

    private fun changeSecure(shell: Snippet, changes: SnippetChanges): StoreResult<Unit> {
        if (changes.content != null) return failure(StoreFailure.NotAvailableForSecure)
        val updated = shell.with(changes)
        if (updated == shell) return success(Unit)
        // Repaired and normalized here, so that the vault stores what was compared.
        val exact = SnippetChanges(
            name = updated.name, keyword = updated.keyword, tags = updated.tags,
            isEnabled = updated.isEnabled, isPinned = updated.isPinned,
        )
        vaultChange { it.update(shell.id, exact) }?.let { return it }
        vaultDidChange()
        return success(Unit)
    }

    private inline fun vaultChange(change: (SecureRows) -> Unit): StoreResult.Failure? = try {
        secure?.let(change)
        null
    } catch (refused: SecureSnippetStore.Failure) {
        failure(StoreFailure.VaultRefused(refused))
    }

    private fun vaultDidChange() {
        if (refreshShells()) publish()
        syncDelegate?.libraryDidChange(ChangeOrigin.LOCAL)
    }

    /** @return whether the secure rows changed. */
    private fun refreshShells(): Boolean {
        val rows = secure ?: return false
        seenSecureRevision = rows.revision.value
        val fresh = rows.secureShellsForDisplay().map { if (it.content.isEmpty()) it else it.copy(content = "") }
        if (fresh == shells) return false
        val known = shells.mapTo(HashSet()) { it.id }
        val secured = fresh.mapNotNullTo(HashSet()) { shell -> shell.id.takeIf { it !in known } }
        if (secured.isNotEmpty()) {
            history.eraseSecured(secured, snippets)
            deletions.forget(secured)
        }
        shells = frozen(fresh)
        return true
    }

    /** Installs the result of a user's change and announces it. */
    private fun commit(
        next: List<Snippet>,
        urgent: Boolean = true,
        deleted: Set<UUID> = emptySet(),
        restored: Set<UUID> = emptySet(),
    ) {
        install(next)
        didChangeMemory(urgent)
        if (deleted.isNotEmpty()) syncDelegate?.userDidDeleteSnippets(deleted)
        if (restored.isNotEmpty()) syncDelegate?.userDidRestoreSnippets(restored)
        publish()
        syncDelegate?.libraryDidChange(ChangeOrigin.LOCAL)
    }

    /** [commit] of a whole other library: what is missing in it was deleted by the user, what is new restored. */
    private fun commitReplacement(next: List<Snippet>) {
        val before = snippets.mapTo(HashSet()) { it.id }
        val after = next.mapTo(HashSet()) { it.id }
        commit(next, deleted = before - after, restored = after - before)
    }

    private fun didChangeMemory(urgent: Boolean) {
        history.didChange(snippets)
        if (!isUnsaved) unsavedSince = monotonicMillis()
        generation += 1
        schedule(if (urgent) 0 else saveDelay())
    }

    private fun publish(contentChanged: Boolean = true) {
        if (contentChanged) revision += 1
        published.value = LibraryState(
            phase, snippets, shells, revision, writeFailure, isMissing = wasMissing && phase == LibraryPhase.QUARANTINED,
        )
    }

    private fun notReady(): StoreResult.Failure? = when (phase) {
        LibraryPhase.LOADING -> failure(StoreFailure.NotLoaded)
        LibraryPhase.QUARANTINED -> failure(StoreFailure.RecoveryRequired)
        LibraryPhase.READY -> null
    }

    private fun replacing(index: Int, snippet: Snippet): List<Snippet> = ArrayList(snippets).apply { set(index, snippet) }

    private inline fun <T> refusable(block: () -> T): StoreResult<T> = try {
        success(block())
    } catch (refused: ImportPlanner.Refused) {
        failure(refused.failure)
    }

    private companion object {
        const val FLUSH_ATTEMPTS = 3
        const val SHOWN_FAILURES = 2
        const val FIRST_RUN_PREFIX = "pre-sync-"

        fun <T> success(value: T): StoreResult<T> = StoreResult.Success(value)
        fun failure(reason: StoreFailure) = StoreResult.Failure(reason)

        fun frozen(snippets: List<Snippet>): List<Snippet> = Collections.unmodifiableList(ArrayList(snippets))

        /** Nothing in the four fields a user types into. Literal: a single space is somebody's text. */
        val Snippet.isBlankDraft: Boolean
            get() = name.isEmpty() && normalizedKeyword.isEmpty() && content.isEmpty() && tags.isEmpty()
    }
}

/** This snippet with [changes] applied, as the library stores it. Dates are the caller's. */
internal fun Snippet.with(changes: SnippetChanges): Snippet = copy(
    name = changes.name ?: name,
    keyword = changes.keyword ?: keyword,
    content = changes.content ?: content,
    tags = changes.tags ?: tags,
    isEnabled = changes.isEnabled ?: isEnabled,
    isPinned = changes.isPinned ?: isPinned,
).wellFormed()

/**
 * This snippet with its keyword sanitized, its tags normalized, and unpaired surrogates
 * replaced: a text that does not read back equal would look edited after every write.
 */
internal fun Snippet.wellFormed(): Snippet = copy(
    name = wellFormed(name),
    keyword = Snippet.sanitizedKeyword(wellFormed(keyword)),
    content = wellFormed(content),
    tags = SnippetTagging.normalizedTags(tags.map(::wellFormed)),
)
