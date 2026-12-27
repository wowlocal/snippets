package com.khm.snippets.android.app

import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.incoming.IncomingTags
import com.khm.snippets.android.feature.library.LaunchSearch
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.ui.components.TestTags
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The launch focus in windows of every shape, and what takes the chance away before it is used. The activity: [LaunchFocusTest]. */
@RunWith(AndroidJUnit4::class)
class LaunchSearchTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply {
        launch = LaunchSearch(isWanted = true)
        hasKeyboard = false
    }

    private fun searchHasFocus() =
        rule.onAllNodes(hasTestTag(TestTags.LIBRARY_SEARCH) and isFocused(), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()

    private fun waitForTheSearch() = rule.waitUntil(AppHarness.TIMEOUT) { searchHasFocus() }

    private fun assertNoSearchComes() {
        rule.waitForIdle()
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitForIdle()
        assertFalse(searchHasFocus())
        assertFalse(app.launch.isPending)
    }

    @Test
    fun twoPanesOpenTheSearchOfTheListAndNoSnippet() {
        app.size = AppHarness.TABLET
        app.start()
        waitForTheSearch()
        assertFalse(app.launch.isPending)
        app.chip("work").assertIsDisplayed()
        rule.onAllNodesWithTag(EditorTags.SCREEN).assertCountEquals(0)
        // Choosing a snippet ends the search: the keyboard would cover it.
        app.row(Demo.PROJECT_BRIEF).performClick()
        app.waitFor(EditorTags.SCREEN)
        rule.waitUntil(AppHarness.TIMEOUT) { !searchHasFocus() }
        rule.waitUntil(AppHarness.TIMEOUT) { rule.showsLibraryTitle() }
    }

    @Test
    fun aShortWindowOpensTheSearchToo() {
        app.size = AppHarness.PHONE_LANDSCAPE
        app.start()
        waitForTheSearch()
    }

    /** The title row does not show for a moment and leave: the first picture is the one that stays. */
    @Test
    fun theFirstFrameWithRowsIsTheOpenSearch() {
        rule.mainClock.autoAdvance = false
        app.prepare()
        rule.setContent { app.App() }
        var frames = 0
        while (rule.onAllNodesWithTag(LibraryTags.LIST).fetchSemanticsNodes().isEmpty()) {
            check(frames++ < 1_000)
            assertFalse(rule.showsLibraryTitle())
            rule.mainClock.advanceTimeByFrame()
        }
        assertFalse(rule.showsLibraryTitle())
        rule.onNodeWithTag(TestTags.LIBRARY_SEARCH_BACK).assertIsDisplayed()
        val before = rule.onNodeWithTag(LibraryTags.LIST).fetchSemanticsNode().positionInRoot.y
        rule.mainClock.autoAdvance = true
        waitForTheSearch()
        rule.waitForIdle()
        assertTrue(before == rule.onNodeWithTag(LibraryTags.LIST).fetchSemanticsNode().positionInRoot.y)
    }

    @Test
    fun aRequestFromOutsideTakesTheChance() {
        app.start { incoming.offer(IncomingRequest.NewSnippet) }
        app.waitFor(EditorTags.BODY)
        rule.waitUntil(AppHarness.TIMEOUT) { !app.launch.isPending }
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
        app.waitUntilGone(EditorTags.SCREEN)
        assertNoSearchComes()
    }

    @Test
    fun aDialogOverTheLibraryTakesTheFocusForGood() {
        app.start { incoming.offer(IncomingRequest.Link("snippets://new?name=Linked&content=x")) }
        app.waitFor(IncomingTags.DIALOG_LINK)
        rule.waitUntil(AppHarness.TIMEOUT) { !searchHasFocus() }
        rule.onNodeWithTag(TestTags.DIALOG_DISMISS).performClick()
        app.waitUntilGone(IncomingTags.DIALOG_LINK)
        assertNoSearchComes()
    }

    @Test
    fun anEmptyLibraryDoesNotOpenTheSearch() {
        app.start(demo = false)
        app.waitFor("library.empty.title")
        rule.onNodeWithTag(TestTags.LIBRARY_TITLE).assertIsDisplayed()
        assertNoSearchComes()
    }

    /** A keyboard may show the start of the clip above its keys, although the clip is marked sensitive. */
    @Test
    fun aCopiedSecretKeepsTheKeyboardAway() {
        app.start { clipboard.copySecure("Atlas API token", "sk-example") }
        app.waitFor(TestTags.COUNTDOWN_ROW)
        assertNoSearchComes()
        rule.runOnUiThread { app.container.clipboard.clearSecureNow() }
    }
}
