package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.BodyVersion
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SecureVault
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.model.Snippet
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/** Review of the editor under changes from elsewhere: what [EditorRemoteChangeTest] leaves open. */
class EditorReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello", tags = listOf("work")))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    /** A vault whose file cannot be written for a while: a full disk, or a sync round that holds the lock. */
    private class BusyVault(private val vault: SecureVault) : SecureVault by vault {
        var isBusy = false
        override suspend fun updateBody(id: UUID, body: String, base: BodyBase?): VaultResult<BodyVersion> =
            if (isBusy) VaultResult.Failure(VaultError.WriteFailed) else vault.updateBody(id, body, base)
    }

    /** The real vault answers a moment after the library shows what it wrote. */
    private class SlowVault(private val vault: SecureVault) : SecureVault by vault {
        override suspend fun updateBody(id: UUID, body: String, base: BodyBase?): VaultResult<BodyVersion> =
            vault.updateBody(id, body, base).also { delay(200) }
    }

    /** As the real library: an edit that changes nothing publishes nothing. */
    private class QuietLibrary(private val library: LibraryRepository) : LibraryRepository by library {
        override suspend fun update(id: UUID, edit: SnippetEdit, base: Snippet?): Outcome<Unit, LibraryError> {
            val current = library.snapshot.value.entry(id)?.snippet
            val isDone = base != null && current != null && LocalMerge.mergeEdit(base, edit.appliedTo(base), current).first.let { it != null && LocalMerge.payloadEquals(it, current) }
            return if (isDone) Outcome.Success(Unit) else library.update(id, edit, base)
        }
    }

    private fun TestScope.harness(vaultOf: (SecureVault) -> SecureVault = { it }) =
        EditorHarness(this, vaultOf = vaultOf).also { it.fakes.seed(listOf(ordinary, secure)) }

    private fun TestScope.revealed(h: EditorHarness): EditorViewModel = h.editor(id(2)).also {
        it.onReveal()
        runCurrent()
    }

    /** Deleted here, edited on the Mac at the same time: sync brings it back, and it is a snippet like any other. */
    private suspend fun deletedAndBroughtBack(h: EditorHarness) {
        h.operations.delete(id(1))
        h.fakes.store.mutate { ordinary.add(this@EditorReviewTest.ordinary.snippet.copy(content = "edited on the Mac")) }
    }

    @Ignore("Open: an id deleted here once is saved without a base for as long as it is remembered")
    @Test
    fun aSnippetThatSyncBroughtBackLosesNoChange() = runTest {
        val h = harness()
        deletedAndBroughtBack(h)
        h.editor(id(1)).onBodyChange("typed here")
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac again"))
        advanceTimeBy(1_000)
        assertEquals(setOf("typed here", "from the Mac again"), h.ordinaryBodies())
    }

    @Ignore("Open: an id deleted here once is saved without a base for as long as it is remembered")
    @Test
    fun typingForASnippetThatSyncBroughtBackAndDeletedIsKept() = runTest {
        val h = harness()
        deletedAndBroughtBack(h)
        h.editor(id(1)).onBodyChange("typed here")
        h.fakes.store.mutate { ordinary.clear() }
        advanceTimeBy(1_000)
        assertEquals(setOf("typed here"), h.ordinaryBodies())
    }

    /** Both conversions come before the typing is saved. */
    @Ignore("Open: applyRemote shows the stored body over unsaved typing after two conversions")
    @Test
    fun typingIsKeptWhenTheSnippetIsMadeSecureAndOrdinaryAgain() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello typed")
        h.fakes.store.mutate { secure[id(1)] = FakeSecureRecord(ordinary.removeAt(ordinaryIndex(id(1))).copy(content = ""), "hello") }
        runCurrent()
        h.fakes.store.mutate { ordinary += secure.remove(id(1))!!.let { it.shell.copy(content = it.body) } }
        runCurrent()
        editor.onBodyChange(editor.body + " more")
        advanceTimeBy(1_000)
        assertTrue("${h.ordinaryBodies()}", h.ordinaryBodies().any { "typed" in it })
    }

    @Ignore("Open: onCleared saves a half-typed tag with a base, which restores the deleted snippet")
    @Test
    fun aHalfTypedTagDoesNotBringBackWhatTheEditorSaidIsDeleted() = runTest {
        val h = harness()
        h.editor(id(1)).onTagInputChange("ho")
        h.fakes.store.mutate { ordinary.clear() }
        runCurrent()
        assertTrue(EditorEffect.Close(EditorCloseReason.DeletedElsewhere) in h.effects)
        h.store.clear()
        advanceUntilIdle()
        assertNull(h.stored(id(1)))
    }

    @Ignore("Open: a secure body that could not be written before the lock is dropped by its retry")
    @Test
    fun aSecureBodyThatCouldNotBeWrittenSurvivesTheLock() = runTest {
        lateinit var busy: BusyVault
        val h = harness { vault -> BusyVault(vault).also { busy = it } }
        val editor = revealed(h)
        busy.isBusy = true
        editor.onSecureBodyChange("typed here")
        h.vault.lock(VaultLockCause.LeftApp)
        busy.isBusy = false
        advanceTimeBy(5_000)
        editor.onReveal()
        runCurrent()
        advanceTimeBy(5_000)
        assertEquals("typed here", h.secureBody(id(2)))
    }

    @Ignore("Open: onCleared tries to save a secure body once only")
    @Test
    fun aSecureBodyThatCouldNotBeWrittenSurvivesLeavingTheScreen() = runTest {
        lateinit var busy: BusyVault
        val h = harness { vault -> BusyVault(vault).also { busy = it } }
        val editor = revealed(h)
        busy.isBusy = true
        editor.onSecureBodyChange("typed here")
        h.store.clear()
        advanceTimeBy(1_000)
        busy.isBusy = false
        advanceUntilIdle()
        assertEquals("typed here", h.secureBody(id(2)))
    }

    /** The menu locks the panel; the write is still waiting when the body is revealed again. */
    @Ignore("Open: a reveal shows the stored body although a newer one waits to be written")
    @Test
    fun revealingAgainShowsWhatCouldNotBeWritten() = runTest {
        lateinit var busy: BusyVault
        val h = harness { vault -> BusyVault(vault).also { busy = it } }
        val editor = revealed(h)
        busy.isBusy = true
        editor.onSecureBodyChange("typed here")
        editor.onMenuOpened()
        runCurrent()
        editor.onReveal()
        runCurrent()
        val shown = (editor.securePanel as SecurePanelState.Revealed).body
        editor.onSecureBodyChange("$shown, more")
        busy.isBusy = false
        advanceTimeBy(5_000)
        assertTrue("${h.secureBodies()}", h.secureBodies().any { "typed here" in it })
    }

    /** As in an ordinary body: typing that was taken back is no change of this device. */
    @Ignore("Open: SecureSnippetStore.setContent does not notice typing that ends where it began")
    @Test
    fun secureTypingThatWasTakenBackDoesNotGoOverANewerBody() = runTest {
        val h = harness()
        val editor = revealed(h)
        editor.onSecureBodyChange("s3cretx")
        editor.onSecureBodyChange("s3cret")
        h.changeSecureBody(id(2), "from the Mac")
        advanceTimeBy(1_000)
        assertEquals("from the Mac", h.secureBody(id(2)))
        assertEquals(setOf("from the Mac"), h.secureBodies())
    }

    @Test
    fun ordinaryTypingThatWasTakenBackDoesNotGoOverANewerBody() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hellox")
        editor.onBodyChange("hello")
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        advanceTimeBy(1_000)
        assertEquals(setOf("from the Mac"), h.ordinaryBodies())
        assertEquals("from the Mac", editor.body)
    }

    /** The body has [EditorDraft.textVersion] for this; the name has nothing. */
    @Ignore("Open: the name and keyword fields have no version, only the body has")
    @Test
    fun aCursorMovedInTheOlderNameDoesNotTakeTheRenameBack() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.library.update(id(1), SnippetEdit(name = "Letter"))
        runCurrent()
        editor.onNameChange(TextFieldValue("Mail", TextRange(0)))
        advanceTimeBy(1_000)
        assertEquals("Letter", h.stored(id(1))!!.name)
    }

    /** What the merge took from the other device is on screen too, although nothing new was stored. */
    @Test
    fun aFieldWithoutTypingFollowsAfterASaveThatChangedNothing() = runTest {
        val h = EditorHarness(this, libraryOf = ::QuietLibrary).also { it.fakes.seed(listOf(ordinary, secure)) }
        val editor = h.editor(id(1))
        editor.onBodyChange("hellox")
        editor.onBodyChange("hello")
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        advanceTimeBy(1_000)
        assertEquals("from the Mac", editor.body)
    }

    /** What is typed while the snippet goes into the vault would stay behind in the clear. */
    @Test
    fun typingWhileTheSnippetIsMadeSecureIsRefused() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.controls.latencyMillis = 100
        editor.onBodyChange("hello, typed")
        editor.onSecureChange(true)
        repeat(4) {
            advanceTimeBy(60)
            editor.onBodyChange("hello, typed, late $it")
            assertEquals("hello, typed", editor.body)
        }
        advanceTimeBy(5_000)
        assertEquals("hello, typed", h.secureBody(id(1)))
        assertEquals(emptySet<String>(), h.ordinaryBodies())
    }

    @Test
    fun aBodyStaysOpenWhileItsOwnSaveIsOnItsWay() = runTest {
        val h = harness(::SlowVault)
        val editor = revealed(h)
        editor.onSecureBodyChange("typed")
        advanceTimeBy(400)
        assertEquals("typed", h.secureBody(id(2)))
        assertEquals(SecurePanelState.Revealed("typed"), editor.securePanel)
        advanceTimeBy(1_000)
        assertEquals(SecurePanelState.Revealed("typed"), editor.securePanel)
    }

    @Test
    fun aBodyThatWasReplacedRightAfterItsOwnSaveLocks() = runTest {
        val h = harness(::SlowVault)
        val editor = revealed(h)
        editor.onSecureBodyChange("typed")
        advanceTimeBy(400)
        h.changeSecureBody(id(2), "typed, and more on the Mac")
        advanceTimeBy(1_000)
        assertEquals(SecurePanelState.Locked(), editor.securePanel)
        assertEquals(setOf("typed, and more on the Mac"), h.secureBodies())
    }

    @Test
    fun aBodyThatArrivesDuringThePromptIsTheOneThatIsTypedOver() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        h.fakes.controls.latencyMillis = 200
        editor.onReveal()
        advanceTimeBy(100)
        h.changeSecureBody(id(2), "from the Mac")
        advanceTimeBy(1_000)
        assertEquals(SecurePanelState.Revealed("from the Mac"), editor.securePanel)
        editor.onSecureBodyChange("from the Mac, and here")
        advanceTimeBy(2_000)
        assertEquals("nothing was unseen", setOf("from the Mac, and here"), h.secureBodies())
    }

    @Test
    fun whatIsStillToBeWrittenIsWrittenBeforeTheBodyIsShownAgain() = runTest {
        lateinit var busy: BusyVault
        val h = harness { vault -> BusyVault(vault).also { busy = it } }
        val editor = revealed(h)
        busy.isBusy = true
        editor.onSecureBodyChange("typed here")
        editor.onMenuOpened()
        runCurrent()
        busy.isBusy = false
        editor.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("typed here"), editor.securePanel)
    }
}
