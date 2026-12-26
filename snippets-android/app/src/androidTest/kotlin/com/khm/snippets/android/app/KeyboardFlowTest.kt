package com.khm.snippets.android.app

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TestTags
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** A hardware keyboard (screens-library-editor.md §8), and the on-screen one over the results. */
@RunWith(AndroidJUnit4::class)
class KeyboardFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)
    private val snapshot get() = app.container.library.snapshot.value

    private fun press(shortcut: AppShortcut): Boolean {
        var isHandled = false
        rule.runOnIdle { isHandled = app.container.shortcuts.dispatch(shortcut) }
        rule.waitForIdle()
        return isHandled
    }

    private fun key(code: Int, meta: Int = 0) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val now = android.os.SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) instrumentation.sendKeySync(KeyEvent(now, now, action, code, 0, meta))
        rule.waitForIdle()
    }

    private fun waitForFocus(tag: String) =
        rule.waitUntil(3_000) { rule.onAllNodes(hasTestTag(tag) and isFocused(), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }

    private fun edit(number: Int) {
        app.row(number)
        rule.onNodeWithTag(AppHarness.rowTag(number) + TestTags.Row.EDIT, useUnmergedTree = true).performClick()
        app.waitFor(EditorTags.SCREEN)
    }

    @Test
    fun theGlobalShortcutsWorkOverTheEditorOfAPhone() {
        app.start()
        edit(Demo.QUICK_REPLY)
        val before = snapshot.entries.size
        assertTrue(press(AppShortcut.NewSnippet))
        rule.waitUntil(3_000) { snapshot.entries.size == before + 1 }
        app.waitFor(EditorTags.BODY)
        rule.onNodeWithTag(EditorTags.BODY).performTextInput("New over an editor")

        assertTrue(press(AppShortcut.Search))
        app.waitFor(LibraryTags.SCREEN)
        waitForFocus(TestTags.LIBRARY_SEARCH)
        assertTrue(snapshot.entries.any { it.snippet.content == "New over an editor" })

        edit(Demo.QUICK_REPLY)
        assertTrue(press(AppShortcut.Settings))
        app.waitFor(SettingsTags.SCREEN)
        assertTrue("from Settings too", press(AppShortcut.NewSnippet))
        app.waitFor(EditorTags.BODY)
    }

    /** The list appears after the first frame, when the library has been read. */
    @Test
    fun aStartWithAHardwareKeyboardFocusesTheFirstRow() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        app.start()
        app.waitFor(LibraryTags.LIST)
        val first = snapshot.entries.first { it.snippet.isPinned }.id
        waitForFocus(TestTags.row(first.toString()))
    }

    @Test
    fun aStartIntoTheSearchKeepsTheFocusThere() {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(false)
        app.start { incoming.offer(IncomingRequest.Search) }
        waitForFocus(TestTags.LIBRARY_SEARCH)
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_000)
        waitForFocus(TestTags.LIBRARY_SEARCH)
    }

    /** What no screen handles goes on to the system, which turns Esc into Back. */
    @Test
    fun aShortcutNobodyHandlesIsNotConsumed() {
        app.start()
        press(AppShortcut.Settings)
        app.waitFor(SettingsTags.SCREEN)
        rule.waitUntil(3_000) { rule.onAllNodes(hasTestTag(LibraryTags.SCREEN)).fetchSemanticsNodes().isEmpty() }
        assertFalse(press(AppShortcut.ReturnToList))
        assertFalse(press(AppShortcut.DeleteSnippet))
    }

    @Test
    fun escReturnsToTheSelectedRowAlsoWhenItIsScrolledAway() {
        app.size = DpSize(1280.dp, 500.dp)
        app.start()
        app.row(Demo.MEETING_ROOM).performClick()
        app.waitFor(EditorTags.SCREEN)
        rule.onNodeWithTag(EditorTags.NAME).performClick()
        app.waitForCount("9 snippets")
        press(AppShortcut.ReturnToList)
        waitForFocus(AppHarness.rowTag(Demo.MEETING_ROOM))

        app.row(Demo.QUICK_REPLY).performClick()
        rule.onNodeWithTag(EditorTags.NAME).performClick()
        press(AppShortcut.ReturnToList)
        waitForFocus(AppHarness.rowTag(Demo.QUICK_REPLY))
    }

    @Test
    fun deleteNeedsTheFocusOnARow() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.QUICK_REPLY).performClick()
        app.waitFor(EditorTags.SCREEN)
        rule.onNodeWithTag(EditorTags.NAME).performClick()
        press(AppShortcut.DeleteSnippet)
        assertTrue(DemoLibrary.id(Demo.QUICK_REPLY) in snapshot)
        press(AppShortcut.ReturnToList)
        waitForFocus(AppHarness.rowTag(Demo.QUICK_REPLY))
        press(AppShortcut.DeleteSnippet)
        rule.waitUntil(3_000) { DemoLibrary.id(Demo.QUICK_REPLY) !in snapshot }
    }

    @Test
    fun tabWalksTheFieldsAndTypesNothing() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.QUICK_REPLY).performClick()
        app.waitFor(EditorTags.SCREEN)
        val content = snapshot.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.snippet.content
        rule.onNodeWithTag(EditorTags.NAME).performClick()
        key(KeyEvent.KEYCODE_TAB)
        rule.onNodeWithTag(EditorTags.BODY).assertIsFocused()
        key(KeyEvent.KEYCODE_TAB)
        rule.onNodeWithTag(EditorTags.KEYWORD).assertIsFocused()
        key(KeyEvent.KEYCODE_TAB, KeyEvent.META_SHIFT_ON or KeyEvent.META_SHIFT_LEFT_ON)
        rule.onNodeWithTag(EditorTags.BODY).assertIsFocused()
        assertEquals(content, snapshot.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.snippet.content)
    }

    /** As in the keyword field and on iOS: Tab takes the completion first, and leaves when there is none. */
    @Test
    fun tabCompletesATag() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.QUICK_REPLY).performClick()
        app.waitFor(EditorTags.SCREEN)
        val input = EditorTags.TAGS + TestTags.Field.INPUT
        rule.onNodeWithTag(input).performTextInput("wo")
        app.waitFor(EditorTags.tagCompletion("work"))
        rule.onNodeWithTag(input).requestFocus()
        key(KeyEvent.KEYCODE_TAB)
        rule.waitUntil(3_000) { "work" in snapshot.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.snippet.tags }
        rule.onNodeWithTag(input).assertIsFocused()
        key(KeyEvent.KEYCODE_TAB)
        rule.onNodeWithTag(EditorTags.ENABLED).assertIsFocused()
        assertFalse("wo" in snapshot.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.snippet.tags)
    }

    @Test
    fun draggingTheResultsHidesTheKeyboard() {
        app.start()
        val keyboard = RecordingKeyboard()
        app.keyboard = keyboard
        rule.waitForIdle()
        rule.onNodeWithTag(TestTags.LIBRARY_SEARCH).performTextReplacement("e")
        rule.waitForIdle()
        keyboard.hides = 0
        rule.onNodeWithTag(LibraryTags.LIST).performTouchInput { click() }
        assertEquals("a tap leaves it", 0, keyboard.hides)
        rule.onNodeWithTag(LibraryTags.LIST).performTouchInput { swipeUp() }
        rule.waitUntil(3_000) { keyboard.hides > 0 }
    }

    @Test
    fun tabCompletesAKeywordFirst() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.QUICK_REPLY).performClick()
        app.waitFor(EditorTags.SCREEN)
        rule.onNodeWithTag(EditorTags.KEYWORD).performTextReplacement("atl")
        rule.onNodeWithTag(EditorTags.KEYWORD).requestFocus()
        key(KeyEvent.KEYCODE_TAB)
        rule.waitUntil(3_000) { snapshot.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.keyword.startsWith("atlas") }
        rule.onNodeWithTag(EditorTags.KEYWORD).assertIsFocused()
    }

    /** In two panes a click selects; Enter on the row copies, as on iPad. */
    @Test
    fun enterCopiesTheFocusedRowInTwoPanes() {
        app.size = AppHarness.TABLET
        app.start()
        app.clearClipboard()
        app.row(Demo.MEETING_ROOM).requestFocus()
        key(KeyEvent.KEYCODE_ENTER)
        rule.waitUntil(3_000) { app.clipboardText() == "https://meet.example.com/design-review" }
    }
}
