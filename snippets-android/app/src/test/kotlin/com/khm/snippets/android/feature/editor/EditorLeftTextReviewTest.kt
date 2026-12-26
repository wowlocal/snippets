package com.khm.snippets.android.feature.editor

import com.khm.snippets.android.R
import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.onNameChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.core.model.Snippet
import java.util.UUID
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/** Secure text that could not be written, seen by the next editor of the snippet and by the lock. */
class EditorLeftTextReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    private fun TestScope.harness(vaultOf: (SecureVault) -> SecureVault = { it }) =
        EditorHarness(this, vaultOf = vaultOf).also { it.fakes.seed(listOf(secure)) }

    private fun TestScope.revealed(h: EditorHarness): EditorViewModel = h.editor(id(2)).also {
        it.onReveal()
        runCurrent()
    }

    /** "older" could not be written, and its screen has gone. */
    private fun TestScope.leftUnsaved(h: EditorHarness) {
        h.fakes.controls.bodyError = VaultError.WriteFailed
        revealed(h).onSecureBodyChange("older")
        h.store.clear()
        runCurrent()
    }

    private suspend fun TestScope.locked(h: EditorHarness) {
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(5_000)
        h.fakes.controls.bodyError = null
    }

    @Ignore("Open: text of an editor that has gone is saved over what was typed after it")
    @Test
    fun textLeftBehindDoesNotGoOverWhatIsTypedAfterIt() = runTest {
        val h = harness()
        leftUnsaved(h)
        h.fakes.controls.bodyError = null
        val next = revealed(h)
        next.onSecureBodyChange("newer")
        advanceTimeBy(1_000)
        assertEquals("newer", h.secureBody(id(2)))
        advanceTimeBy(5_000)
        assertEquals("nothing is lost", setOf("older", "newer"), h.secureBodies())
        assertEquals("newer", h.secureBody(id(2)))
        assertEquals(SecurePanelState.Revealed("newer"), next.securePanel)
    }

    /** Before the next try, two seconds later. */
    @Test
    fun aLockRightAfterLeavingSavesTheText() = runTest {
        val h = harness()
        leftUnsaved(h)
        h.fakes.controls.bodyError = null
        h.vault.lock(VaultLockCause.LeftApp)
        assertEquals("older", h.secureBody(id(2)))
    }

    @Ignore("Open: only the editor that has gone knows that text waits, was dropped or is an ordinary copy")
    @Test
    fun theNextEditorSaysThatTextWaits() = runTest {
        val h = harness()
        leftUnsaved(h)
        locked(h)
        val next = h.editor(id(2))
        assertEquals(uiText(R.string.editor_secure_edit_waits), next.uiState.value.saveError)
    }

    @Ignore("Open: only the editor that has gone knows that text waits, was dropped or is an ordinary copy")
    @Test
    fun theUserHearsThatTextLeftBehindWasDropped() = runTest {
        val h = harness()
        leftUnsaved(h)
        locked(h)
        val next = h.editor(id(2))
        advanceTimeBy(EditorViewModel.LOCKED_TEXT_MILLIS + 1)
        next.onReveal()
        runCurrent()
        assertEquals("it is gone", SecurePanelState.Revealed("s3cret"), next.securePanel)
        assertTrue("${h.effects}", next.uiState.value.saveError != null || h.effects.any { it is EditorEffect.ShowSnackbar })
    }

    /** The app leaves the foreground while the answer of the prompt is on its way. */
    private class LocksAfterTheOwner(private val vault: SecureVault) : SecureVault by vault {
        var isLeaving = false
        private suspend fun <T> left(result: VaultResult<T>): VaultResult<T> = result.also { if (isLeaving) vault.lock(VaultLockCause.LeftApp) }
        override suspend fun unlock(name: String) = left(vault.unlock(name))
        override suspend fun reveal(id: UUID) = left(vault.reveal(id))
    }

    private fun EditorViewModel.assertNothingIsShownWhileLocked(h: EditorHarness) {
        assertTrue(h.vault.state.value is VaultState.Locked)
        assertFalse("$securePanel", securePanel is SecurePanelState.Revealed)
    }

    @Ignore("Open: onReveal shows the text without looking whether the vault is still open")
    @Test
    fun unsavedTextIsNotShownWhenTheVaultLockedDuringTheReveal() = runTest {
        lateinit var leaving: LocksAfterTheOwner
        val h = harness { vault -> LocksAfterTheOwner(vault).also { leaving = it } }
        h.fakes.controls.bodyError = VaultError.WriteFailed
        val editor = revealed(h)
        editor.onSecureBodyChange("typed here")
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(5_000)
        leaving.isLeaving = true
        editor.onReveal()
        runCurrent()
        editor.assertNothingIsShownWhileLocked(h)
    }

    @Test
    fun theStoredBodyIsNotShownWhenTheVaultLockedDuringTheReveal() = runTest {
        lateinit var leaving: LocksAfterTheOwner
        val h = harness { vault -> LocksAfterTheOwner(vault).also { leaving = it } }
        leaving.isLeaving = true
        revealed(h).assertNothingIsShownWhileLocked(h)
    }

    /** Made ordinary on another device: there is no panel to reveal, and the text must not go into the clear. */
    @Test
    fun textThatWaitsForASnippetMadeOrdinaryElsewhereGoesIntoTheVault() = runTest {
        val h = harness()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        val editor = revealed(h)
        editor.onSecureBodyChange("typed here")
        locked(h)
        h.fakes.store.mutate { secure.remove(id(2))!!.let { ordinary.add(it.shell.copy(content = it.body)) } }
        runCurrent()
        editor.onNameChange("Renamed")
        advanceTimeBy(1_000)
        assertEquals(setOf("s3cret"), h.ordinaryBodies())
        assertEquals("s3cret", editor.body)
        h.vault.unlock("")
        advanceTimeBy(5_000)
        assertEquals(setOf("typed here"), h.secureBodies())
        assertEquals(setOf("s3cret"), h.ordinaryBodies())
        assertEquals("Renamed", h.stored(id(2))?.name)
    }

    @Test
    fun aDeletedSnippetClosesWhenTheTypingWasTakenBack() = runTest {
        val h = harness()
        val editor = revealed(h)
        editor.onSecureBodyChange("s3cret!")
        editor.onSecureBodyChange("s3cret")
        h.fakes.store.mutate { secure.clear() }
        advanceTimeBy(3_000)
        assertEquals(emptySet<String>(), h.secureBodies())
        assertEquals(EditorStatus.Gone, editor.uiState.value.status)
        assertEquals(1, h.effects.count { it is EditorEffect.Close })
    }

    /** As the real library: an edit that changes nothing does not bring a deleted snippet back. */
    private class NothingForNothing(private val library: LibraryRepository) : LibraryRepository by library {
        override suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?) =
            if (base != null && library.snapshot.value.entry(id) == null && edit.content == base.content) {
                Outcome.Failure(LibraryError.NotFound)
            } else {
                library.update(id, edit, base)
            }
    }

    @Test
    fun aDeletedOrdinarySnippetClosesWhenTheTypingWasTakenBack() = runTest {
        val h = EditorHarness(this, libraryOf = ::NothingForNothing).also { it.fakes.seed(listOf(ordinary, secure)) }
        val editor = h.editor(id(1))
        editor.onBodyChange("hello!")
        editor.onBodyChange("hello")
        h.fakes.store.mutate { ordinary.clear() }
        advanceTimeBy(3_000)
        assertEquals(emptySet<String>(), h.ordinaryBodies())
        assertEquals(EditorStatus.Gone, editor.uiState.value.status)
        assertEquals(1, h.effects.count { it is EditorEffect.Close })
    }

    /** The real vault takes the key before it writes, which counts as use of the session although the write fails. */
    private class ExtendsAlsoWhenItFails(private val vault: SecureVault) : SecureVault by vault {
        override suspend fun updateBody(id: UUID, body: String, base: BodyBase?) = vault.updateBody(id, body, base).also {
            if (it is VaultResult.Failure && it.error != VaultError.Locked) vault.unlock("")
        }
    }

    /** Editors come and go while nothing can be written: the session still ends by itself. */
    @Test
    fun manyEditorsWithUnsavedTextDoNotKeepTheVaultOpen() = runTest {
        val h = harness(::ExtendsAlsoWhenItFails)
        h.fakes.controls.bodyError = VaultError.WriteFailed
        repeat(4) {
            revealed(h).onSecureBodyChange("text $it")
            advanceTimeBy(20_000)
            h.store.clear()
        }
        // The tries of the last one, and five quiet minutes.
        advanceTimeBy(60_000 + 5 * 60_000 + 5_000)
        assertTrue("${h.vault.state.value}", h.vault.state.value is VaultState.Locked)
        h.fakes.controls.bodyError = null
        h.vault.unlock("")
        advanceTimeBy(10_000)
        assertEquals("every text is somewhere", setOf("text 0", "text 1", "text 2", "text 3"), h.secureBodies() - "s3cret")
    }

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))

    /** Secured on another device in the half second before the typing is saved, and the user goes back at once. */
    @Ignore("Open: only the editor that has gone knows that text waits, was dropped or is an ordinary copy")
    @Test
    fun theUserHearsOfTheOrdinaryCopyAlsoAfterLeaving() = runTest {
        val h = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }
        h.editor(id(1)).onBodyChange("hello, typed here")
        h.secureElsewhere()
        h.store.clear()
        advanceTimeBy(1_000)
        assertEquals(setOf("hello, typed here"), h.ordinaryBodies())
        val next = h.editor(id(1))
        assertTrue("${h.effects}", next.uiState.value.isKeptAsOrdinary || h.effects.any { it is EditorEffect.ShowSnackbar })
    }

    /** An open vault that takes nothing: the text goes neither there nor into the clear. */
    @Ignore("Open: onCleared gives up after five refusals, and says nothing")
    @Test
    fun textTheVaultRefusedIsKeptAfterItsScreenHasGone() = runTest {
        val h = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }
        h.vault.unlock("")
        h.fakes.controls.bodyError = VaultError.WriteFailed
        h.editor(id(1)).onBodyChange("hello, typed here")
        h.secureElsewhere()
        h.store.clear()
        advanceTimeBy(60_000)
        h.fakes.controls.bodyError = null
        advanceTimeBy(60_000)
        h.vault.unlock("")
        advanceTimeBy(10_000)
        assertTrue("${h.secureBodies()} ${h.ordinaryBodies()}", "hello, typed here" in h.secureBodies() + h.ordinaryBodies())
    }

    private fun EditorHarness.secureElsewhere() {
        fakes.store.mutate {
            val moved = ordinary.removeAt(ordinaryIndex(id(1)))
            secure[moved.id] = FakeSecureRecord(moved.copy(content = ""), moved.content)
        }
        scope.runCurrent()
    }
}
