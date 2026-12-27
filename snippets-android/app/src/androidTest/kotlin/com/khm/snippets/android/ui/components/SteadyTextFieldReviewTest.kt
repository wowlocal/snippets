package com.khm.snippets.android.ui.components

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.ui.model.SecurePanelState
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Edits, answers of the caller and text from outside, all between two frames. */
@RunWith(AndroidJUnit4::class)
class SteadyTextFieldReviewTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var text by mutableStateOf("")
    private var value by mutableStateOf(TextFieldValue())
    private var shown by mutableStateOf<(@Composable () -> Unit)?>(null)
    private lateinit var view: View
    private var tagsRemoved = 0

    private class Shown(val name: String, val tag: String, val field: @Composable () -> Unit)

    private val valueField = Shown("value", TAG) { LabeledField(value, { value = it; text = it.text }, caption = "Body", tag = TAG) }
    private val guarded = listOf(
        Shown("password", TAG) { PasswordField(text, { text = it }, caption = "Password", passwordVisible = false, onPasswordVisibleChange = {}, tag = TAG) },
        Shown("code", TAG) { CodeField(text, { text = it }, caption = "Code", expectedLength = 27, onPasteClick = {}, tag = TAG) },
    )
    private val direct = listOf(
        Shown("name", TAG) { LabeledField(text, { text = it }, caption = "Name", tag = TAG) },
        Shown("search", TAG) { SearchField(text, { text = it }, placeholder = "Search", fieldTag = TAG) },
        Shown("tags", "tags" + TestTags.Field.INPUT) { TagField(emptyList(), text, { text = it }, {}, {}, { tagsRemoved += 1 }, caption = "Tags", tag = "tags") },
        Shown("secure body", TestTags.SECURE_BODY) { SecureBodyPanel(SecurePanelState.Revealed(text), {}, {}, { text = it }) },
        valueField,
    )

    private var hasContent = false

    /** Shows the field, empty, and taps it. */
    private fun open(field: Shown) {
        if (!hasContent) {
            hasContent = true
            rule.setThemedContent {
                view = LocalView.current
                // As in the app: a layout composes what is in here.
                BoxWithConstraints { if (maxWidth > 0.dp) shown?.invoke() }
            }
        }
        rule.runOnIdle { shown = null }
        rule.runOnIdle {
            text = ""
            value = TextFieldValue()
            shown = field.field
        }
        rule.waitUntil { rule.onAllNodes(hasTestTag(field.tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(field.tag, useUnmergedTree = true).performClick()
        rule.waitUntil { rule.runOnUiThread { view.onCreateInputConnection(EditorInfo()) != null } }
        rule.waitForIdle()
    }

    /**
     * All of [block] between two frames. The device's keyboard marks the word at the caret as its own, and a commit
     * replaces a marked word: none is marked when the test begins.
     */
    private fun withinAFrame(block: (InputConnection) -> Unit) {
        rule.runOnUiThread {
            connection().finishComposingText()
            block(connection())
        }
        rule.waitForIdle()
    }

    private fun connection(): InputConnection = view.onCreateInputConnection(EditorInfo())!!
    private fun InputConnection.shownText() = getExtractedText(ExtractedTextRequest(), 0).text.toString()

    private var height = 0
    private fun layout() {
        height = if (height == 900) 1_000 else 900
        view.measure(View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(view.left, view.top, view.right, view.top + height)
    }

    private fun press(code: Int, meta: Int = 0) {
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) view.dispatchKeyEvent(KeyEvent(0, 0, action, code, 0, meta))
    }

    private fun assertText(name: String, expected: String) {
        assertEquals("$name: the caller has", expected, text)
        rule.runOnUiThread { assertEquals("$name: the field shows", expected, connection().shownText()) }
    }

    private fun takenBack(field: Shown) {
        for (isLaidOut in listOf(false, true)) {
            open(field)
            withinAFrame {
                it.commitText("A", 1)
                if (isLaidOut) layout()
                it.deleteSurroundingText(1, 0)
            }
            assertText("${field.name}, laid out $isLaidOut", "")
        }
    }

    /** An edit that ends where the frame began. */
    @Test
    fun aLetterTakenBackWithinTheFrameIsGone() = direct.filter { it !== valueField }.forEach(::takenBack)

    @Test
    fun aLetterTakenBackWithinTheFrameIsGoneFromAFieldThatFollowsTheCaret() = takenBack(valueField)

    @Test
    fun aLetterTakenBackWithinTheFrameIsGoneFromAPassword() = takenBack(guarded[0])

    @Test
    fun aLetterTakenBackWithinTheFrameIsGoneFromACode() = takenBack(guarded[1])

    /** What the caller sets has the last word, and the field works on. */
    @Test
    fun textFromOutsideWithinTheFrameStays() {
        for (field in direct + guarded) for (outside in listOf("", "OTHER")) for (isLaidOut in listOf(false, true)) {
            open(field)
            withinAFrame {
                it.commitText("A", 1)
                text = outside
                value = TextFieldValue(outside)
                if (isLaidOut) layout()
            }
            assertText("${field.name}, '$outside', laid out $isLaidOut", outside)
            withinAFrame {
                it.setSelection(outside.length, outside.length)
                it.commitText("B", 1)
            }
            assertText("${field.name}, '$outside', laid out $isLaidOut, and on", outside + "B")
        }
    }

    /** The way of a keyboard that composes: each word is replaced until it is committed. */
    @Test
    fun aComposedWordSurvivesLayouts() {
        for (field in direct) {
            open(field)
            withinAFrame {
                for (word in listOf("h", "he", "hel")) { it.setComposingText(word, 1); layout() }
                it.commitText("hello", 1)
                layout()
                it.commitText(" ", 1)
                layout()
                for (word in listOf("w", "we")) { it.setComposingText(word, 1); layout() }
            }
            assertText(field.name, "hello we")
        }
    }

    /** A keyboard that takes up a word again: what it commits stands for exactly that word. */
    @Test
    fun aMarkedWordIsReplacedAndNothingElse() {
        for (field in direct) for (isNewText in listOf(false, true)) {
            open(field)
            withinAFrame {
                it.commitText("one two three", 1)
                layout()
                it.setComposingRegion(4, 7)
                layout()
                if (isNewText) { it.setComposingText("tw", 1); layout() }
                it.commitText("2", 1)
                layout()
                it.commitText("!", 1)
            }
            assertText("${field.name}, new text $isNewText", "one 2! three")
        }
    }

    private fun composedWordIsKept(field: Shown) {
        open(field)
        withinAFrame {
            it.setComposingText("we", 1)
            layout()
            it.finishComposingText()
            layout()
            it.commitText(",", 1)
        }
        assertText(field.name, "we,")
    }

    /** The end of a composition changes no text: the next letter must not replace the word. */
    @Test
    fun aFinishedWordIsKept() = composedWordIsKept(direct.first())

    @Test
    fun aFinishedWordIsKeptInAFieldThatFollowsTheCaret() = composedWordIsKept(valueField)

    @Test
    fun undoAndRedoWithinTheFrameAgreeWithTheCaller() {
        for (field in direct) for (isLaidOut in listOf(false, true)) {
            open(field)
            withinAFrame { it.commitText("A", 1) }
            withinAFrame {
                it.commitText("B", 1)
                if (isLaidOut) layout()
                press(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON)
            }
            assertText("${field.name}, undone, laid out $isLaidOut", text)
            withinAFrame { press(KeyEvent.KEYCODE_Z, KeyEvent.META_CTRL_ON or KeyEvent.META_CTRL_LEFT_ON or KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON) }
            assertText("${field.name}, redone, laid out $isLaidOut", text)
        }
    }

    /** As with a frame after every key: the letter goes first, and only then a tag. */
    @Test
    fun backspacesWithinAFrameTakeTheLetterAndThenATag() {
        for (isLaidOut in listOf(false, true)) {
            tagsRemoved = 0
            open(direct.single { it.name == "tags" })
            withinAFrame {
                it.commitText("A", 1)
                if (isLaidOut) layout()
                it.deleteSurroundingText(1, 0)
                press(KeyEvent.KEYCODE_DEL)
            }
            assertText("laid out $isLaidOut", "")
            assertEquals("laid out $isLaidOut", 1, tagsRemoved)
        }
    }

    /** A letter with its comma in one commit is a tag at once: the Backspace after it is for that tag. */
    @Test
    fun aBackspaceAtOnceAfterATagRemovesTheTag() {
        val made = ArrayList<String>()
        open(
            Shown("tags", "tags" + TestTags.Field.INPUT) {
                TagField(
                    emptyList(), text, { if (it.endsWith(",")) { made += it.dropLast(1); text = "" } else text = it },
                    {}, {}, { made.removeLastOrNull() }, caption = "Tags", tag = "tags",
                )
            },
        )
        withinAFrame {
            it.commitText("a,", 1)
            press(KeyEvent.KEYCODE_DEL)
        }
        assertText("tags", "")
        assertEquals(emptyList<String>(), made)
    }

    /** One field, kept while what it edits changes: a letter for the first does not get into the second. */
    @Test
    fun aFieldThatIsKeptForSomethingElseTakesNothingAlong() {
        val texts = mutableListOf("", "")
        var edited by mutableStateOf(0)
        var version by mutableStateOf(0)
        open(
            Shown("kept", TAG) {
                val index = edited
                version
                LabeledField(texts[index], { texts[index] = it; version += 1 }, caption = "Name", tag = TAG)
            },
        )
        withinAFrame {
            it.commitText("A", 1)
            edited = 1
        }
        withinAFrame { it.commitText("B", 1) }
        assertEquals(listOf("A", "B"), texts)
    }

    private fun aCaretMoveCounts(field: Shown) {
        open(field)
        withinAFrame {
            it.commitText("AB", 1)
            layout()
            it.setSelection(0, 0)
            layout()
            it.commitText("C", 1)
        }
        assertText(field.name, "CAB")
    }

    @Test
    fun aCaretMoveBeforeALayoutCountsInAFieldThatFollowsTheCaret() = aCaretMoveCounts(valueField)

    @Test
    fun aCaretMoveBeforeALayoutCounts() = direct.filter { it !== valueField }.forEach(::aCaretMoveCounts)

    private companion object {
        const val TAG = "field"
    }
}
