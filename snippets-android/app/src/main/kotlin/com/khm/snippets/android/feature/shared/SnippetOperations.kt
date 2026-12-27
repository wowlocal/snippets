package com.khm.snippets.android.feature.shared

import com.khm.snippets.android.data.BodyPurpose
import com.khm.snippets.android.data.Deletion
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.LibrarySnapshot
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetResolver
import com.khm.snippets.android.data.UndoToken
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.core.diagnostics.DiagnosticDeliveryOutcome
import com.khm.snippets.core.diagnostics.DiagnosticEvent
import com.khm.snippets.core.diagnostics.DiagnosticKeyword
import com.khm.snippets.core.diagnostics.DiagnosticSnippetKind
import com.khm.snippets.core.diagnostics.DiagnosticVaultAction
import com.khm.snippets.core.diagnostics.Diagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.UUID

/** How a copy ended (screens-library-editor.md §2.3). */
sealed interface CopyResult {
    data class Copied(val name: String, val wasSecure: Boolean) : CopyResult

    /** The resolved text is empty: nothing was written. */
    data class NothingToCopy(val name: String) : CopyResult

    /** The authentication prompt was dismissed: silent. */
    data object Cancelled : CopyResult

    /** The entry no longer exists. */
    data object Missing : CopyResult

    /** `{clipboard}` could not be filled: Android did not let the app read. Nothing was written. */
    data object ClipboardUnreadable : CopyResult
    data class Failed(val error: VaultError) : CopyResult
}

/** How taking the text of an entry for another app ended (screens-system.md §1.3), also for `Share Text`. */
sealed interface InsertResult {
    /** @param text The resolved text. For a secure entry it must reach nothing but the caller's result. */
    class Text(val text: String, val wasSecure: Boolean) : InsertResult {
        override fun toString(): String = "Text(<hidden>)"
    }

    data class NothingToInsert(val name: String) : InsertResult

    /** The authentication prompt was dismissed: silent. */
    data object Cancelled : InsertResult
    data object Missing : InsertResult

    /** `{clipboard}` could not be filled: Android did not let the app read. */
    data object ClipboardUnreadable : InsertResult
    data class Failed(val error: VaultError) : InsertResult
}

/** How making a snippet secure or ordinary ended (screens-secure.md §4). */
sealed interface ConversionResult {
    data object Done : ConversionResult

    /** A prompt or the recovery-key screen was cancelled: nothing changed, nothing is shown. */
    data object Cancelled : ConversionResult

    /** The vault could not be prepared (`Couldn’t Set Up Secure Snippets`). */
    data class SetupFailed(val error: VaultError) : ConversionResult

    /** The move itself failed (`Couldn’t Make Snippet Secure` / `… Ordinary`). */
    data class Failed(val error: VaultError) : ConversionResult
}

/**
 * The entry actions the library and the editor share: copy, delete with undo, share link and the
 * secure conversion. Application-scoped, so an undo still works after the screen that offered
 * it has gone.
 *
 * @param awaitWindowFocus Waits, for a limited time, until Android lets the app read the clipboard;
 *   false when that did not happen. Right after a system prompt the focus is not back yet.
 */
class SnippetOperations(
    private val library: LibraryRepository,
    private val vault: SecureVault,
    private val resolver: SnippetResolver,
    private val clipboard: ClipboardService,
    private val recoveryKeys: RecoveryKeyPresenter,
    private val appScope: CoroutineScope,
    private val diagnostics: Diagnostics = Diagnostics.None,
    private val awaitWindowFocus: suspend () -> Boolean = { true },
) {
    /** The ids removed here last, and whether each was gone from the library since. */
    private val locallyRemoved = LinkedHashMap<UUID, Boolean>()

    init {
        // An id can go away a second time, and then it may be another device's doing.
        appScope.launch { library.snapshot.collect(::forgetWhatIsBack) }
    }

    /**
     * Copies an entry. Placeholders are resolved now; `{clipboard}` reads the clipboard at this
     * moment and only when the text uses it. A secure entry authenticates every time and its
     * clip is marked sensitive and cleared after 60 seconds.
     */
    suspend fun copy(id: UUID): CopyResult {
        val entry = library.snapshot.value.entry(id)
        val result = if (entry == null) CopyResult.Missing else copy(entry)
        val outcome = when (result) {
            is CopyResult.Copied -> DiagnosticDeliveryOutcome.COPIED
            is CopyResult.NothingToCopy -> DiagnosticDeliveryOutcome.EMPTY
            CopyResult.Cancelled -> DiagnosticDeliveryOutcome.CANCELLED
            CopyResult.Missing -> DiagnosticDeliveryOutcome.MISSING
            CopyResult.ClipboardUnreadable, is CopyResult.Failed -> DiagnosticDeliveryOutcome.FAILED
        }
        val kind = if (entry?.isSecure == true) DiagnosticSnippetKind.SECURE else DiagnosticSnippetKind.ORDINARY
        diagnostics.record(DiagnosticEvent.SnippetCopy(outcome, kind, entry?.takeIf { it.isSecure }?.let { DiagnosticKeyword(it.keyword) }))
        return result
    }

    private suspend fun copy(entry: LibraryEntry): CopyResult {
        val id = entry.id
        val name = entry.displayName
        if (!entry.isSecure) {
            val text = resolved(entry.snippet.content) ?: return CopyResult.ClipboardUnreadable
            if (text.isEmpty()) return CopyResult.NothingToCopy(name)
            clipboard.copyOrdinary(text)
            return CopyResult.Copied(name, wasSecure = false)
        }
        val result = vault.withBodyOnce(id, BodyPurpose.Copy) { body ->
            val text = resolved(body)
            when {
                text == null -> CopyResult.ClipboardUnreadable
                text.isEmpty() -> CopyResult.NothingToCopy(name)
                else -> {
                    clipboard.copySecure(name, text)
                    CopyResult.Copied(name, wasSecure = true)
                }
            }
        }
        return when (result) {
            is VaultResult.Success -> result.value
            VaultResult.Cancelled -> CopyResult.Cancelled
            is VaultResult.Failure -> if (result.error == VaultError.SnippetMissing) CopyResult.Missing else CopyResult.Failed(result.error)
        }
    }

    /**
     * The text of an entry for the app that asked for it (`Insert Snippet` with an editable
     * selection). A secure entry authenticates every time (`Insert “…”`), and its text goes to
     * the caller directly: it never touches the clipboard.
     *
     * @param onSecureText Called right after the owner approved, before the body is resolved: the
     *   moment from which the window must not be captured.
     */
    suspend fun textToInsert(id: UUID, onSecureText: () -> Unit): InsertResult {
        val entry = library.snapshot.value.entry(id) ?: return InsertResult.Missing
        if (!entry.isSecure) return asInsertion(entry, resolved(entry.snippet.content))
        val result = vault.withBodyOnce(id, BodyPurpose.Insert) { body ->
            onSecureText()
            resolved(body)
        }
        return when (result) {
            is VaultResult.Success -> asInsertion(entry, result.value)
            VaultResult.Cancelled -> InsertResult.Cancelled
            is VaultResult.Failure -> if (result.error == VaultError.SnippetMissing) InsertResult.Missing else InsertResult.Failed(result.error)
        }
    }

    /** The text of an ordinary entry for `Share Text`. A secure one counts as missing: it is never shared. */
    suspend fun textToShare(id: UUID): InsertResult {
        val entry = library.snapshot.value.entry(id)?.takeIf { !it.isSecure } ?: return InsertResult.Missing
        return asInsertion(entry, resolved(entry.snippet.content))
    }

    private fun asInsertion(entry: LibraryEntry, text: String?): InsertResult = when {
        text == null -> InsertResult.ClipboardUnreadable
        text.isEmpty() -> InsertResult.NothingToInsert(entry.displayName)
        else -> InsertResult.Text(text, wasSecure = entry.isSecure)
    }

    /** Puts the `snippets://share` link of an ordinary entry on the clipboard. */
    suspend fun copyShareLink(id: UUID): Outcome<Unit, LibraryError> = when (val link = library.shareLink(id)) {
        is Outcome.Success -> {
            clipboard.copyOrdinary(link.value)
            Outcome.Success(Unit)
        }
        is Outcome.Failure -> link
    }

    suspend fun delete(id: UUID): Outcome<Deletion, LibraryError> {
        // Marked first: observers see the entry vanish before this call returns.
        markRemovedLocally(id)
        return library.delete(id).also { if (it is Outcome.Failure) unmarkRemovedLocally(id) else markGone(id) }
    }

    /** Restores a deleted entry; safe to call from a snackbar action after its screen has gone. */
    fun undoDelete(token: UndoToken) {
        unmarkRemovedLocally(token.id)
        appScope.launch { library.restore(token) }
    }

    suspend fun discardBlankDraft(id: UUID): Boolean {
        markRemovedLocally(id)
        return library.discardBlankDraft(id).also { discarded -> if (discarded) markGone(id) else unmarkRemovedLocally(id) }
    }

    /**
     * True when this device removed [id] (delete, blank-draft discard) and it has not come back
     * since, through sync or an undo. An entry that disappears otherwise was deleted on another
     * device.
     */
    fun wasRemovedLocally(id: UUID): Boolean = synchronized(locallyRemoved) {
        forgetWhatIsBack(library.snapshot.value)
        id in locallyRemoved
    }

    /** Ordinary to secure: prepare a vault if there is none, show its recovery key, then move. */
    suspend fun makeSecure(id: UUID): ConversionResult {
        library.flush()
        when (val setup = vault.prepareVaultSetup()) {
            VaultResult.Cancelled -> return ConversionResult.Cancelled
            is VaultResult.Failure -> return ConversionResult.SetupFailed(setup.error)
            is VaultResult.Success -> {
                val pending = setup.value
                if (pending != null) {
                    if (!recoveryKeys.present(pending, RecoveryKeyMode.Setup)) {
                        vault.discard(pending)
                        return ConversionResult.Cancelled
                    }
                    when (val commit = vault.commitVaultSetup(pending)) {
                        is VaultResult.Failure -> return ConversionResult.SetupFailed(commit.error)
                        VaultResult.Cancelled -> return ConversionResult.Cancelled
                        is VaultResult.Success -> diagnostics.record(DiagnosticEvent.VaultAction(DiagnosticVaultAction.CREATED))
                    }
                }
            }
        }
        return vault.makeSecure(id).toConversion()
    }

    /** Secure to ordinary, after the user confirmed `Make This Snippet Ordinary?`. */
    suspend fun makeOrdinary(id: UUID): ConversionResult = vault.makeOrdinary(id).toConversion()

    /**
     * The text to hand over, or null when it needs the clipboard and Android did not answer. An
     * empty clipboard gives an empty value, as on iOS, but an unanswered read looks the same: it
     * counts as empty only when a window of the app has the focus.
     */
    private suspend fun resolved(template: String): String? {
        if (!resolver.usesClipboard(template)) return resolver.resolve(template, null)
        clipboard.readText()?.let { return resolver.resolve(template, it) }
        val isAnswer = awaitWindowFocus()
        val text = clipboard.readText()
        return if (text == null && !isAnswer) null else resolver.resolve(template, text)
    }

    private fun markRemovedLocally(id: UUID) = synchronized(locallyRemoved) {
        locallyRemoved.remove(id)
        locallyRemoved[id] = false
        if (locallyRemoved.size > REMEMBERED_REMOVALS) locallyRemoved.remove(locallyRemoved.keys.first())
    }

    private fun unmarkRemovedLocally(id: UUID) = synchronized(locallyRemoved) { locallyRemoved.remove(id) }

    /** The removal is done, also when sync was quicker to bring the id back than anybody could look. */
    private fun markGone(id: UUID) = synchronized(locallyRemoved) { if (id in locallyRemoved) locallyRemoved[id] = true }

    private fun forgetWhatIsBack(snapshot: LibrarySnapshot): Unit = synchronized(locallyRemoved) {
        if (snapshot.availability != LibraryAvailability.Ready || locallyRemoved.isEmpty()) return
        locallyRemoved.entries.removeAll { (id, wasGone) -> wasGone && snapshot.entry(id) != null }
        for (mark in locallyRemoved.entries) if (snapshot.entry(mark.key) == null) mark.setValue(true)
    }

    private fun VaultResult<Unit>.toConversion(): ConversionResult = when (this) {
        is VaultResult.Success -> ConversionResult.Done
        VaultResult.Cancelled -> ConversionResult.Cancelled
        is VaultResult.Failure -> ConversionResult.Failed(error)
    }

    private companion object {
        const val REMEMBERED_REMOVALS = 16
    }
}
