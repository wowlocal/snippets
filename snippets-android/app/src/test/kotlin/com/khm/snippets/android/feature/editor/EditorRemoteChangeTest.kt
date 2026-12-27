package com.khm.snippets.android.feature.editor

import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.testing.EditorHarness
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.id
import com.khm.snippets.android.testing.onBodyChange
import com.khm.snippets.android.testing.onNameChange
import com.khm.snippets.android.testing.seed
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.ui.model.SecurePanelState
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Another device changes the snippet that is open here. */
class EditorRemoteChangeTest {
    @get:Rule val main = MainDispatcherRule()

    private val ordinary = seed(snippet(1, name = "Mail", keyword = "mail", content = "hello", tags = listOf("work")))
    private val secure = seed(snippet(2, name = "Token", keyword = "tok"), secureBody = "s3cret")

    private fun TestScope.harness() = EditorHarness(this).also { it.fakes.seed(listOf(ordinary, secure)) }

    @Test
    fun aFocusedFieldWithoutUnsavedTypingTakesTheChange() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onFieldFocusChanged(EditorField.Body, true)
        h.fakes.library.update(id(1), SnippetEdit(content = "hello from the Mac"))
        testScheduler.runCurrent()
        assertEquals("hello from the Mac", editor.body)
    }

    @Test
    fun typingThatIsNotSavedYetAndTheChangeAreBothKept() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onFieldFocusChanged(EditorField.Body, true)
        editor.onBodyChange("hello, typed here")
        h.fakes.library.update(id(1), SnippetEdit(content = "hello from the Mac"))
        advanceTimeBy(1_000)
        assertEquals(setOf("hello, typed here", "hello from the Mac"), h.ordinaryBodies())
    }

    @Test
    fun aRevealedBodyDoesNotGoOverANewerOne() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        testScheduler.runCurrent()
        h.changeSecureBody(id(2), "from the Mac")
        testScheduler.runCurrent()
        assertEquals(SecurePanelState.Locked(), editor.securePanel)
        advanceUntilIdle()
        assertEquals("from the Mac", h.secureBody(id(2)))
    }

    @Test
    fun secureTypingThatIsNotSavedYetAndTheChangeAreBothKept() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        testScheduler.runCurrent()
        editor.onSecureBodyChange("typed here")
        h.changeSecureBody(id(2), "from the Mac")
        advanceTimeBy(1_000)
        assertEquals(setOf("typed here", "from the Mac"), h.secureBodies())
    }

    @Test
    fun theNextKeystrokeGoesIntoTheNewText() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onFieldFocusChanged(EditorField.Body, true)
        editor.onBodyChange(TextFieldValue("hello", TextRange(1)), editor.textVersion)
        h.fakes.library.update(id(1), SnippetEdit(name = "Letter", keyword = "letter", content = "hello from the Mac"))
        testScheduler.runCurrent()
        assertEquals("a cursor inside unchanged text stays", TextRange(1), editor.bodyField.selection)
        assertEquals(listOf("Letter", "letter"), listOf(editor.name, editor.keyword.text))
        editor.onBodyChange(editor.body + "!")
        advanceTimeBy(1_000)
        assertEquals(setOf("hello from the Mac!"), h.ordinaryBodies())
    }

    /** The key was pressed after the change arrived and before the field was drawn again. */
    @Test
    fun aKeystrokeOverTheOlderTextLosesNothing() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        val drawn = editor.textVersion
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        testScheduler.runCurrent()
        editor.onBodyChange(TextFieldValue("hello", TextRange(0)), drawn)
        assertEquals("a moved cursor is no edit", "from the Mac", editor.body)
        editor.onBodyChange(TextFieldValue("hello!", TextRange(6)), drawn)
        advanceTimeBy(1_000)
        assertEquals("hello!", editor.body)
        assertEquals(setOf("hello!", "from the Mac"), h.ordinaryBodies())
    }

    @Test
    fun goingOnTypingMakesOneCopyAndNotOnePerSave() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("typed")
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac"))
        repeat(5) {
            editor.onBodyChange(editor.body + "+")
            advanceTimeBy(1_000)
        }
        val entries = h.fakes.library.snapshot.value.entries.filterNot { it.isSecure }
        assertEquals(setOf("typed+++++", "from the Mac"), entries.map { it.snippet.content }.toSet())
        val copy = entries.first { it.id != id(1) }.snippet
        assertEquals(listOf("", false, true), listOf(copy.keyword, copy.isEnabled, "conflict" in copy.tags))
    }

    /** The name was typed, the body came: each side has one field, and there is nothing to copy. */
    @Test
    fun changesOfDifferentFieldsBothStay() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onNameChange("Typed name")
        h.fakes.library.update(id(1), SnippetEdit(content = "from the Mac", tags = listOf("work", "mac")))
        advanceTimeBy(1_000)
        val stored = h.stored(id(1))!!
        assertEquals(listOf("Typed name", "from the Mac", listOf("work", "mac")), listOf(stored.name, stored.content, stored.tags))
        assertEquals("from the Mac", editor.body)
        assertEquals(1, h.ordinaryBodies().size)
    }

    @Test
    fun typingBringsBackASnippetDeletedElsewhere() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello, typed here")
        h.fakes.store.mutate { ordinary.clear() }
        advanceTimeBy(1_000)
        assertEquals("hello, typed here", h.stored(id(1))?.content)
        assertEquals("Mail", h.stored(id(1))?.name)
        assertTrue(h.effects.none { it is EditorEffect.Close })

        h.fakes.store.mutate { ordinary.clear() }
        advanceTimeBy(1_000)
        assertNull(h.stored(id(1)))
        assertTrue(h.effects.any { it is EditorEffect.Close })
    }

    @Test
    fun typingDoesNotBringBackASnippetDeletedHere() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello, typed here")
        editor.onDelete()
        advanceTimeBy(1_000)
        editor.onNameChange("late")
        advanceTimeBy(1_000)
        assertNull(h.stored(id(1)))
    }

    @Test
    fun typingForASnippetMadeSecureElsewhereIsKept() = runTest {
        val h = harness()
        val editor = h.editor(id(1))
        editor.onBodyChange("hello, typed here")
        h.fakes.store.mutate {
            val moved = ordinary.removeAt(ordinaryIndex(id(1)))
            secure[moved.id] = FakeSecureRecord(moved.copy(content = ""), moved.content)
        }
        advanceTimeBy(1_000)
        assertEquals("", editor.body)
        assertEquals(setOf("hello, typed here"), h.ordinaryBodies())
        assertEquals("hello", h.secureBody(id(1)))
    }

    @Test
    fun secureTypingBringsBackASnippetDeletedElsewhere() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        testScheduler.runCurrent()
        editor.onNameChange("Renamed")
        editor.onSecureBodyChange("typed here")
        h.fakes.store.mutate { secure.clear() }
        advanceTimeBy(1_000)
        assertEquals("typed here", h.secureBody(id(2)))
        assertEquals("Renamed", h.stored(id(2))?.name)
        assertEquals("nothing of it is ordinary", setOf("hello"), h.ordinaryBodies())
    }

    @Test
    fun aRenamedSecureSnippetDeletedElsewhereIsNotMadeOrdinary() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onNameChange("Renamed")
        h.fakes.store.mutate { secure.clear() }
        advanceTimeBy(1_000)
        assertNull(h.stored(id(2)))
    }

    /** Its own saves are no change from elsewhere: the body stays open while it is typed. */
    @Test
    fun aRevealedBodyStaysOpenOverItsOwnSavesAndARename() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        testScheduler.runCurrent()
        repeat(3) {
            editor.onSecureBodyChange("typed $it")
            editor.onNameChange("Name $it")
            advanceTimeBy(1_000)
            assertEquals(SecurePanelState.Revealed("typed $it"), editor.securePanel)
        }
        h.fakes.library.update(id(2), SnippetEdit(name = "From the Mac"))
        testScheduler.runCurrent()
        assertEquals(SecurePanelState.Revealed("typed 2"), editor.securePanel)
        assertEquals("From the Mac", editor.name)
        assertEquals(setOf("typed 2"), h.secureBodies())
    }

    @Test
    fun revealingAgainShowsTheNewerBody() = runTest {
        val h = harness()
        val editor = h.editor(id(2))
        editor.onReveal()
        testScheduler.runCurrent()
        h.changeSecureBody(id(2), "from the Mac")
        testScheduler.runCurrent()
        editor.onReveal()
        testScheduler.runCurrent()
        assertEquals(SecurePanelState.Revealed("from the Mac"), editor.securePanel)
        editor.onSecureBodyChange("from the Mac!")
        advanceTimeBy(1_000)
        assertEquals(setOf("from the Mac!"), h.secureBodies())
    }
}
