package com.khm.snippets.android.feature.editor

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.PendingEdits
import com.khm.snippets.android.R
import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.BodyVersion
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.KeywordAdvisor
import com.khm.snippets.android.data.KeywordDraft
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.data.MonotonicClock
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SnippetResolver
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.UndoToken
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.data.errorOrNull
import com.khm.snippets.android.feature.shared.AppDialog
import com.khm.snippets.android.feature.shared.ConversionResult
import com.khm.snippets.android.feature.shared.CopyResult
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.Feedback
import com.khm.snippets.android.feature.shared.InsertResult
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.errorDialog
import com.khm.snippets.android.feature.shared.libraryErrorText
import com.khm.snippets.android.feature.shared.saveProblemText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.feature.shared.vaultErrorText
import com.khm.snippets.android.feature.shared.vaultFailureFeedback
import com.khm.snippets.android.nav.SettingsSecureRoute
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.platform.CaptureRisk
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.ui.components.SnippetsHaptic
import com.khm.snippets.android.ui.components.SnackbarTiming
import com.khm.snippets.android.ui.model.LockReason
import com.khm.snippets.android.ui.model.ProtectedCause
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.android.ui.model.TextHighlight
import com.khm.snippets.android.ui.model.UnavailableCause
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.vault.VaultSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * EDIT (screens-library-editor.md §6, screens-secure.md §3, §4): one entry, saved as it is
 * typed. There is no Save and no discard dialog.
 *
 * Text fields are snapshot state ([name], [body], [keyword], [tagInput]); every change is
 * queued as a field-level [SnippetEdit] and written after [SAVE_DEBOUNCE_MILLIS] of quiet, or
 * after [SAVE_AT_LEAST_EVERY_MILLIS] of typing without a pause, at once for tags and switches,
 * and on blur, stop and leave. An edit the library refuses stays queued and is tried again.
 *
 * A change from another device goes into every field without unsaved typing, also the one the user
 * is in, as on iOS (`refreshOrdinaryEditorInPlace`). Unsaved typing is saved together with what it
 * was typed over ([agreed], [bodyVersion]), so the library keeps the other device's text beside it.
 *
 * The revealed secure body lives in [securePanel] only: never in saved state, wiped on lock.
 *
 * **Secure text that could not be written** ([secureBodyPending]) is the exception, because it is the
 * only copy of what the user typed. It is written before a lock, so this takes a full disk or a sync
 * round that holds the file for seconds. It then stays in memory, unseen while the panel is locked,
 * and goes to the vault as soon as that is open and takes it, also after the screen has gone; a
 * reveal shows it. Without the key it cannot be sealed, and a key kept beside it would protect
 * nothing. It waits [LOCKED_TEXT_MILLIS] after a lock, which is the longest one authentication keeps
 * a body in memory anyway. Then it is dropped and the editor says so: a secret must not stay for as
 * long as Android happens to keep the process.
 *
 * @param appScope Outlives the ViewModel: the final save and the blank-draft discard run there.
 * @param clipboardStandIn Shown for `{clipboard}` in the placeholder preview.
 * @param notices Keeps what the editor's banners say until somebody has had the time to read it.
 * @param pendingEdits Leaving the foreground saves this editor through it.
 * @param adviceDispatcher Compares the keyword with every other one: too much for the main thread
 *   in a large library, so it follows the typing instead of holding it up.
 * @param isPlainTextLibrary A plain-text Git library is active (the make-ordinary dialog says so).
 */
class EditorViewModel(
    private val id: UUID,
    private val library: LibraryRepository,
    private val vault: SecureVault,
    private val resolver: SnippetResolver,
    private val advisor: KeywordAdvisor,
    private val operations: SnippetOperations,
    private val clipboard: ClipboardService,
    private val time: TimeFormatter,
    private val captureRisk: StateFlow<CaptureRisk>,
    private val appScope: CoroutineScope,
    private val clipboardStandIn: String,
    private val isPlainTextLibrary: () -> Boolean,
    private val notices: EditorNotices,
    pendingEdits: PendingEdits = PendingEdits(),
    private val clock: MonotonicClock = MonotonicClock.System,
    private val adviceDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel(), EditorActions, EditorDraft {
    private val state = MutableStateFlow(EditorUiState())
    private val effectChannel = EffectChannel<EditorEffect>()
    private val saveMutex = Mutex()

    private class AdviceRequest(val draft: KeywordDraft, val snapshot: LibrarySnapshot)

    private val adviceRequests = MutableStateFlow<AdviceRequest?>(null)
    private var pending = SnippetEdit()

    /** Taken from the queue and on its way into the library. */
    private var saving = SnippetEdit()

    /** What the user saw before typing: per field, the last library value the field showed. */
    private var agreed = Snippet(id = id, name = "", keyword = "", content = "")

    // What a late keystroke in each field was typed over.
    private val replacedNames = ReplacedTexts()
    private val replacedKeywords = ReplacedTexts()
    private val replacedBodies = ReplacedTexts()
    private var saveJob: Job? = null
    private var tags: List<String> = emptyList()
    private var enabled = true
    private var pinned = false
    private var isSecure = false
    private var entrySeen = false

    /** Typed into the secure body and not in the vault yet. In memory only. */
    private var secureBodyPending: String? = null
    private var offeringBody: Job? = null

    /** The version of the body on screen, or of the one that is being typed over. */
    private var bodyVersion: BodyVersion? = null
    private var isSavingBody = false
    private val secureSaveMutex = Mutex()
    private var secureSaveJob: Job? = null
    private var copiedJob: Job? = null
    private var secureSaveError: UiText? = null
    private var librarySaveError: UiText? = null
    private var editingSince: Long? = null
    private var secureEditingSince: Long? = null
    private val preLockHook: AutoCloseable
    private val pendingEdit: AutoCloseable

    private var isVisible = false
    private var isCleared = false

    /** Their banners have not been on the screen for [READING_MILLIS] yet. */
    private val unreadNotices = LinkedHashSet<EditorNotice>()
    private var readingJob: Job? = null

    /** The vault is closing the session and took the body off the screen; the reason is still to come. */
    private var isLockAnnounced = false

    val uiState: StateFlow<EditorUiState> = state.asStateFlow()
    val effects: Flow<EditorEffect> = effectChannel.flow

    /** The countdown row after a secure copy; shared with the library. */
    val countdown = clipboard.countdown

    final override var nameField: TextFieldValue by mutableStateOf(TextFieldValue(""))
        private set
    final override var bodyField: TextFieldValue by mutableStateOf(TextFieldValue(""))
        private set
    final override var keyword: TextFieldValue by mutableStateOf(TextFieldValue(""))
        private set
    final override var textVersion: Int by mutableIntStateOf(0)
        private set
    final override var tagInput: String by mutableStateOf("")
        private set

    /** The secure body panel; [SecurePanelState.Revealed] holds the only plaintext copy. */
    final override var securePanel: SecurePanelState by mutableStateOf(SecurePanelState.Locked())
        private set

    val name: String get() = nameField.text
    val body: String get() = bodyField.text

    init {
        onSnapshot(library.snapshot.value)
        viewModelScope.launch { library.snapshot.collect(::onSnapshot) }
        viewModelScope.launch { adviceRequests.filterNotNull().collectLatest(::advise) }
        viewModelScope.launch { vault.state.collect(::onVaultState) }
        viewModelScope.launch { captureRisk.collect(::onCaptureRisk) }
        viewModelScope.launch { library.saveProblem.collect { publish() } }
        // The vault saves a pending secure edit through this before every lock. The body goes off
        // the screen first: what would be typed after the save could not be saved any more.
        preLockHook = vault.addPreLockHook {
            if (securePanel is SecurePanelState.Revealed) {
                isLockAnnounced = true
                securePanel = SecurePanelState.Locked()
            }
            saveSecureBody()
        }
        pendingEdit = pendingEdits.register {
            commit()
            saveSecureBody()
        }
    }

    // region Fields

    override fun onNameChange(value: TextFieldValue, textVersion: Int) {
        val older = replacedNames.under(textVersion, value.text)
        // Only the cursor moved, in a text that is not there any more.
        if (value.text == older) return
        val isEdit = value.text != name
        nameField = value
        if (!isEdit) return
        if (older != null) agreed = agreed.copy(name = older)
        replacedNames.clear()
        queue(SnippetEdit(name = value.text))
    }

    override fun onBodyChange(value: TextFieldValue, textVersion: Int) {
        // On its way into the vault: text typed now would be left behind in the clear.
        if (isSecure || state.value.isConverting) return
        val older = replacedBodies.under(textVersion, value.text)
        if (value.text == older) return
        val isEdit = value.text != body
        bodyField = value
        if (!isEdit) return
        if (older != null) agreed = agreed.copy(content = older)
        replacedBodies.clear()
        queue(SnippetEdit(content = value.text))
    }

    override fun onKeywordChange(value: TextFieldValue, textVersion: Int) {
        val older = replacedKeywords.under(textVersion, value.text)
        val old = older ?: keyword.text
        when (val edit = EditorInput.keywordEdit(old, value.text)) {
            EditorInput.KeywordEdit.CompleteAtEnd -> complete()
            EditorInput.KeywordEdit.Ignore -> Unit
            is EditorInput.KeywordEdit.Text -> {
                if (edit.keyword == older) return
                keyword = if (edit.keyword == value.text) value else TextFieldValue(edit.keyword, TextRange(edit.keyword.length))
                if (edit.keyword == old) return
                if (older != null) agreed = agreed.copy(keyword = older)
                replacedKeywords.clear()
                queue(SnippetEdit(keyword = edit.keyword))
            }
        }
    }

    override fun onKeywordTab(): Boolean = complete()

    override fun onKeywordSuggestion(keyword: String) {
        this.keyword = TextFieldValue(keyword, TextRange(keyword.length))
        queue(SnippetEdit(keyword = keyword))
    }

    /** Completes the next unambiguous keyword part; false when there is none. */
    private fun complete(): Boolean {
        val completed = advisor.completion(keyword.text, id, library.snapshot.value) ?: return false
        keyword = TextFieldValue(completed, TextRange(completed.length))
        queue(SnippetEdit(keyword = completed))
        return true
    }

    override fun onTagInputChange(text: String) {
        val edit = EditorInput.tagInputEdit(text)
        tagInput = edit.pending
        if (edit.committed.isNotEmpty()) setTags(EditorInput.withTags(tags, edit.committed)) else publish()
    }

    override fun onTagCommit() {
        val typed = tagInput
        tagInput = ""
        if (typed.isBlank()) publish() else setTags(EditorInput.withTags(tags, listOf(typed)))
    }

    override fun onTagEnter() {
        val completion = state.value.tagCompletions.firstOrNull()
        if (completion != null) onTagCompletion(completion) else onTagCommit()
    }

    override fun onTagTab(): Boolean {
        onTagCompletion(state.value.tagCompletions.firstOrNull() ?: return false)
        return true
    }

    override fun onTagCompletion(tag: TagUi) {
        tagInput = ""
        setTags(EditorInput.withTags(tags, listOf(tag.name)))
    }

    override fun onRemoveTag(tag: TagUi) = setTags(EditorInput.withoutTag(tags, tag.folded))

    override fun onRemoveLastTag() {
        if (tags.isNotEmpty()) setTags(tags.dropLast(1))
    }

    private fun setTags(newTags: List<String>) {
        if (newTags != tags) {
            tags = newTags
            queue(SnippetEdit(tags = newTags), immediate = true)
        } else {
            publish()
        }
    }

    override fun onFieldFocusChanged(field: EditorField, focused: Boolean) {
        if (focused) return
        if (field == EditorField.SecureBody) {
            viewModelScope.launch { saveSecureBody() }
            return
        }
        // Blur writes at once.
        saveJob?.cancel()
        viewModelScope.launch { commit() }
    }

    override fun onEnabledChange(enabled: Boolean) {
        this.enabled = enabled
        queue(SnippetEdit(isEnabled = enabled), immediate = true)
        effectChannel.send(EditorEffect.Haptic(if (enabled) SnippetsHaptic.ToggledOn else SnippetsHaptic.ToggledOff))
    }

    override fun onTogglePin() {
        lockRevealed()
        pinned = !pinned
        queue(SnippetEdit(isPinned = pinned), immediate = true)
        effectChannel.send(EditorEffect.Haptic(if (pinned) SnippetsHaptic.ToggledOn else SnippetsHaptic.ToggledOff))
    }

    // endregion

    // region Saving

    private fun queue(edit: SnippetEdit, immediate: Boolean = false) {
        pending = pending.mergedWith(edit)
        saveJob?.cancel()
        val since = editingSince ?: clock.nowMillis().also { editingSince = it }
        saveLater(if (immediate) 0 else quietTime(since))
        publish()
    }

    private fun saveLater(delayMillis: Long) {
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            if (delayMillis > 0) delay(delayMillis)
            commit()
        }
    }

    /** How long to wait for a pause. Somebody who never pauses is saved all the same. */
    private fun quietTime(since: Long): Long =
        minOf(SAVE_DEBOUNCE_MILLIS, since + SAVE_AT_LEAST_EVERY_MILLIS - clock.nowMillis()).coerceAtLeast(0)

    /**
     * Writes the queued edit. Once taken from the queue it is written even if the caller is
     * cancelled, and it goes back when it was refused: what is on screen is never dropped.
     *
     * @return whether nothing is left to write.
     */
    private suspend fun commit(): Boolean = saveMutex.withLock {
        val edit = pending
        val base = agreed
        pending = SnippetEdit()
        editingSince = null
        if (edit.isEmpty) return@withLock true
        saving = edit
        agreed = edit.appliedTo(base)
        withContext(NonCancellable) {
            // With a base an entry that is gone comes back: not one deleted here, nor one that the
            // user was told is deleted.
            val isRemovedHere = operations.wasRemovedLocally(id)
            val staysGone = library.snapshot.value.entry(id) == null && (isRemovedHere || state.value.status == EditorStatus.Gone)
            val error = when {
                staysGone -> Outcome.Failure(LibraryError.NotFound)
                isRemovedHere -> library.update(id, edit)
                isSecure && edit.content == null -> library.updateSecure(id, edit, base)
                else -> library.update(id, edit, base)
            }.errorOrNull()
            saving = SnippetEdit()
            if (edit.content != null) noteOrdinaryCopy(edit.content)
            // A write failure keeps the edit in the library.
            val isRefused = error != null && error != LibraryError.NotFound && error != LibraryError.WriteFailed
            if (isRefused) {
                pending = edit.mergedWith(pending)
                agreed = edit.takenBackFrom(agreed, base)
                saveLater(RETRY_MILLIS)
            } else {
                // The fields that waited for this follow the library again.
                library.snapshot.value.entry(id)?.let(::applyRemote)
            }
            librarySaveError = error?.takeIf { it != LibraryError.NotFound }?.let { uiText(R.string.editor_save_error, libraryErrorText(it)) }
            publish()
            closeIfGone()
            !isRefused
        }
    }

    /** The snippet has moved into the vault, which was locked: the user has to know where the text is, and that it is readable. */
    private fun noteOrdinaryCopy(text: String) {
        val snapshot = library.snapshot.value
        if (snapshot.entry(id)?.isSecure != true) return
        val copyId = LocalMerge.typedCopyId(id, text)
        if (snapshot.entry(copyId)?.isSecure != false) return
        state.update { it.copy(isKeptAsOrdinary = true) }
        raise(EditorNotice.KeptAsOrdinary(copyId))
    }

    /** What a banner says from now on. Until somebody has had the time to read it there, [notices] keeps it. */
    private fun raise(notice: EditorNotice) {
        if (!isCleared) unreadNotices += notice
        notices.raise(notice, isHeld = !isCleared)
        followReading()
    }

    /** The editor came on the screen, with its banners, or left it. */
    fun onVisibilityChanged(visible: Boolean) {
        isVisible = visible
        followReading()
    }

    private fun followReading() {
        readingJob?.cancel()
        if (!isVisible || unreadNotices.isEmpty()) return
        readingJob = viewModelScope.launch {
            delay(READING_MILLIS)
            unreadNotices.forEach(notices::seen)
            unreadNotices.clear()
        }
    }

    /** One at a time: each save goes over the version the one before it made. */
    private suspend fun saveSecureBody(): Unit = withContext(NonCancellable) {
        secureSaveMutex.withLock {
            val text = secureBodyPending ?: return@withLock
            secureBodyPending = null
            secureEditingSince = null
            isSavingBody = true
            val base = bodyVersion?.takeUnless { operations.wasRemovedLocally(id) }?.let { BodyBase(it, agreed) }
            val result = vault.updateBody(id, text, base)
            isSavingBody = false
            if (result is VaultResult.Success) bodyVersion = result.value
            val error = (result as? VaultResult.Failure)?.error
            // Only the user's own deletion ends what was typed.
            if (error != null && !operations.wasRemovedLocally(id)) {
                if (secureBodyPending == null) secureBodyPending = text
                offerBodyAgain()
            }
            secureSaveError = when (error) {
                null -> null
                VaultError.Locked -> uiText(R.string.editor_secure_edit_waits)
                else -> uiText(R.string.editor_secure_save_error, vaultErrorText(error))
            }
            publish()
        }
        lockIfReplaced()
        closeIfGone()
    }

    /**
     * Tries again until the text is in the vault. A try keeps the session open, so there are
     * [BODY_ATTEMPTS] of them in one: after that the lock saves, and then the next session.
     */
    private fun offerBodyAgain() {
        if (offeringBody?.isActive == true) return
        offeringBody = appScope.launch {
            var attempts = 0
            while (secureBodyPending != null) {
                if (vault.state.value is VaultState.Unlocked && attempts < BODY_ATTEMPTS) {
                    attempts += 1
                    delay(RETRY_MILLIS)
                } else {
                    attempts = 0
                    vault.state.first { it !is VaultState.Unlocked }
                    if (withTimeoutOrNull(LOCKED_TEXT_MILLIS) { vault.state.first { it is VaultState.Unlocked } } == null) dropSecureBody()
                }
                saveSecureBody()
            }
        }
    }

    private fun dropSecureBody() {
        if (secureBodyPending == null) return
        secureBodyPending = null
        secureSaveError = uiText(R.string.editor_secure_edit_dropped)
        raise(EditorNotice.SecureEditDropped)
        publish()
    }

    private fun saveSecureBodyLater(delayMillis: Long) {
        secureSaveJob?.cancel()
        secureSaveJob = viewModelScope.launch {
            delay(delayMillis)
            saveSecureBody()
        }
    }

    override fun onStop() {
        saveJob?.cancel()
        viewModelScope.launch {
            commit()
            saveSecureBody()
        }
    }

    override fun onCleared() {
        isVisible = false
        isCleared = true
        notices.release(unreadNotices)
        pendingEdit.close()
        saveJob?.cancel()
        // The tag field may be gone before it could report the loss of focus that commits its text.
        if (tagInput.isNotBlank() && state.value.status != EditorStatus.Gone) {
            tags = EditorInput.withTags(tags, listOf(tagInput))
            pending = pending.mergedWith(SnippetEdit(tags = tags))
        }
        tagInput = ""
        // The store decides what blank means and only ever takes back its own draft.
        val blank = !isSecure && name.isEmpty() && keyword.text.isEmpty() && body.isEmpty() && tags.isEmpty()
        appScope.launch {
            var attempts = 1
            while (!commit() && attempts < FINAL_ATTEMPTS) {
                attempts += 1
                delay(RETRY_MILLIS)
            }
            saveSecureBody()
            library.flush()
            if (blank) operations.discardBlankDraft(id)
            offeringBody?.join()
            // Kept until here: a lock that comes now still saves the body.
            preLockHook.close()
        }
    }

    // endregion

    // region Store and vault

    private fun hasUnsavedText(): Boolean = !pending.isEmpty || !saving.isEmpty || secureBodyPending != null || isSavingBody

    /** After a save: an entry that is still gone, with nothing left that could bring it back, stays gone. */
    private fun closeIfGone() {
        val snapshot = library.snapshot.value
        if (snapshot.entry(id) == null && !hasUnsavedText()) onSnapshot(snapshot)
    }

    private fun onSnapshot(snapshot: LibrarySnapshot) {
        val entry = snapshot.entry(id)
        if (entry == null) {
            if (snapshot.availability != LibraryAvailability.Ready || state.value.status == EditorStatus.Gone) return
            val isRemovedHere = operations.wasRemovedLocally(id)
            if (hasUnsavedText() && !isRemovedHere) {
                // Deleted on another device: the typing brings it back, if not now then when it is
                // offered again.
                viewModelScope.launch {
                    commit()
                    saveSecureBody()
                }
                return
            }
            pending = SnippetEdit()
            secureBodyPending = null
            offeringBody?.cancel()
            state.update { it.copy(status = EditorStatus.Gone) }
            when {
                // Deleted here: the delete that removed it already closed the editor.
                isRemovedHere -> Unit
                entrySeen -> {
                    effectChannel.send(
                        EditorEffect.ShowSnackbar(
                            SnackbarRequest(uiText(R.string.snackbar_deleted_elsewhere, displayName())),
                        ),
                    )
                    effectChannel.send(EditorEffect.Close(EditorCloseReason.DeletedElsewhere))
                }
                else -> effectChannel.send(EditorEffect.Close(EditorCloseReason.Missing))
            }
            return
        }
        if (!entrySeen) {
            entrySeen = true
            load(entry)
        } else {
            applyRemote(entry)
        }
    }

    private fun load(entry: LibraryEntry) {
        val snippet = entry.snippet
        agreed = snippet
        nameField = TextFieldValue(snippet.name, TextRange(snippet.name.length))
        keyword = TextFieldValue(snippet.normalizedKeyword, TextRange(snippet.normalizedKeyword.length))
        isSecure = entry.isSecure
        bodyField = if (entry.isSecure) TextFieldValue("") else TextFieldValue(snippet.content, TextRange(snippet.content.length))
        tags = snippet.tags
        enabled = snippet.isEnabled
        pinned = snippet.isPinned
        publish()
    }

    /** The library's version, in every field without typing that is not in the library yet. */
    private fun applyRemote(entry: LibraryEntry) {
        val unsaved = saving.mergedWith(pending)
        agreed = unsaved.takenBackFrom(entry.snippet, agreed)
        val snippet = unsaved.appliedTo(entry.snippet)
        tags = snippet.tags
        enabled = snippet.isEnabled
        pinned = snippet.isPinned
        if (entry.isSecure != isSecure) {
            // Made secure or ordinary: the editor rebinds to the other kind of body.
            isSecure = entry.isSecure
            wipeSecureBody()
            securePanel = SecurePanelState.Locked()
        }
        showTexts(snippet.name, if (unsaved.keyword == null) snippet.normalizedKeyword else keyword.text, if (isSecure) "" else snippet.content)
        // The body is a secret now.
        if (isSecure) replacedBodies.clear()
        lockIfReplaced()
        publish()
    }

    private fun showTexts(newName: String, newKeyword: String, newBody: String) {
        if (newName == name && newKeyword == keyword.text && newBody == body) return
        if (newName != name) replacedNames.add(textVersion, name)
        if (newKeyword != keyword.text) replacedKeywords.add(textVersion, keyword.text)
        if (newBody != body) replacedBodies.add(textVersion, body)
        textVersion += 1
        nameField = EditorInput.replaced(nameField, newName)
        keyword = EditorInput.replaced(keyword, newKeyword)
        bodyField = EditorInput.replaced(bodyField, newBody)
    }

    /** Another version of the revealed body arrived: it locks as on iOS, and reveals the new one next. */
    private fun lockIfReplaced() {
        if (isSavingBody || securePanel !is SecurePanelState.Revealed) return
        if (vault.bodyVersion(id) != bodyVersion) lockRevealed()
    }

    private fun onVaultState(vaultState: VaultState) {
        if (!isSecure) return
        val panel = securePanel
        securePanel = when (vaultState) {
            is VaultState.Unavailable -> when (vaultState.cause) {
                VaultUnavailableCause.NoScreenLock -> SecurePanelState.Unavailable(UnavailableCause.NoScreenLock)
                VaultUnavailableCause.Unreadable -> lockedFrom(panel, null)
            }
            is VaultState.KeyMissing -> SecurePanelState.Unavailable(
                when (vaultState.owner) {
                    VaultOwner.Device -> UnavailableCause.VaultKeyMissing
                    VaultOwner.GitLibrary -> UnavailableCause.GitVaultNotSetUp
                    VaultOwner.ICloudLibrary -> UnavailableCause.ICloudVaultNotLinked
                },
            )
            VaultState.NoVault -> SecurePanelState.Unavailable(UnavailableCause.VaultKeyMissing)
            is VaultState.Locked -> if (isLockAnnounced) {
                isLockAnnounced = false
                SecurePanelState.Locked(reasonOf(vaultState.lastLock))
            } else {
                lockedFrom(panel, reasonOf(vaultState.lastLock))
            }
            is VaultState.Unlocked -> if (panel is SecurePanelState.Unavailable) SecurePanelState.Locked() else panel
        }
    }

    /** The panel after the session ended: a revealed body locks with the reason; an open prompt keeps waiting. */
    private fun lockedFrom(panel: SecurePanelState, reason: LockReason?): SecurePanelState = when (panel) {
        SecurePanelState.Unlocking, is SecurePanelState.Locked -> panel
        is SecurePanelState.Revealed -> {
            wipeSecureBody()
            SecurePanelState.Locked(reason)
        }
        is SecurePanelState.Protected, is SecurePanelState.Unavailable -> SecurePanelState.Locked()
    }

    private fun reasonOf(cause: VaultLockCause?): LockReason? = when (cause) {
        VaultLockCause.IdleTimeout -> LockReason.IdleTimeout
        VaultLockCause.SessionExpired -> LockReason.SessionExpired
        VaultLockCause.LeftApp -> LockReason.LeftApp
        VaultLockCause.Manual, VaultLockCause.OneUseAuthentication, null -> null
    }

    private fun onCaptureRisk(risk: CaptureRisk) {
        val panel = securePanel
        when {
            risk != CaptureRisk.None && panel is SecurePanelState.Revealed -> {
                viewModelScope.launch { saveSecureBody() }
                securePanel = SecurePanelState.Protected(causeOf(risk))
            }
            risk == CaptureRisk.None && panel is SecurePanelState.Protected -> securePanel = SecurePanelState.Locked()
        }
    }

    private fun causeOf(risk: CaptureRisk): ProtectedCause =
        if (risk == CaptureRisk.ScreenRecording) ProtectedCause.ScreenRecording else ProtectedCause.UnprotectedDisplay

    // endregion

    // region Secure body

    override fun onReveal() {
        if (securePanel !is SecurePanelState.Locked) return
        securePanel = SecurePanelState.Unlocking
        viewModelScope.launch {
            when (val result = revealWithTyping()) {
                is VaultResult.Success -> {
                    val risk = captureRisk.value
                    if (risk != CaptureRisk.None) {
                        securePanel = SecurePanelState.Protected(causeOf(risk))
                    } else {
                        securePanel = SecurePanelState.Revealed(result.value)
                        effectChannel.send(EditorEffect.FocusSecureBody)
                    }
                }
                VaultResult.Cancelled -> securePanel = SecurePanelState.Locked()
                is VaultResult.Failure -> {
                    securePanel = SecurePanelState.Locked()
                    showVaultFailure(R.string.error_title_reveal, result.error)
                }
            }
        }
    }

    /** What the last reveal left to save goes first: it still needs the version it was typed over. While it cannot, it is the body. */
    private suspend fun revealWithTyping(): VaultResult<String> {
        saveSecureBody()
        if (secureBodyPending != null) {
            // Not [SecureVault.reveal]: the entry may be gone, and this brings it back.
            when (val opened = vault.unlock(displayName())) {
                is VaultResult.Success -> saveSecureBody()
                VaultResult.Cancelled -> return VaultResult.Cancelled
                is VaultResult.Failure -> return opened
            }
        }
        return secureBodyPending?.let { VaultResult.Success(it) } ?: revealKnownVersion()
    }

    /** Reveals until the version of what came back is certain: sync may replace it during the prompt. */
    private suspend fun revealKnownVersion(): VaultResult<String> {
        while (true) {
            val version = vault.bodyVersion(id)
            val result = vault.reveal(id)
            if (result !is VaultResult.Success) return result
            if (version != null && vault.bodyVersion(id) == version) {
                bodyVersion = version
                return result
            }
        }
    }

    override fun onSecureBodyChange(text: String) {
        if (securePanel !is SecurePanelState.Revealed) return
        securePanel = SecurePanelState.Revealed(text)
        secureBodyPending = text
        val since = secureEditingSince ?: clock.nowMillis().also { secureEditingSince = it }
        saveSecureBodyLater(quietTime(since))
    }

    override fun onLock() {
        lockRevealed()
        viewModelScope.launch { vault.lock(VaultLockCause.Manual) }
    }

    override fun onSecureUnavailableAction() {
        val cause = (securePanel as? SecurePanelState.Unavailable)?.cause ?: return
        effectChannel.send(
            when (cause) {
                UnavailableCause.NoScreenLock -> EditorEffect.OpenSecuritySettings
                UnavailableCause.GitVaultNotSetUp -> EditorEffect.OpenSettings(SettingsSyncGitRoute)
                UnavailableCause.ICloudVaultNotLinked -> EditorEffect.OpenSettings(SettingsSyncICloudRoute)
                UnavailableCause.VaultKeyMissing -> EditorEffect.OpenSettings(SettingsSecureRoute)
            },
        )
    }

    override fun onMenuOpened() = lockRevealed()

    override fun onLeftScreen() = lockRevealed()

    /** Re-locks a revealed body: a pending edit is saved, then the plaintext leaves composition. */
    private fun lockRevealed() {
        if (securePanel !is SecurePanelState.Revealed) return
        viewModelScope.launch { saveSecureBody() }
        securePanel = SecurePanelState.Locked()
    }

    private fun wipeSecureBody() {
        if (securePanel is SecurePanelState.Revealed) securePanel = SecurePanelState.Locked()
    }

    // endregion

    // region Actions

    override fun onCopy() {
        lockRevealed()
        viewModelScope.launch {
            commit()
            when (val result = operations.copy(id)) {
                is CopyResult.Copied -> {
                    effectChannel.send(EditorEffect.Haptic(SnippetsHaptic.CopySucceeded))
                    if (!result.wasSecure) {
                        showCopiedCheck()
                        if (!clipboard.showsSystemCopyConfirmation) snackbar(uiText(R.string.snackbar_copied, result.name))
                    }
                }
                is CopyResult.NothingToCopy -> {
                    snackbar(uiText(R.string.snackbar_nothing_to_copy, result.name))
                    effectChannel.send(EditorEffect.Haptic(SnippetsHaptic.Rejected))
                }
                CopyResult.Cancelled -> Unit
                CopyResult.Missing -> showDialog(errorDialog(R.string.error_title_copy, uiText(R.string.error_snippet_missing)))
                CopyResult.ClipboardUnreadable -> showDialog(errorDialog(R.string.error_title_copy, uiText(R.string.error_clipboard_unreadable)))
                is CopyResult.Failed -> showVaultFailure(R.string.error_title_copy, result.error)
            }
        }
    }

    override fun onShareText() {
        viewModelScope.launch {
            commit()
            when (val result = operations.textToShare(id)) {
                is InsertResult.Text -> effectChannel.send(EditorEffect.Share(result.text, displayName()))
                is InsertResult.NothingToInsert -> snackbar(uiText(R.string.snackbar_nothing_to_copy, result.name))
                InsertResult.ClipboardUnreadable ->
                    showDialog(errorDialog(R.string.error_title_share, uiText(R.string.error_clipboard_unreadable)))
                InsertResult.Cancelled, InsertResult.Missing, is InsertResult.Failed -> Unit
            }
        }
    }

    override fun onShareLink() {
        viewModelScope.launch {
            commit()
            when (val link = library.shareLink(id)) {
                is Outcome.Success -> effectChannel.send(EditorEffect.Share(link.value, displayName()))
                is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_share, libraryErrorText(link.error)))
            }
        }
    }

    override fun onCopyShareLink() {
        viewModelScope.launch {
            commit()
            when (val result = operations.copyShareLink(id)) {
                is Outcome.Success -> if (!clipboard.showsSystemCopyConfirmation) snackbar(uiText(R.string.snackbar_copied_share_link))
                is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_copy_link, libraryErrorText(result.error)))
            }
        }
    }

    override fun onDuplicate() {
        viewModelScope.launch {
            commit()
            when (val copy = library.duplicate(id)) {
                is Outcome.Success -> effectChannel.send(EditorEffect.OpenEditor(copy.value.toString()))
                is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_update, libraryErrorText(copy.error)))
            }
        }
    }

    override fun onDelete() {
        lockRevealed()
        if (isSecure) {
            showDialog(AppDialog.DeleteSecure(id.toString(), displayName()))
        } else {
            viewModelScope.launch { delete() }
        }
    }

    private suspend fun delete() {
        commit()
        when (val result = operations.delete(id)) {
            is Outcome.Success -> {
                val deletion = result.value
                effectChannel.send(EditorEffect.Haptic(SnippetsHaptic.Deleted))
                snackbar(
                    if (deletion.wasSecure) uiText(R.string.snackbar_secure_deleted) else uiText(R.string.snackbar_deleted, deletion.name),
                    undo = deletion.undo,
                )
                effectChannel.send(EditorEffect.Close(EditorCloseReason.Deleted))
            }
            is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_delete, libraryErrorText(result.error)))
        }
    }

    override fun onSecureChange(secure: Boolean) {
        if (secure == isSecure || state.value.isConverting) return
        effectChannel.send(EditorEffect.HideKeyboard)
        if (!secure) {
            lockRevealed()
            showDialog(AppDialog.MakeOrdinary(id.toString(), plainTextLibrary = isPlainTextLibrary()))
            return
        }
        viewModelScope.launch {
            convert(madeSecure = true) {
                commit()
                operations.makeSecure(id)
            }
        }
    }

    private suspend fun convert(madeSecure: Boolean, move: suspend () -> ConversionResult) {
        state.update { it.copy(isConverting = true) }
        val result = try {
            move()
        } finally {
            state.update { it.copy(isConverting = false) }
        }
        when (result) {
            ConversionResult.Done -> snackbar(uiText(if (madeSecure) R.string.snackbar_made_secure else R.string.snackbar_made_ordinary))
            ConversionResult.Cancelled -> Unit
            is ConversionResult.SetupFailed -> showVaultFailure(R.string.error_title_secure_setup, result.error)
            is ConversionResult.Failed -> showVaultFailure(
                if (madeSecure) R.string.error_title_make_secure else R.string.error_title_make_ordinary,
                result.error,
            )
        }
    }

    override fun onDismissDialog() = state.update { it.copy(dialog = null) }

    override fun onConfirmDialog(dialog: AppDialog) {
        onDismissDialog()
        when (dialog) {
            is AppDialog.DeleteSecure -> viewModelScope.launch { delete() }
            is AppDialog.MakeOrdinary -> viewModelScope.launch { convert(madeSecure = false) { operations.makeOrdinary(id) } }
            AppDialog.ScreenLockRequired -> effectChannel.send(EditorEffect.OpenSecuritySettings)
            is AppDialog.Error -> dialog.recovery?.let { effectChannel.send(EditorEffect.OpenSettings(it.pane)) }
            AppDialog.ClipboardEmpty, is AppDialog.StartSync, is AppDialog.SyncOptInPrompt, is AppDialog.StartEmpty -> Unit
        }
    }

    // endregion

    // region State

    /** Recomputes everything derived from the fields and the library. Runs on every keystroke, so it is cheap. */
    private fun publish() {
        val snapshot = library.snapshot.value
        val saveError = librarySaveError ?: secureSaveError
            ?: library.saveProblem.value?.let { problem -> uiText(R.string.editor_save_error, saveProblemText(problem)) }
        val entry = snapshot.entry(id)
        if (entry == null) {
            state.update { it.copy(saveError = saveError) }
            return
        }
        val content = if (isSecure) "" else body
        val draft = KeywordDraft(
            entryId = id,
            keyword = keyword.text,
            name = name,
            contentFirstLine = Snippet(name = "", keyword = "", content = content).contentFirstLine,
            isEnabled = enabled,
        )
        adviceRequests.value = AdviceRequest(draft, snapshot)
        val placeholders = if (isSecure) emptyList() else resolver.placeholderRanges(body)
        val libraryTags = snapshot.tags.map { TagUi(it.name, it.key) }
        state.update {
            it.copy(
                status = EditorStatus.Ready,
                title = EditorInput.title(name, body, isSecure),
                isSecure = isSecure,
                namePlaceholder = EditorInput.namePlaceholder(body, isSecure),
                bodyPlaceholders = placeholders.map { range -> TextHighlight(range.start, range.end) },
                preview = if (placeholders.isEmpty()) null else resolver.preview(body, clipboardStandIn),
                tags = tags.map { tag -> TagUi(tag, SnippetTagging.filterKey(tag)) },
                tagCompletions = EditorInput.tagCompletions(tagInput, libraryTags, tags),
                isEnabled = enabled,
                isPinned = pinned,
                savedAt = if (isSecure) null else savedText(entry.snippet.updatedAt),
                saveError = saveError,
            )
        }
    }

    /** The keyword's message, suggestions and neighbours. A newer request replaces one that is waiting. */
    private suspend fun advise(request: AdviceRequest) {
        val draft = request.draft
        val snapshot = request.snapshot
        val (message, suggestions, existing) = withContext(adviceDispatcher) {
            Triple(
                EditorInput.keywordMessage(advisor.advice(draft, snapshot)),
                if (draft.keyword.isEmpty()) advisor.suggestions(draft, snapshot) else emptyList(),
                advisor.existingMatches(draft.keyword, id, snapshot),
            )
        }
        state.update { it.copy(keywordMessage = message, keywordSuggestions = suggestions, existingKeywords = existing) }
    }

    private fun savedText(appleSeconds: Double): UiText =
        uiText(R.string.editor_footer_saved, time.mediumDate(appleSeconds), time.shortTime(appleSeconds))

    private fun displayName(): String = library.snapshot.value.entry(id)?.displayName ?: Snippet(name = name, keyword = "", content = "").displayName

    private fun showCopiedCheck() {
        copiedJob?.cancel()
        state.update { it.copy(showsCopiedCheck = true) }
        copiedJob = viewModelScope.launch {
            delay(Motion.COPIED_HOLD.toLong())
            state.update { it.copy(showsCopiedCheck = false) }
        }
    }

    private fun snackbar(message: UiText, undo: UndoToken? = null) =
        effectChannel.send(EditorEffect.ShowSnackbar(SnackbarRequest(message, action = undo?.let(SnackbarAction::Undo))))

    private fun showVaultFailure(title: Int, error: VaultError) {
        effectChannel.send(EditorEffect.Haptic(SnippetsHaptic.Rejected))
        when (val feedback = vaultFailureFeedback(title, error)) {
            is Feedback.Dialog -> showDialog(feedback.dialog)
            is Feedback.Snackbar -> snackbar(feedback.message)
        }
    }

    private fun showDialog(dialog: AppDialog) {
        lockRevealed()
        state.update { it.copy(dialog = dialog) }
    }

    // endregion

    companion object {
        /** Text fields are written after this much quiet (§6.7). */
        const val SAVE_DEBOUNCE_MILLIS = 300L

        /** And at the latest this long after the first unsaved keystroke. */
        const val SAVE_AT_LEAST_EVERY_MILLIS = 2_000L

        /** A refused edit is offered again after this. */
        const val RETRY_MILLIS = 2_000L

        /** How often a secure body is offered in one session, [RETRY_MILLIS] apart. */
        private const val BODY_ATTEMPTS = 30

        /** How long secure text that is not saved stays in memory after a lock: see the class. */
        const val LOCKED_TEXT_MILLIS = VaultSession.MAXIMUM_WINDOW_MILLIS

        /** How often the last save of a closed editor is tried. */
        private const val FINAL_ATTEMPTS = 5

        /** As long as a snackbar that says the same without an action. */
        const val READING_MILLIS = SnackbarTiming.WITHOUT_ACTION_MILLIS

        fun factory(container: AppContainer, id: UUID, clipboardStandIn: String): ViewModelProvider.Factory = viewModelFactory {
            initializer {
                EditorViewModel(
                    id = id,
                    library = container.library,
                    vault = container.vault,
                    resolver = container.resolver,
                    advisor = container.keywordAdvisor,
                    operations = container.operations,
                    clipboard = container.clipboard,
                    time = container.timeFormatter,
                    captureRisk = container.screenCapture.risk,
                    appScope = container.appScope,
                    notices = container.editorNotices,
                    pendingEdits = container.pendingEdits,
                    clock = container.clock,
                    adviceDispatcher = container.dispatchers.default,
                    clipboardStandIn = clipboardStandIn,
                    isPlainTextLibrary = {
                        val status = container.sync.status.value
                        status.isEnabled && (status.provider as? SyncProvider.Git)?.isPlainText == true
                    },
                )
            }
        }
    }
}
