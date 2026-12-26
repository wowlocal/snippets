package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.LibraryEntry
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.fake.FakeAppSettings
import com.khm.snippets.android.feature.editor.EditorNotices
import com.khm.snippets.android.feature.editor.UnsavedText
import com.khm.snippets.android.feature.editor.UnsavedTexts
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.PlatformInfo
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.realLibraryTest
import com.khm.snippets.android.testing.resolver
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.store.ChangeOrigin
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Ignore
import org.junit.Test
import java.util.UUID

/** Text typed for a snippet that was secured elsewhere, with the vault locked and its file refusing: over the real store and vault. */
class OrdinaryCopyReviewTest {
    private object NoEditor : UnsavedText.Editor {
        override fun onEditSaved(entry: LibraryEntry) = Unit
        override fun onSaveEnded() = Unit
        override fun onLocking() = Unit
        override fun onNotice(notice: EditorNotice) = Unit
    }

    /** The name was changed as well, and only the vault could take that: the edit as a whole is offered again and again. */
    private fun refusedRenameTest(block: suspend (h: RealLibrary, settings: FakeAppSettings, operations: SnippetOperations, offerAgain: suspend () -> Unit) -> Unit) =
        realLibraryTest { h ->
            h.vault.commitVaultSetup(h.vault.prepareVaultSetup().value()!!).value()
            val id = h.library.create(NewSnippet(name = "Mail", content = "seen")).value()
            val clipboard = ClipboardService(FakeClipboard(), h.clock, h.scope, RecordingScheduler(), PlatformInfo(35))
            val operations = SnippetOperations(h.library, h.vault, resolver(), clipboard, RecoveryKeyPresenter(), h.scope)
            val settings = FakeAppSettings()
            val notices = EditorNotices(settings, h.library, h.scope)
            val texts = UnsavedTexts(h.library, h.vault, operations, notices, h.scope, h.clock)
            val text = onMain(h) {
                texts.open(id, NoEditor).also {
                    it.over(h.library.snapshot.value.entry(id)!!)
                    it.pending = SnippetEdit(name = "Renamed", content = "typed")
                }
            }
            h.vault.unlock("Mail").value()
            h.store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { h.secure.promote(id, notifyChange = false) }
            h.library.show()
            h.vault.lock(VaultLockCause.Manual)
            val folder = h.locations.vaultFile.parentFile!!
            folder.setWritable(false)
            try {
                onMain(h) { text.saveEdit() }
                block(h, settings, operations) { onMain(h) { text.saveEdit() } }
            } finally {
                folder.setWritable(true)
            }
        }

    private suspend fun <T> onMain(h: RealLibrary, block: suspend () -> T): T = CompletableDeferred<T>().also { result ->
        h.scope.launch { result.complete(block()) }
    }.await()

    private fun RealLibrary.copies() = store.state.value.ordinary.map { it.content }
    private fun RealLibrary.copyId(): UUID = store.state.value.ordinary.first { it.content == "typed" }.id

    @Ignore("Open: refused fields offer text again that was kept already")
    @Test
    fun aCopyTheUserDeletedDoesNotComeBackInTheClear() = refusedRenameTest { h, _, operations, offerAgain ->
        assertEquals(listOf("typed"), h.copies())
        operations.delete(h.copyId()).value()
        offerAgain()
        assertEquals(emptyList<String>(), h.copies())
    }

    @Ignore("Open: refused fields offer text again that was kept already")
    @Test
    fun aCopyTheUserEditedIsNotFollowedByAnother() = refusedRenameTest { h, _, _, offerAgain ->
        h.library.update(h.copyId(), SnippetEdit(content = "edited")).value()
        offerAgain()
        assertEquals(listOf("edited"), h.copies())
    }

    @Ignore("Open: every new offer raises the notice again")
    @Test
    fun whatTheUserHasReadIsNotToldAgain() = refusedRenameTest { h, settings, _, offerAgain ->
        settings.removeEditorNotice(EditorNotice.KeptAsOrdinary(h.copyId()))
        offerAgain()
        onMain(h) { }
        assertEquals(emptyList<EditorNotice>(), settings.editorNotices.value)
    }
}
