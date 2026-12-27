package com.khm.snippets.android.app

import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextInputSelection
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.assertTouchTarget
import com.khm.snippets.android.ui.components.editRow
import com.khm.snippets.android.ui.components.textLayouts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The editor as a page (screens-library-editor.md §6): tabs in the bar, the name as a heading, the text without a box. */
@RunWith(AndroidJUnit4::class)
class EditorPageTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply { hasKeyboard = false }

    private fun content(number: Int) = app.container.library.snapshot.value.entry(DemoLibrary.id(number))!!.snippet

    private fun open(number: Int) {
        app.row(number)
        rule.onNodeWithTag(AppHarness.rowTag(number)).editRow()
        app.waitFor(EditorTags.SCREEN)
    }

    private fun toDetails() {
        rule.onNodeWithTag(EditorTags.TAB_DETAILS).performClick()
        app.waitUntilGone(EditorTags.BODY)
    }

    private fun node(tag: String): SemanticsNode = rule.onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
    private fun bounds(tag: String): Rect = node(tag).boundsInRoot
    private fun selection(tag: String): TextRange = node(tag).config[SemanticsProperties.TextSelectionRange]

    private fun key(code: Int) {
        InstrumentationRegistry.getInstrumentation().sendKeyDownUpSync(code)
        rule.waitForIdle()
    }

    @Test
    fun theTextFillsThePageAndATapUnderItPutsTheCursorIntoIt() {
        app.start()
        open(Demo.QUICK_REPLY)
        val page = bounds(EditorTags.SCREEN)
        val body = bounds(EditorTags.BODY)
        val footer = bounds(EditorTags.FOOTER)
        assertEquals("from edge to edge", page.width, body.width, 1f)
        assertTrue("$body leaves room above $footer", footer.top - body.bottom < 48 * rule.density.density)
        assertTrue("$footer ends the page $page", page.bottom - footer.bottom < 96 * rule.density.density)
        rule.onNodeWithTag(EditorTags.BODY).performTextInputSelection(TextRange(0))
        rule.onRoot().performTouchInput { click(Offset(body.right - 4f, body.bottom - 20f)) }
        rule.onNodeWithTag(EditorTags.BODY).assertIsFocused()
        assertEquals(TextRange(content(Demo.QUICK_REPLY).content.length), selection(EditorTags.BODY))
    }

    @Test
    fun theTabsStandInTheBarWhenTheyFit() {
        app.size = DpSize(360.dp, 740.dp)
        app.start()
        open(Demo.QUICK_REPLY)
        val back = bounds(TestTags.TOPBAR_BACK)
        val content = bounds(EditorTags.TAB_CONTENT)
        val details = bounds(EditorTags.TAB_DETAILS)
        val copy = bounds(EditorTags.COPY)
        assertTrue("$back $content $details $copy", back.right <= content.left && content.right <= details.left && details.right <= copy.left)
        assertEquals("one row", back.center.y, content.center.y, 2f)
        for (tag in listOf(EditorTags.TAB_CONTENT, EditorTags.TAB_DETAILS)) {
            rule.assertTouchTarget(node(tag), tag)
            rule.onNodeWithTag(tag).assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Tab))
        }
        rule.onNodeWithTag(EditorTags.TAB_CONTENT).assertIsSelected()
        toDetails()
        rule.onNodeWithTag(EditorTags.TAB_DETAILS).assertIsSelected()
        assertEquals("a selection moves nothing", details, bounds(EditorTags.TAB_DETAILS))
        assertEquals("nor the name", content.left, bounds(EditorTags.TAB_CONTENT).left)
    }

    @Test
    fun theTabsGetARowOfTheirOwnWhenTheyDoNotFit() {
        app.size = DpSize(280.dp, 640.dp)
        app.start()
        open(Demo.QUICK_REPLY)
        fun isUnderTheBar() = bounds(EditorTags.TAB_CONTENT).top >= bounds(TestTags.TOPBAR_BACK).bottom
        assertTrue("too narrow", isUnderTheBar())
        rule.runOnIdle { app.size = AppHarness.PHONE }
        rule.waitForIdle()
        assertTrue("wide enough", !isUnderTheBar())
        rule.runOnIdle { app.fontScale = 1.4f }
        rule.waitForIdle()
        assertTrue("large text", isUnderTheBar())
        for (tag in listOf(EditorTags.TAB_CONTENT, EditorTags.TAB_DETAILS)) rule.assertTouchTarget(node(tag), tag)
    }

    /** One heading for both tabs: it does not move, and keeps the focus and what is typed. */
    @Test
    fun theNameStaysWhenTheTabChanges() {
        app.start()
        open(Demo.QUICK_REPLY)
        val name = rule.onNodeWithTag(EditorTags.NAME)
        name.assertContentDescriptionEquals("Name")
        rule.onNodeWithTag(EditorTags.BODY).assertContentDescriptionEquals("Snippet")
        name.requestFocus()
        name.performTextInputSelection(TextRange(2))
        val before = bounds(EditorTags.NAME)
        toDetails()
        assertEquals(before, bounds(EditorTags.NAME))
        name.assertIsFocused()
        assertEquals(TextRange(2), selection(EditorTags.NAME))
        name.performImeAction()
        rule.onNodeWithTag(EditorTags.KEYWORD).assertIsFocused()
    }

    @Test
    fun aLongNameWrapsAndEnterGoesOnToTheText() {
        app.start()
        open(Demo.QUICK_REPLY)
        val short = bounds(EditorTags.NAME).height
        assertTrue("$short", short >= 48 * rule.density.density - 1)
        val name = rule.onNodeWithTag(EditorTags.NAME)
        name.performTextReplacement("A name that is far too long for a single line of a phone")
        rule.waitForIdle()
        assertTrue(bounds(EditorTags.NAME).height > short)
        name.performTextReplacement("A name that is far too long ".repeat(9))
        rule.waitForIdle()
        assertEquals("three lines", short + 2 * with(rule.density) { 30.dp.toPx() * fontScale }, bounds(EditorTags.NAME).height, 3f)
        name.performTextReplacement("Reply")
        val text = content(Demo.QUICK_REPLY).content
        name.requestFocus()
        key(KeyEvent.KEYCODE_ENTER)
        rule.onNodeWithTag(EditorTags.BODY).assertIsFocused()
        rule.waitUntil(AppHarness.TIMEOUT) { content(Demo.QUICK_REPLY).name == "Reply" }
        assertEquals("Enter typed nothing", text, content(Demo.QUICK_REPLY).content)
    }

    @Test
    fun theFieldsStartTheirTextsAtTheSameEdge() {
        app.start()
        open(Demo.QUICK_REPLY)
        toDetails()
        val keyword = bounds(EditorTags.KEYWORD)
        val tags = bounds(EditorTags.TAGS)
        assertEquals(keyword.left, tags.left, 0.5f)
        assertEquals(keyword.right, tags.right, 0.5f)
        val inset = 16 * rule.density.density
        rule.onNodeWithTag(EditorTags.TAGS + TestTags.Field.INPUT).performTextInput("alpha,")
        app.waitFor(TestTags.editorTag("alpha"))
        assertEquals(tags.left + inset, bounds(TestTags.editorTag("alpha")).left, 1f)
        // The prefix is the first text of the keyword field.
        val prefix = rule.onNode(hasText("\\") and SemanticsMatcher.keyNotDefined(SemanticsProperties.EditableText), useUnmergedTree = true).fetchSemanticsNode()
        assertEquals(keyword.left + inset, prefix.boundsInRoot.left, 1f)
        assertTrue("${keyword.height}", keyword.height >= 52 * rule.density.density - 1)
    }

    @Test
    fun anEmptyDraftHasNoFooter() {
        app.start()
        rule.onNodeWithTag(TestTags.LIBRARY_FAB).performClick()
        rule.waitUntil(AppHarness.TIMEOUT) { rule.onAllNodes(hasTestTag(EditorTags.BODY) and isFocused()).fetchSemanticsNodes().isNotEmpty() }
        assertEquals(0, rule.onAllNodesWithTag(EditorTags.FOOTER).fetchSemanticsNodes().size)
        rule.onNodeWithTag(EditorTags.NAME).assertTextEquals("Name", "")
        rule.onNodeWithTag(EditorTags.BODY).performTextInput("a")
        app.waitFor(EditorTags.FOOTER)
        val year = java.time.LocalDate.now().year.toString()
        val footer = node(EditorTags.FOOTER).config.getOrNull(SemanticsProperties.Text).toString()
        assertTrue(footer, "Saved" in footer && year !in footer)
    }

    @Test
    fun turningThePhoneKeepsTheCursorOfTheText() {
        app.start()
        open(Demo.MEETING_NOTES)
        rule.onNodeWithTag(EditorTags.BODY).requestFocus()
        rule.onNodeWithTag(EditorTags.BODY).performTextInputSelection(TextRange(3, 7))
        rule.runOnIdle { app.size = AppHarness.PHONE_LANDSCAPE }
        rule.waitForIdle()
        assertEquals(TextRange(3, 7), selection(EditorTags.BODY))
        rule.onNodeWithTag(EditorTags.BODY).assertIsFocused()
        assertEquals(1, node(EditorTags.BODY).textLayouts().size)
    }
}
