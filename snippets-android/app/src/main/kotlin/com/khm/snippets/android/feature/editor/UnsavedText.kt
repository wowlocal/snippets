package com.khm.snippets.android.feature.editor

import com.khm.snippets.android.R
import com.khm.snippets.android.app.PendingEdits
import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.BodyVersion
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.errorOrNull
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.libraryErrorText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.feature.shared.vaultErrorText
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * What was typed into each snippet and is not saved yet, for the whole app. In memory only.
 *
 * It belongs to the snippet and not to a screen: an editor that opens while text of an earlier one
 * still waits shows that text, and saves go in the order of the typing, so that nothing older goes
 * over it later. Main thread.
 *
 * @param scope Outlives every editor.
 * @param clock Counts deep sleep, unlike `delay`.
 * @param pendingEdits Leaving the foreground saves all of it through this.
 */
class UnsavedTexts(
    internal val library: LibraryRepository,
    internal val vault: SecureVault,
    internal val operations: SnippetOperations,
    internal val notices: EditorNotices,
    internal val scope: CoroutineScope,
    internal val clock: MonotonicClock,
    internal val pendingEdits: PendingEdits = PendingEdits(),
) {
    private val texts = HashMap<UUID, UnsavedText>()

    /** The text of [id], which [editor] shows from now on. It ends with [UnsavedText.leave]. */
    fun open(id: UUID, editor: UnsavedText.Editor): UnsavedText =
        texts.getOrPut(id) { UnsavedText(id, this) }.also { it.enter(editor) }

    /** Before anything is on the screen: the time a secret may wait can have passed while the device slept. */
    fun onForegrounded() = texts.values.toList().forEach(UnsavedText::dropBodyWhenDue)

    internal fun close(text: UnsavedText) {
        texts.remove(text.id, text)
    }
}

/**
 * The unsaved text of the snippet [id], see [UnsavedTexts], and how it is saved.
 *
 * **An edit** ([pending]) that the library refuses is offered again until it takes it, every
 * [RETRY_MILLIS] and after [ATTEMPTS] of them every [CHECK_MILLIS]. The library refuses while it
 * cannot be read, or because the snippet is secure by now and the open vault cannot write. A try
 * keeps the session open, so the second kind then waits for the lock and is tried once more just
 * before it. After the lock the library takes it as an ordinary copy, and
 * [EditorNotice.KeptAsOrdinary] says so.
 *
 * **A secure body** ([body]) that could not be written is the only copy of what the user typed. It is
 * written before a lock, so this takes a full disk or a sync round that holds the file for seconds.
 * It then stays here, unseen while the vault is locked, and goes there as soon as that is open and
 * takes it; a reveal shows it. Without the key it cannot be sealed, and a key kept beside it would
 * protect nothing. It waits [LOCKED_TEXT_MILLIS] after a lock, which is the longest one
 * authentication keeps a body in memory anyway. Then it is dropped, with
 * [EditorNotice.SecureEditDropped]: a secret must not stay for as long as Android happens to keep
 * the process.
 *
 * The next editor shows a body that an earlier one left. Typing that goes on with it takes its place;
 * typing that replaces it does not end it, as if it came from another device: the vault then has both.
 * Only one of several open editors shows the body ([shownIn]), so none types over what another has saved.
 *
 * What ends the plaintext in each field is a table in `docs/design/screens-secure.md` §3.2; a new field
 * goes there and into `PlaintextInMemoryTest`.
 */
class UnsavedText internal constructor(internal val id: UUID, private val all: UnsavedTexts) {
    interface Editor {
        /** The fields show [entry] with what is not saved yet, see [over]: after a save, or when a later editor has gone. */
        fun onEditSaved(entry: LibraryEntry)

        /** A save ended: [saveError], and whether there is anything unsaved, may be new. */
        fun onSaveEnded()

        /** The vault is about to lock. What is typed after this could not be saved any more. */
        fun onLocking()

        /** The secure body leaves this one's screen: another editor has opened, or reveals it. */
        fun onShownElsewhere() = Unit
        fun onNotice(notice: EditorNotice)
    }

    private val library get() = all.library
    private val vault get() = all.vault
    private val operations get() = all.operations

    /** Those that are open, the newest last: the one before it may still be on its way out. */
    private val editors = ArrayList<Editor>()
    private val editor: Editor? get() = editors.lastOrNull()

    /** The one that reveals or shows the secure body, or did last: [body] was typed there. */
    private var shownIn: Editor? = null

    /** Typed and not in the library yet. */
    var pending = SnippetEdit()

    /** Taken from [pending] and on its way into the library. */
    private var saving = SnippetEdit()

    /** What the user saw before typing: per field, the last library value the field showed. */
    var agreed = Snippet(id = id, name = "", keyword = "", content = "")

    /** Whether the entry was secure when it was last there. */
    private var isSecure = false

    /** The user was told that the entry is deleted: nothing brings it back any more. */
    private var isGone = false

    /** Typed into the secure body and not in the vault yet. */
    private var body: String? = null

    /** The same from editors that have gone, oldest first. They are saved before [body]. */
    private val leftBodies = ArrayList<String>()

    /**
     * One of [leftBodies] that was saved while the next editor was open, until that types over it: see
     * [typeBody]. It is in the vault, so nothing is lost with this.
     */
    private var savedLeftBody: String? = null

    /** What the next save goes over, if not [bodyVersion]: the version under the text of an earlier editor. */
    private var typedOver: BodyVersion? = null

    /** On its way into the vault, and in neither of the others. */
    private var writing: Writing? = null

    /** @param isLeft one of [leftBodies]. */
    private class Writing(val text: String, val isLeft: Boolean) {
        /** The next editor has gone on typing in it. */
        var isContinued = false
    }

    /** What a reveal shows instead of the stored body. */
    val shownBody: String? get() = body ?: leftBodies.lastOrNull()

    /** The version of the body on screen, or of the one that is being typed over. */
    var bodyVersion: BodyVersion? = null
        private set
    val isSavingBody: Boolean get() = writing != null

    /** When the first keystroke of [pending] and of [body] came. */
    var editingSince: Long? = null
    var bodyEditingSince: Long? = null

    /** Since when a body waits for the key. */
    private var lockedSince: Long? = null
    private var isRefusedByVault = false
    private var editError: UiText? = null
    private var bodyError: UiText? = null

    private val editMutex = Mutex()
    private val bodyMutex = Mutex()
    private var offeringEdit: Job? = null
    private var offeringBody: Job? = null

    /** Why something is not saved, or that it was dropped. */
    val saveError: UiText? get() = editError ?: bodyError
    val unsavedEdit: SnippetEdit get() = saving.mergedWith(pending)
    val isEmpty: Boolean get() = pending.isEmpty && saving.isEmpty && shownBody == null && !isSavingBody

    private val preLockHook = vault.addPreLockHook {
        tellEditors { it.onLocking() }
        if (isRefusedByVault) saveEdit()
        saveBody()
        forgetSavedLeftBody()
        if (shownBody != null) lockedSince = all.clock.nowMillis()
    }
    private val pendingEdit = all.pendingEdits.register { save() }

    suspend fun save() {
        saveEdit()
        saveBody()
    }

    /** Deleted: nothing brings the snippet back, and nothing of it stays. */
    fun forget() {
        isGone = true
        pending = SnippetEdit()
        agreed = agreed.copy(content = "")
        forgetBody()
        offeringEdit?.cancel()
        offeringBody?.cancel()
    }

    internal fun enter(editor: Editor) {
        editors += editor
        isGone = false
        if (isEmpty) {
            editError = null
            bodyError = null
        }
        showOnlyIn(null)
        forgetSavedLeftBody()
    }

    /** What the others typed and is not saved stays, as text that they have left. */
    private fun showOnlyIn(next: Editor?) {
        if (next != null && next === shownIn) return
        shownIn = next
        body?.let(leftBodies::add)
        body = null
        editors.filter { it !== next }.forEach(Editor::onShownElsewhere)
    }

    private fun tellEditors(tell: (Editor) -> Unit) = editors.toList().forEach(tell)

    /**
     * [editor] has gone. What is not saved yet is offered further on, until all of it is.
     *
     * @param isBlank nothing is in it: a draft that was never used goes away with it.
     */
    fun leave(editor: Editor, isBlank: Boolean) {
        val wasNewest = this.editor === editor
        editors -= editor
        if (editors.isEmpty()) {
            shownIn = null
            forgetSavedLeftBody()
        } else {
            // The others must not type over what this one left.
            if (shownIn === editor) showOnlyIn(null)
            if (wasNewest) library.snapshot.value.entry(id)?.let { entry -> tellEditors { it.onEditSaved(entry) } }
        }
        all.scope.launch {
            save()
            library.flush()
            if (isBlank && editors.isEmpty() && pending.isEmpty) operations.discardBlankDraft(id)
            while (editors.isEmpty()) {
                offeringEdit?.join()
                offeringBody?.join()
                // Another editor may have come during the wait: this is its place now.
                if (editors.isNotEmpty()) return@launch
                if (isEmpty) return@launch close()
                save()
            }
        }
    }

    /**
     * Not before all is saved: a lock that comes until then still saves the body. All of it before
     * anything suspends: whoever opens the snippet from here on gets a new one.
     */
    private suspend fun close() {
        preLockHook.close()
        pendingEdit.close()
        all.close(this)
        library.flush()
    }

    // region The edit

    /** The library's [entry] with what is not saved yet, for the fields. */
    fun over(entry: LibraryEntry): Snippet {
        isGone = false
        isSecure = entry.isSecure
        val edit = unsavedEdit
        agreed = edit.takenBackFrom(entry.snippet, agreed)
        return edit.appliedTo(entry.snippet)
    }

    /**
     * Writes the queued edit. Once taken from the queue it is written even if the caller is
     * cancelled, and it goes back when it was refused: what is on screen is never dropped.
     */
    suspend fun saveEdit(): Unit = editMutex.withLock {
        val edit = pending
        val base = agreed
        pending = SnippetEdit()
        editingSince = null
        if (edit.isEmpty) return@withLock
        saving = edit
        agreed = edit.appliedTo(base)
        withContext(NonCancellable) {
            // With a base an entry that is gone comes back: not one deleted here, nor one that the
            // user was told is deleted.
            val isRemovedHere = operations.wasRemovedLocally(id)
            val entry = library.snapshot.value.entry(id)
            if (entry != null) isSecure = entry.isSecure
            var open = edit
            val error = when {
                entry == null && (isRemovedHere || isGone) -> LibraryError.NotFound
                isRemovedHere -> library.update(id, edit).errorOrNull()
                entry?.isSecure == true && edit.content != null -> {
                    // The text first and alone. It is kept as a copy, once: when the vault refuses the
                    // rest, that is offered again without it, whatever the user does with the copy.
                    val others = edit.copy(content = null)
                    val refusal = library.update(id, SnippetEdit(content = edit.content), others.appliedTo(base)).errorOrNull()
                    if (refusal == null || refusal == LibraryError.WriteFailed) open = others
                    if (open.isEmpty || open === edit) refusal else library.updateSecure(id, others, base).errorOrNull() ?: refusal
                }
                isSecure && edit.content == null -> library.updateSecure(id, edit, base).errorOrNull()
                else -> library.update(id, edit, base).errorOrNull()
            }
            saving = SnippetEdit()
            // Also when it became secure only just now.
            if (edit.content != null && noteOrdinaryCopy(edit.content)) open = open.copy(content = null)
            isRefusedByVault = error is LibraryError.VaultRefused
            // A write failure keeps the edit in the library.
            if (error != null && error != LibraryError.NotFound && error != LibraryError.WriteFailed) {
                pending = open.mergedWith(pending)
                agreed = open.takenBackFrom(agreed, base)
                offerEditAgain()
            } else {
                library.snapshot.value.entry(id)?.let { saved -> tellEditors { it.onEditSaved(saved) } }
            }
            // The body the user saw is a secret by now.
            if (unsavedEdit.content == null && library.snapshot.value.entry(id)?.isSecure == true) agreed = agreed.copy(content = "")
            editError = error?.takeIf { it != LibraryError.NotFound }?.let { uiText(R.string.editor_save_error, libraryErrorText(it)) }
            tellEditors { it.onSaveEnded() }
        }
    }

    private fun offerEditAgain() {
        if (offeringEdit?.isActive == true) return
        offeringEdit = all.scope.launch {
            var attempts = 0
            while (!pending.isEmpty) {
                val wasOpen = isVaultOpen()
                attempts += 1
                val patience = when {
                    attempts <= ATTEMPTS -> RETRY_MILLIS
                    isRefusedByVault && wasOpen -> Long.MAX_VALUE
                    else -> CHECK_MILLIS
                }
                if (awaitUnlessDeleted(patience) { isVaultOpen() != wasOpen }) attempts = 0
                saveEdit()
            }
        }
    }

    /** @return whether [isReached] became true, or the user deleted the snippet, within [millis]. */
    private suspend fun awaitUnlessDeleted(millis: Long, isReached: () -> Boolean): Boolean =
        withTimeoutOrNull(millis) { combine(vault.state, library.snapshot) { _, _ -> isReached() || isDeletedHere() }.first { it } } != null

    private fun isDeletedHere() = operations.wasRemovedLocally(id)

    private fun isVaultOpen() = vault.state.value is VaultState.Unlocked

    /**
     * The snippet has moved into the vault, which was locked: the user has to know where the text is,
     * and that it is readable.
     *
     * @return whether there is such a copy.
     */
    private fun noteOrdinaryCopy(text: String): Boolean {
        val snapshot = library.snapshot.value
        if (snapshot.entry(id)?.isSecure != true) return false
        // The same text may have been kept before, and that copy edited or made secure since.
        val copy = LocalMerge.typedCopyIds(id, text).map(snapshot::entry).takeWhile { it != null }
            .firstOrNull { it?.isSecure == false && it.snippet.content == text } ?: return false
        raise(EditorNotice.KeptAsOrdinary(copy.snippet.id))
        return true
    }

    private fun raise(notice: EditorNotice) {
        all.notices.raise(notice, isHeld = editor != null, snippet = id)
        editor?.onNotice(notice)
    }

    // endregion

    // region The secure body

    /**
     * The first keystroke over the text of an earlier editor tells whether it goes on with that text,
     * which then needs no version of its own.
     */
    fun typeBody(text: String) {
        if (body == null) {
            val written = writing?.takeIf { it.isLeft }
            when {
                leftBodies.isNotEmpty() -> if (leftBodies.last() in text) leftBodies.removeAt(leftBodies.lastIndex)
                written != null -> written.isContinued = written.text in text
                savedLeftBody?.let { it in text } == true -> typedOver = null
            }
            savedLeftBody = null
        }
        body = text
        lockedSince = null
    }

    /** Before the saves of a reveal in [editor]: what was saved until now is the stored body like any other. */
    fun onRevealing(editor: Editor) {
        showOnlyIn(editor)
        forgetSavedLeftBody()
    }

    /** Whether [editor] may show what it revealed: no other one has opened or revealed since. */
    fun isShownIn(editor: Editor): Boolean = shownIn === editor

    /** The stored body is on the screen, in this [version]. */
    fun onRevealed(version: BodyVersion) {
        if (version != bodyVersion) forgetSavedLeftBody()
        bodyVersion = version
    }

    private fun forgetSavedLeftBody() {
        savedLeftBody = null
        if (shownBody == null && writing == null) typedOver = null
    }

    /** One at a time: each save goes over the version the one before it made. */
    suspend fun saveBody(): Unit = withContext(NonCancellable) {
        bodyMutex.withLock {
            dropBodyWhenDue()
            while (leftBodies.isNotEmpty()) {
                val left = Writing(leftBodies.removeAt(0), isLeft = true)
                val under = typedOver ?: bodyVersion
                if (!store(left) { if (!left.isContinued) leftBodies.add(0, left.text) }) return@withLock
                typedOver = under.takeUnless { left.isContinued }
                savedLeftBody = left.text.takeIf { body == null && editor != null }
            }
            val text = body ?: return@withLock
            val typing = shownIn
            body = null
            bodyEditingSince = null
            val isStored = store(Writing(text, isLeft = false)) {
                when {
                    // The list was empty when this write began: what is there now was typed later.
                    leftBodies.isNotEmpty() -> Unit
                    typing !== shownIn && editor != null -> leftBodies += text
                    body == null -> body = text
                }
            }
            if (isStored) typedOver = null
        }
        tellEditors { it.onSaveEnded() }
    }

    /** @param keep puts the text back: the vault did not take it. */
    private suspend fun store(text: Writing, keep: () -> Unit): Boolean {
        writing = text
        val base = (typedOver ?: bodyVersion)?.takeUnless { isDeletedHere() }?.let { BodyBase(it, agreed) }
        val result = vault.updateBody(id, text.text, base)
        writing = null
        val error = (result as? VaultResult.Failure)?.error
        when {
            result is VaultResult.Success -> bodyVersion = result.value
            // Only the user's own deletion ends what was typed.
            isDeletedHere() -> forgetBody()
            else -> {
                keep()
                offerBodyAgain()
            }
        }
        // Otherwise the vault was open, and the time counts from the next lock.
        if (error != VaultError.Locked) lockedSince = null
        bodyError = when (error) {
            null -> null
            VaultError.Locked -> uiText(R.string.editor_secure_edit_waits)
            else -> uiText(R.string.editor_secure_save_error, vaultErrorText(error))
        }
        return error == null
    }

    private fun forgetBody() {
        body = null
        leftBodies.clear()
        savedLeftBody = null
        typedOver = null
        lockedSince = null
    }

    /** Until the text is in the vault. After [ATTEMPTS] in one session the lock saves, and then the next session. */
    private fun offerBodyAgain() {
        if (offeringBody?.isActive == true) return
        offeringBody = all.scope.launch {
            var attempts = 0
            while (shownBody != null) {
                if (isVaultOpen() && attempts < ATTEMPTS) {
                    attempts += 1
                    awaitUnlessDeleted(RETRY_MILLIS) { !isVaultOpen() }
                } else {
                    attempts = 0
                    awaitKey()
                }
                if (isDeletedHere()) forgetBody()
                saveBody()
            }
        }
    }

    /** Until the vault is open again, the snippet is deleted here, or the text has been dropped. */
    private suspend fun awaitKey() {
        awaitUnlessDeleted(Long.MAX_VALUE) { !isVaultOpen() }
        if (shownBody == null || isDeletedHere()) return
        if (lockedSince == null) lockedSince = all.clock.nowMillis()
        bodyError = uiText(R.string.editor_secure_edit_waits)
        tellEditors { it.onSaveEnded() }
        while (shownBody != null) {
            // In steps: this wait stands still in deep sleep, and the clock does not.
            val left = (lockedSince ?: return) + LOCKED_TEXT_MILLIS - all.clock.nowMillis()
            val isOver = awaitUnlessDeleted(left.coerceIn(1, CHECK_MILLIS), ::isVaultOpen)
            dropBodyWhenDue()
            if (isOver) {
                lockedSince = null
                return
            }
        }
    }

    /** Asked before the text is shown or saved. */
    fun dropBodyWhenDue() {
        val since = lockedSince ?: return
        if (shownBody == null || all.clock.nowMillis() - since < LOCKED_TEXT_MILLIS) return
        forgetBody()
        bodyError = uiText(R.string.editor_secure_edit_dropped)
        raise(EditorNotice.SecureEditDropped)
        tellEditors { it.onSaveEnded() }
    }

    // endregion

    /** Nothing that was typed: this may end up in a log. */
    override fun toString(): String = "UnsavedText(<hidden>)"

    companion object {
        /** Refused text is offered again after this. */
        const val RETRY_MILLIS = 2_000L

        /** How often it is offered to one session, [RETRY_MILLIS] apart. */
        private const val ATTEMPTS = 30

        /** After those, and how often the clock is asked whether secure text has waited too long. */
        private const val CHECK_MILLIS = 60_000L

        /** How long secure text that is not saved stays in memory after a lock. */
        const val LOCKED_TEXT_MILLIS = VaultSession.MAXIMUM_WINDOW_MILLIS
    }
}
