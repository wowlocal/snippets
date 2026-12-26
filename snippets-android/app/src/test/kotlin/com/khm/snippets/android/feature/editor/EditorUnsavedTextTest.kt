package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.R
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.LockReason
import com.khm.snippets.android.ui.model.SecurePanelState
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Text that cannot go where it was typed: where it waits, who sees it, and what the user is told. */
class EditorUnsavedTextTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello"))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }

    /** The vault locks although "typed here" could not be written. */
    private suspend fun TestScope.lockedWithUnsavedText(h: EditorHarness): EditorViewModel {
        val editor = h.editor(id(2))
        editor.onReveal()
        runCurrent()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        editor.onSecureBodyChange("typed here")
        h.vault.lock(VaultLockCause.LeftApp)
        advanceTimeBy(5_000)
        h.fakes.controls.bodyError = null
        return editor
    }

    // Secure text after a lock

    @Test
    fun unsavedSecureTextIsNotShownWithoutTheOwner() = runTest {
        val h = harness()
        val editor = lockedWithUnsavedText(h)
        assertEquals(SecurePanelState.Locked(LockReason.LeftApp), editor.securePanel)
        assertEquals(uiText(R.string.editor_secure_edit_waits), editor.uiState.value.saveError)
        h.fakes.authenticator.answer = AuthResult.Cancelled
        editor.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Locked(), editor.securePanel)
        h.fakes.authenticator.answer = AuthResult.Success
        editor.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("typed here"), editor.securePanel)
        assertEquals("typed here", h.secureBody(id(2)))
        assertNull(editor.uiState.value.saveError)
    }

    @Test
    fun unsavedSecureTextIsForgottenHalfAnHourAfterTheLock() = runTest {
        val h = harness()
        val editor = lockedWithUnsavedText(h)
        advanceTimeBy(EditorViewModel.LOCKED_TEXT_MILLIS)
        assertEquals(uiText(R.string.editor_secure_edit_dropped), editor.uiState.value.saveError)
        editor.onReveal()
        runCurrent()
        assertEquals(SecurePanelState.Revealed("s3cret"), editor.securePanel)
        assertEquals("s3cret", h.secureBody(id(2)))
    }

    /** The screen has gone; opening the vault for anything saves what it left. */
    @Test
    fun unsavedSecureTextOutlivesItsScreen() = runTest {
        val h = harness()
        lockedWithUnsavedText(h)
        h.store.clear()
        advanceTimeBy(60_000)
        assertEquals("s3cret", h.secureBody(id(2)))
        h.vault.reveal(id(2))
        advanceTimeBy(5_000)
        assertEquals("typed here", h.secureBody(id(2)))
    }

    @Test
    fun unsavedSecureTextBringsBackWhatWasDeletedElsewhere() = runTest {
        val h = harness()
        val editor = lockedWithUnsavedText(h)
        h.fakes.store.mutate { secure.clear() }
        advanceTimeBy(5_000)
        assertTrue("the only place that has the text", h.effects.none { it is EditorEffect.Close })
        editor.onReveal()
        runCurrent()
        assertEquals("typed here", h.secureBody(id(2)))
        assertEquals(SecurePanelState.Revealed("typed here"), editor.securePanel)
    }

    @Test
    fun aDeletionHereEndsUnsavedSecureText() = runTest {
        val h = harness()
        lockedWithUnsavedText(h)
        h.operations.delete(id(2))
        runCurrent()
        h.vault.unlock("")
        advanceTimeBy(5_000)
        assertEquals(emptySet<String>(), h.secureBodies())
    }

    /** Every try keeps the session open: they end, so that the vault still locks by itself. */
    @Test
    fun aFailingWriteDoesNotKeepTheVaultOpen() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        runCurrent()
        h.fakes.controls.bodyError = VaultError.WriteFailed
        editor.onSecureBodyChange("typed here")
        advanceTimeBy(EditorViewModel.LOCKED_TEXT_MILLIS / 5)
        assertTrue(editor.securePanel is SecurePanelState.Locked)
        h.fakes.controls.bodyError = null
        editor.onReveal()
        runCurrent()
        assertEquals("typed here", h.secureBody(id(2)))
    }

    // Secured on another device

    private fun EditorHarness.secureElsewhere() = fakes.store.mutate {
        val moved = ordinary.removeAt(ordinaryIndex(id(1)))
        secure[moved.id] = FakeSecureRecord(moved.copy(content = ""), moved.content)
    }

    @Test
    fun textForASnippetSecuredElsewhereGoesIntoAnOpenVault() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.vault.unlock("")
        editor.onBodyChange("hello, typed here")
        h.secureElsewhere()
        advanceTimeBy(1_000)
        assertEquals(setOf("hello", "hello, typed here", "s3cret"), h.secureBodies())
        assertEquals(emptySet<String>(), h.ordinaryBodies())
        assertEquals(false, editor.uiState.value.isKeptAsOrdinary)
    }

    @Test
    fun theUserHearsThatTheTextIsAnOrdinaryCopy() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello, typed here")
        h.secureElsewhere()
        advanceTimeBy(1_000)
        assertEquals(setOf("hello, typed here"), h.ordinaryBodies())
        assertEquals(true, editor.uiState.value.isKeptAsOrdinary)
    }

    /** Saved before the other device made it secure: the text is in the vault, and there is nothing to say. */
    @Test
    fun textThatWasSavedBeforeIsNoOrdinaryCopy() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello, typed here")
        advanceTimeBy(1_000)
        h.secureElsewhere()
        advanceTimeBy(1_000)
        assertEquals(emptySet<String>(), h.ordinaryBodies())
        assertEquals(false, editor.uiState.value.isKeptAsOrdinary)
    }

    // Keystrokes that come late

    @Test
    fun aLateKeywordEventDoesNotTakeTheNewKeywordBack() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        val drawn = editor.textVersion
        h.fakes.library.update(id(1), SnippetEdit(keyword = "letter"))
        runCurrent()
        editor.onKeywordChange(TextFieldValue("mail", TextRange(0)), drawn)
        editor.onKeywordChange(TextFieldValue("mail", TextRange(0)))
        advanceTimeBy(1_000)
        assertEquals("letter", editor.keyword.text)
        assertEquals("letter", h.stored(id(1))?.keyword)
        // Typed over the older keyword: it is the later change.
        editor.onKeywordChange(TextFieldValue("mails", TextRange(5)), drawn)
        advanceTimeBy(1_000)
        assertEquals("mails", h.stored(id(1))?.keyword)
    }

    /** With the version the field was drawn with, the older text can also be typed on purpose. */
    @Test
    fun theOlderNameCanBeTypedAgain() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.library.update(id(1), SnippetEdit(name = "Letter"))
        runCurrent()
        editor.onNameChange(TextFieldValue("Mail", TextRange(4)), editor.textVersion)
        advanceTimeBy(1_000)
        assertEquals("Mail", h.stored(id(1))?.name)
    }

    @Test
    fun aKeystrokeOverTextThatWasReplacedTwiceLosesNothing() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        val drawn = editor.textVersion
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        runCurrent()
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac again"))
        runCurrent()
        editor.onBodyChange(TextFieldValue("hello", TextRange(0)), drawn)
        assertEquals("a moved cursor is no edit", "from the Mac again", editor.body)
        editor.onBodyChange(TextFieldValue("hello!", TextRange(6)), drawn)
        advanceTimeBy(1_000)
        assertEquals(setOf("hello!", "from the Mac again"), h.ordinaryBodies())
    }

    @Test
    fun aSecuredSnippetLeavesNoOlderTextInTheEditor() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        runCurrent()
        val replaced = EditorViewModel::class.java.getDeclaredField("replacedBodies").apply { isAccessible = true }.get(editor) as ReplacedTexts
        assertEquals("hello", replaced.under(0, ""))
        h.secureElsewhere()
        runCurrent()
        assertNull(replaced.under(0, ""))
    }
}
