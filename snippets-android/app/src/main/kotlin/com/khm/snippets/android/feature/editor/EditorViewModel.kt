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
import com.khm.snippets.android.R
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.KeywordAdvisor
import com.khm.snippets.android.data.KeywordDraft
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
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
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

/**
 * EDIT (screens-library-editor.md §6, screens-secure.md §3, §4): one entry, saved as it is
 * typed. There is no Save and no discard dialog.
 *
 * Text fields are snapshot state ([name], [body], [keyword], [tagInput]); every change is
 * queued as a field-level [SnippetEdit] and written after [SAVE_DEBOUNCE_MILLIS] of quiet, or
 * after [SAVE_AT_LEAST_EVERY_MILLIS] of typing without a pause, at once for tags and switches,
 * and on blur, stop and leave.
 *
 * A change from another device goes into every field without unsaved typing, also the one the user
 * is in, as on iOS (`refreshOrdinaryEditorInPlace`). Unsaved typing is saved together with what it
 * was typed over ([UnsavedText.agreed], [UnsavedText.bodyVersion]), so the library keeps the other
 * device's text beside it.
 *
 * The revealed secure body lives in [securePanel] only: never in saved state, wiped on lock.
 *
 * What is not saved yet, and how it gets there, is [UnsavedText]'s, which outlives this screen.
 *
 * @param clipboardStandIn Shown for `{clipboard}` in the placeholder preview.
 * @param unsavedTexts Shared by all editors: see [UnsavedText].
 * @param notices Keeps what the editor's banners say until somebody has had the time to read it.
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
    private val clipboardStandIn: String,
    private val isPlainTextLibrary: () -> Boolean,
    private val notices: EditorNotices,
    unsavedTexts: UnsavedTexts,
    private val clock: MonotonicClock = MonotonicClock.System,
    private val adviceDispatcher: CoroutineDispatcher = Dispatchers.Main.immediate,
) : ViewModel(), EditorActions, EditorDraft {
    private val state = MutableStateFlow(EditorUiState())
    private val effectChannel = EffectChannel<EditorEffect>()

    private class AdviceRequest(val draft: KeywordDraft, val snapshot: LibrarySnapshot)

    private val adviceRequests = MutableStateFlow<AdviceRequest?>(null)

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

    private var secureSaveJob: Job? = null
    private var copiedJob: Job? = null
    private var isVisible = false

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

    private val unsavedEditor = object : UnsavedText.Editor {
        override fun onEditSaved(entry: LibraryEntry) = applyRemote(entry)

        override fun onSaveEnded() {
            publish()
            lockIfReplaced()
            closeIfGone()
        }

        override fun onLocking() {
            if (securePanel !is SecurePanelState.Revealed) return
            isLockAnnounced = true
            securePanel = SecurePanelState.Locked()
        }

        override fun onShownElsewhere() = wipeSecureBody()

        override fun onNotice(notice: EditorNotice) = showNotices(listOf(notice))
    }
    private val unsaved = unsavedTexts.open(id, unsavedEditor)

    init {
        showNotices(notices.adopt(id))
        onSnapshot(library.snapshot.value)
        viewModelScope.launch { library.snapshot.collect(::onSnapshot) }
        viewModelScope.launch { adviceRequests.filterNotNull().collectLatest(::advise) }
        viewModelScope.launch { vault.state.collect(::onVaultState) }
        viewModelScope.launch { captureRisk.collect(::onCaptureRisk) }
        viewModelScope.launch { library.saveProblem.collect { publish() } }
    }

    // region Fields

    override fun onNameChange(value: TextFieldValue, textVersion: Int) {
        val older = replacedNames.under(textVersion, value.text)
        // Only the cursor moved, in a text that is not there any more.
        if (value.text == older) return
        val edited = EditorInput.nameEdit(older ?: name, value)
        val isEdit = edited.text != name
        nameField = edited
        if (!isEdit) return
        if (older != null) unsaved.agreed = unsaved.agreed.copy(name = older)
        replacedNames.clear()
        queue(SnippetEdit(name = edited.text))
    }

    override fun onBodyChange(value: TextFieldValue, textVersion: Int) {
        // On its way into the vault: text typed now would be left behind in the clear.
        if (isSecure || state.value.isConverting) return
        val older = replacedBodies.under(textVersion, value.text)
        if (value.text == older) return
        val isEdit = value.text != body
        bodyField = value
        if (!isEdit) return
        if (older != null) unsaved.agreed = unsaved.agreed.copy(content = older)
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
                if (older != null) unsaved.agreed = unsaved.agreed.copy(keyword = older)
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
            viewModelScope.launch { unsaved.saveBody() }
            return
        }
        // Blur writes at once.
        saveJob?.cancel()
        viewModelScope.launch { unsaved.saveEdit() }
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
        unsaved.pending = unsaved.pending.mergedWith(edit)
        val since = unsaved.editingSince ?: clock.nowMillis().also { unsaved.editingSince = it }
        val delayMillis = if (immediate) 0 else quietTime(since)
        saveJob?.cancel()
        saveJob = viewModelScope.launch {
            if (delayMillis > 0) delay(delayMillis)
            unsaved.saveEdit()
        }
        publish()
    }

    /** How long to wait for a pause. Somebody who never pauses is saved all the same. */
    private fun quietTime(since: Long): Long =
        minOf(SAVE_DEBOUNCE_MILLIS, since + SAVE_AT_LEAST_EVERY_MILLIS - clock.nowMillis()).coerceAtLeast(0)

    /** What a banner says from now on. Until somebody has had the time to read it there, [notices] keeps it. */
    private fun showNotices(new: List<EditorNotice>) {
        if (new.any { it is EditorNotice.KeptAsOrdinary }) state.update { it.copy(isKeptAsOrdinary = true) }
        unreadNotices += new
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
            unreadNotices.forEach { notices.seen(it, id) }
            unreadNotices.clear()
        }
    }

    private fun saveSecureBodyLater(delayMillis: Long) {
        secureSaveJob?.cancel()
        secureSaveJob = viewModelScope.launch {
            delay(delayMillis)
            unsaved.saveBody()
        }
    }

    override fun onStop() {
        saveJob?.cancel()
        viewModelScope.launch { unsaved.save() }
    }

    override fun onCleared() {
        isVisible = false
        wipeSecureBody()
        if (unreadNotices.isNotEmpty()) notices.release(id)
        saveJob?.cancel()
        // The tag field may be gone before it could report the loss of focus that commits its text.
        if (tagInput.isNotBlank() && state.value.status != EditorStatus.Gone) {
            tags = EditorInput.withTags(tags, listOf(tagInput))
            unsaved.pending = unsaved.pending.mergedWith(SnippetEdit(tags = tags))
        }
        tagInput = ""
        // The store decides what blank means and only ever takes back its own draft.
        unsaved.leave(unsavedEditor, isBlank = isBlank())
    }

    private fun isBlank(): Boolean = !isSecure && name.isEmpty() && keyword.text.isEmpty() && body.isEmpty() && tags.isEmpty()

    // endregion

    // region Store and vault

    /** After a save: an entry that is still gone, with nothing left that could bring it back, stays gone. */
    private fun closeIfGone() {
        val snapshot = library.snapshot.value
        if (snapshot.entry(id) == null && unsaved.isEmpty) onSnapshot(snapshot)
    }

    private fun onSnapshot(snapshot: LibrarySnapshot) {
        val entry = snapshot.entry(id)
        if (entry == null) {
            if (snapshot.availability != LibraryAvailability.Ready || state.value.status == EditorStatus.Gone) return
            val isRemovedHere = operations.wasRemovedLocally(id)
            if (!unsaved.isEmpty && !isRemovedHere) {
                // Deleted on another device: the typing brings it back, if not now then when it is
                // offered again.
                viewModelScope.launch { unsaved.save() }
                return
            }
            unsaved.forget()
            wipeSecureBody()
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
        // With what an earlier editor could not save yet.
        val snippet = unsaved.over(entry)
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
        val snippet = unsaved.over(entry)
        tags = snippet.tags
        enabled = snippet.isEnabled
        pinned = snippet.isPinned
        if (entry.isSecure != isSecure) {
            // Made secure or ordinary: the editor rebinds to the other kind of body.
            isSecure = entry.isSecure
            wipeSecureBody()
            securePanel = SecurePanelState.Locked()
        }
        showTexts(snippet.name, if (unsaved.unsavedEdit.keyword == null) snippet.normalizedKeyword else keyword.text, if (isSecure) "" else snippet.content)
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
        if (unsaved.isSavingBody || securePanel !is SecurePanelState.Revealed) return
        if (vault.bodyVersion(id) != unsaved.bodyVersion) lockRevealed()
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
                viewModelScope.launch { unsaved.saveBody() }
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
                    val vaultState = vault.state.value
                    when {
                        risk != CaptureRisk.None -> securePanel = SecurePanelState.Protected(causeOf(risk))
                        // It may have locked again since the owner answered.
                        vaultState !is VaultState.Unlocked ->
                            securePanel = SecurePanelState.Locked(reasonOf((vaultState as? VaultState.Locked)?.lastLock))
                        !unsaved.isShownIn(unsavedEditor) -> securePanel = SecurePanelState.Locked()
                        else -> {
                            securePanel = SecurePanelState.Revealed(result.value)
                            effectChannel.send(EditorEffect.FocusSecureBody)
                        }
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
        unsaved.onRevealing(unsavedEditor)
        unsaved.saveBody()
        if (unsaved.shownBody != null) {
            // Not [SecureVault.reveal]: the entry may be gone, and this brings it back.
            when (val opened = vault.unlock(displayName())) {
                is VaultResult.Success -> unsaved.saveBody()
                VaultResult.Cancelled -> return VaultResult.Cancelled
                is VaultResult.Failure -> return opened
            }
        }
        return unsaved.shownBody?.let { VaultResult.Success(it) } ?: revealKnownVersion()
    }

    /** Reveals until the version of what came back is certain: sync may replace it during the prompt. */
    private suspend fun revealKnownVersion(): VaultResult<String> {
        while (true) {
            val version = vault.bodyVersion(id)
            val result = vault.reveal(id)
            if (result !is VaultResult.Success) return result
            if (version != null && vault.bodyVersion(id) == version) {
                unsaved.onRevealed(version)
                return result
            }
        }
    }

    override fun onSecureBodyChange(text: String) {
        if (securePanel !is SecurePanelState.Revealed) return
        securePanel = SecurePanelState.Revealed(text)
        unsaved.typeBody(text)
        val since = unsaved.bodyEditingSince ?: clock.nowMillis().also { unsaved.bodyEditingSince = it }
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
        viewModelScope.launch { unsaved.saveBody() }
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
            unsaved.saveEdit()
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
            unsaved.saveEdit()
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
            unsaved.saveEdit()
            when (val link = library.shareLink(id)) {
                is Outcome.Success -> effectChannel.send(EditorEffect.Share(link.value, displayName()))
                is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_share, libraryErrorText(link.error)))
            }
        }
    }

    override fun onCopyShareLink() {
        viewModelScope.launch {
            unsaved.saveEdit()
            when (val result = operations.copyShareLink(id)) {
                is Outcome.Success -> if (!clipboard.showsSystemCopyConfirmation) snackbar(uiText(R.string.snackbar_copied_share_link))
                is Outcome.Failure -> showDialog(errorDialog(R.string.error_title_copy_link, libraryErrorText(result.error)))
            }
        }
    }

    override fun onDuplicate() {
        viewModelScope.launch {
            unsaved.saveEdit()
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
        unsaved.saveEdit()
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
                unsaved.saveEdit()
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
        val saveError = unsaved.saveError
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
                savedAt = if (isSecure || isBlank()) null else savedText(entry.snippet.updatedAt),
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
        uiText(R.string.editor_footer_saved, time.shortDate(appleSeconds), time.shortTime(appleSeconds))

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

        const val RETRY_MILLIS = UnsavedText.RETRY_MILLIS
        const val LOCKED_TEXT_MILLIS = UnsavedText.LOCKED_TEXT_MILLIS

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
                    notices = container.editorNotices,
                    unsavedTexts = container.unsavedTexts,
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
