package com.khm.snippets.android.ui.components

import android.view.KeyEvent
import android.view.View
import android.view.inputmethod.EditorInfo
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

/** What happens to the text of the app's fields between two frames. The clock of the rule stands still meanwhile. */
@RunWith(AndroidJUnit4::class)
class SteadyTextFieldTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private var text by mutableStateOf("")
    private var value by mutableStateOf(TextFieldValue())
    private var shown by mutableStateOf<(@Composable () -> Unit)?>(null)
    private lateinit var view: View
    private var tagsRemoved = 0

    private val strings: Map<String, @Composable () -> Unit> = mapOf(
        "name" to { LabeledField(text, { text = it }, caption = "Name", tag = TAG) },
        "keyword" to { KeywordField(text, { text = it }, caption = "Keyword", tag = TAG) },
        "password" to { PasswordField(text, { text = it }, caption = "Password", passwordVisible = false, onPasswordVisibleChange = {}, tag = TAG) },
        "code" to { CodeField(text, { text = it }, caption = "Code", expectedLength = 27, onPasteClick = {}, tag = TAG) },
        "search" to { SearchField(text, { text = it }, placeholder = "Search", fieldTag = TAG) },
        "tags" to { TagField(emptyList(), text, { text = it }, {}, {}, { tagsRemoved += 1 }, caption = "Tags", tag = "tags") },
        "secure body" to { SecureBodyPanel(SecurePanelState.Revealed(text), {}, {}, { text = it }) },
    )

    private fun setContent() = rule.setThemedContent {
        view = LocalView.current
        // As in the app: a layout composes what is in here.
        BoxWithConstraints { if (maxWidth > 0.dp) shown?.invoke() }
    }

    /** Shows the field and taps it; [block] runs on the main thread, all of it between two frames. */
    private fun typing(field: @Composable () -> Unit, tag: String, block: () -> Unit) {
        rule.runOnIdle {
            text = ""
            value = TextFieldValue()
            shown = null
        }
        rule.runOnIdle { shown = field }
        rule.waitUntil { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(tag, useUnmergedTree = true).performClick()
        rule.waitUntil { rule.runOnUiThread { view.onCreateInputConnection(EditorInfo()) != null } }
        rule.waitForIdle()
        rule.runOnUiThread {
            finishWord()
            block()
        }
        rule.waitForIdle()
    }

    /**
     * The device's keyboard marks the word at the caret as its own, and a commit replaces a marked word: so none may be
     * marked. On the main thread and right before the test types, or the keyboard marks it again.
     */
    private fun finishWord() = view.onCreateInputConnection(EditorInfo())!!.finishComposingText()

    private fun commit(letters: String) = view.onCreateInputConnection(EditorInfo())!!.commitText(letters, 1)

    private var height = 0
    private fun layout() {
        height = if (height == 900) 1_000 else 900
        view.measure(View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY))
        view.layout(view.left, view.top, view.right, view.top + height)
    }

    private fun tagOf(name: String) = when (name) {
        "tags" -> "tags" + TestTags.Field.INPUT
        "secure body" -> TestTags.SECURE_BODY
        else -> TAG
    }

    @Test
    fun aLayoutBetweenTwoLettersLosesNeither() {
        setContent()
        for ((name, field) in strings) {
            typing(field, tagOf(name)) {
                for (letter in listOf("A", "B", "C")) {
                    commit(letter)
                    layout()
                }
            }
            assertEquals(name, "ABC", text)
        }
        typing({ LabeledField(value, { value = it }, caption = "Body", tag = TAG) }, TAG) {
            for (letter in listOf("A", "B", "C")) {
                commit(letter)
                layout()
            }
        }
        assertEquals("ABC", value.text)
        assertEquals("the caret stays behind it", 3, value.selection.end)
    }

    @Test
    fun aBackspaceAtOnceAfterALetterRemovesNoTag() {
        setContent()
        for ((letters, removed) in listOf("A" to 0, "" to 1)) {
            tagsRemoved = 0
            typing(strings.getValue("tags"), tagOf("tags")) {
                commit(letters)
                for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) view.dispatchKeyEvent(KeyEvent(action, KeyEvent.KEYCODE_DEL))
            }
            assertEquals(removed, tagsRemoved)
        }
    }

    /** A caller has the last word, from the next frame on: what it does not take is not in the field either. */
    @Test
    fun whatTheCallerDoesNotTakeIsGoneWithTheNextFrame() {
        setContent()
        for (isLaidOut in listOf(false, true)) {
            val offered = ArrayList<String>()
            typing({ LabeledField(text, { offered += it; if ('-' !in it) text = it }, caption = "Name", tag = TAG) }, TAG) { commit("a") }
            rule.runOnUiThread {
                finishWord()
                commit("-")
                if (isLaidOut) layout()
            }
            rule.waitForIdle()
            rule.runOnUiThread {
                finishWord()
                commit("b")
            }
            rule.waitForIdle()
            assertEquals("ab", text)
            // Its own text may be offered once more, as the field goes back to it.
            assertEquals("laid out $isLaidOut", listOf("a", "a-", "ab"), offered.distinct())
        }
    }

    /** The layout composes the caller as well, as it does in a new size: its answer counts then, not what was typed. */
    @Test
    fun anAnswerOfTheCallerCountsAtOnce() {
        setContent()
        typing({
            BoxWithConstraints { LabeledField(text, { text = "($it)" }, caption = "Name in $maxHeight", tag = TAG) }
        }, TAG) {
            commit("a")
            layout()
            commit("b")
        }
        // The caret has stayed behind the first letter of "(a)".
        assertEquals("((ba))", text)
    }

    private companion object {
        const val TAG = "field"
    }
}
