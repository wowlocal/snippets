package com.khm.snippets.android.app

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.Intent
import android.net.Uri
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.incoming.IncomingTags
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

/**
 * After a start from the launcher the search field has the focus and the keyboard is up; at any other time the app
 * leaves both alone (screens-library-editor.md §2.11). The real activity with the real keyboard.
 */
@RunWith(AndroidJUnit4::class)
class LaunchFocusTest {
    @get:Rule
    val rule = createEmptyComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private lateinit var container: AppContainer

    private fun fromLauncher() = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)

    private fun launch(intent: Intent = fromLauncher(), demo: Boolean = true): ActivityScenario<MainActivity> {
        instrumentation.setInTouchMode(true)
        instrumentation.runOnMainSync {
            container = AppContainer(application, hermetic = true)
            if (demo) container.fakes.seed(DemoLibrary.standard())
            application.replaceContainer(container)
        }
        return ActivityScenario.launch(intent.setClass(application, MainActivity::class.java))
    }

    private fun waitFor(tag: String) =
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty() }

    private fun waitUntilGone(tag: String) =
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty() }

    private val ActivityScenario<MainActivity>.hasKeyboard: Boolean
        get() {
            var isVisible = false
            onActivity { isVisible = ViewCompat.getRootWindowInsets(it.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
            return isVisible
        }

    private fun searchHasFocus() =
        rule.onAllNodes(hasTestTag(TestTags.LIBRARY_SEARCH) and isFocused(), useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isNotEmpty()

    private fun ActivityScenario<MainActivity>.waitForTheSearch() =
        rule.waitUntil("the search has the focus and the keyboard is up", TIMEOUT) { searchHasFocus() && hasKeyboard }

    private fun ActivityScenario<MainActivity>.waitUntilTheSearchIsClosed() =
        rule.waitUntil("the search is closed", TIMEOUT) { !searchHasFocus() && !hasKeyboard }

    /** A second in which nothing may come: what is being tested is that something does not happen. */
    private fun ActivityScenario<MainActivity>.assertNoSearchComes() {
        val end = System.currentTimeMillis() + 1_000
        while (System.currentTimeMillis() < end) {
            rule.waitForIdle()
            assertFalse("the search field took the focus", searchHasFocus())
            assertFalse("the keyboard came", hasKeyboard)
            Thread.sleep(50)
        }
    }

    private fun back() = instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)

    private fun perform(shortcut: AppShortcut) = instrumentation.runOnMainSync { assertTrue(container.shortcuts.dispatch(shortcut)) }

    private fun row(number: Int) = rule.onNodeWithTag(AppHarness.rowTag(number))

    private fun clipboard(): String? {
        var text: String? = null
        instrumentation.runOnMainSync {
            text = application.getSystemService(android.content.ClipboardManager::class.java).primaryClip?.getItemAt(0)?.text?.toString()
        }
        return text
    }

    // The launch

    /** More than once: a keyboard that is asked for too early only sometimes stays away. */
    @Test
    fun aStartFromTheLauncherOpensTheSearchWithTheKeyboard() {
        repeat(5) {
            launch().use { scenario ->
                scenario.waitForTheSearch()
                rule.onNodeWithTag(TestTags.LIBRARY_SEARCH_BACK).assertIsDisplayed()
                rule.onNodeWithTag(TestTags.LIBRARY_TAG_ROW).assertIsDisplayed()
                assertFalse(rule.showsLibraryTitle())
            }
        }
    }

    /** What accessibility services get: the hidden title row is not in it, with its More button. */
    @Test
    fun aScreenReaderFindsTheTitleRowOnlyWhileItShows() {
        fun nodes(): List<String> {
            val found = ArrayList<String>()
            fun visit(node: AccessibilityNodeInfo) {
                node.contentDescription?.let { found += it.toString() }
                node.text?.let { found += it.toString() }
                for (index in 0 until node.childCount) node.getChild(index)?.let(::visit)
            }
            instrumentation.uiAutomation.rootInActiveWindow?.let(::visit)
            return found
        }
        launch().use { scenario ->
            scenario.waitForTheSearch()
            rule.waitUntil("the open search is all there is on top", TIMEOUT) { nodes().let { "Clear search" in it && "Snippets" !in it && "More" !in it } }
            rule.onNodeWithTag(TestTags.LIBRARY_SEARCH_BACK).performClick()
            rule.waitUntil("the title and More are back", TIMEOUT) { nodes().let { "Clear search" !in it && "Snippets" in it && "More" in it } }
        }
    }

    @Test
    fun typingWorksAtOnce() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            rule.onNodeWithTag(TestTags.LIBRARY_SEARCH).performTextInput("brief")
            waitUntilGone(AppHarness.rowTag(Demo.MEETING_ROOM))
            waitFor(AppHarness.rowTag(Demo.PROJECT_BRIEF))
        }
    }

    @Test
    fun theFirstTapOnARowCopiesAndLeavesTheKeyboard() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            row(Demo.MEETING_ROOM).performClick()
            waitFor(AppHarness.rowTag(Demo.MEETING_ROOM) + TestTags.Row.COPIED)
            assertEquals("https://meet.example.com/design-review", clipboard())
            assertTrue(searchHasFocus() && scenario.hasKeyboard)
        }
    }

    @Test
    fun draggingTheListClosesTheSearch() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            rule.onNodeWithTag(LibraryTags.LIST).performTouchInput { swipeUp() }
            scenario.waitUntilTheSearchIsClosed()
        }
    }

    /** One Back for the keyboard and the search together, the next one leaves the app as before. */
    @Test
    fun backClosesTheSearchFirst() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            back()
            scenario.waitUntilTheSearchIsClosed()
            rule.waitUntil("the title is back", TIMEOUT) { rule.showsLibraryTitle() }
            assertEquals(Lifecycle.State.RESUMED, scenario.state)
            scenario.assertNoSearchComes()
            back()
            rule.waitUntil("the app was left", TIMEOUT) { scenario.state != Lifecycle.State.RESUMED }
        }
    }

    @Test
    fun theBackArrowClosesTheSearch() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            rule.onNodeWithTag(TestTags.LIBRARY_SEARCH_BACK).performClick()
            scenario.waitUntilTheSearchIsClosed()
            waitUntilGone(TestTags.LIBRARY_TAG_ROW)
        }
    }

    // Everything that is not a launch

    /** Without a snippet there is nothing to search: the first steps are what the screen is for. */
    @Test
    fun anEmptyLibraryKeepsItsFirstSteps() {
        launch(demo = false).use { scenario ->
            waitFor(LibraryTags.EMPTY_AREA + TestTags.Empty.TITLE)
            scenario.assertNoSearchComes()
            // The chance is over: the first snippet does not bring the keyboard later.
            instrumentation.runOnMainSync { container.fakes.seed(DemoLibrary.standard()) }
            waitFor(LibraryTags.LIST)
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun aRecreatedActivityLeavesTheKeyboardAway() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            scenario.recreate()
            waitFor(LibraryTags.LIST)
            rule.waitUntil("the keyboard of the window before is gone", TIMEOUT) { !scenario.hasKeyboard }
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun comingBackFromTheEditorOrSettingsLeavesTheKeyboardAway() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            perform(AppShortcut.Settings)
            waitFor(SettingsTags.SCREEN)
            rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
            waitFor(LibraryTags.LIST)
            waitUntilGone(SettingsTags.SCREEN)
            scenario.assertNoSearchComes()

            perform(AppShortcut.NewSnippet)
            waitFor(EditorTags.BODY)
            rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
            waitUntilGone(EditorTags.SCREEN)
            rule.waitUntil("the editor's keyboard is gone", TIMEOUT) { !scenario.hasKeyboard }
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun comingBackFromAnotherAppLeavesTheKeyboardAway() {
        launch().use { scenario ->
            scenario.waitForTheSearch()
            // Away and back through the launcher: the same activity, with a new intent.
            val home = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            application.startActivity(home)
            rule.waitUntil("the app was left", TIMEOUT) { scenario.state == Lifecycle.State.CREATED }
            application.startActivity(fromLauncher().setClass(application, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            rule.waitUntil("the app is back", TIMEOUT) { scenario.state == Lifecycle.State.RESUMED }
            waitFor(LibraryTags.LIST)
            rule.waitUntil("the search is over", TIMEOUT) { !searchHasFocus() }
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun aStartThatIsNotFromTheLauncherLeavesTheKeyboardAway() {
        launch(Intent()).use { scenario ->
            waitFor(LibraryTags.LIST)
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun aLinkLeavesTheKeyboardAway() {
        launch(Intent(Intent.ACTION_VIEW, Uri.parse("snippets://new?name=Linked&content=x"))).use { scenario ->
            waitFor(IncomingTags.DIALOG_LINK)
            rule.onNodeWithTag(TestTags.DIALOG_DISMISS).performClick()
            waitUntilGone(IncomingTags.DIALOG_LINK)
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun aShareOpensTheEditorAndNotTheSearch() {
        launch(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, "words")).use { scenario ->
            waitFor(EditorTags.SCREEN)
            rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
            waitUntilGone(EditorTags.SCREEN)
            rule.waitUntil("the editor's keyboard is gone", TIMEOUT) { !scenario.hasKeyboard }
            scenario.assertNoSearchComes()
        }
    }

    @Test
    fun theNewSnippetShortcutOpensTheEditorAndNotTheSearch() {
        launch(Intent(IncomingIntents.ACTION_NEW_SNIPPET)).use { scenario ->
            waitFor(EditorTags.BODY)
            assertFalse(searchHasFocus())
            rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
            waitUntilGone(EditorTags.SCREEN)
            rule.waitUntil("the editor's keyboard is gone", TIMEOUT) { !scenario.hasKeyboard }
            scenario.assertNoSearchComes()
        }
    }

    /** Focus moving by itself would take a TalkBack user away from what is being read. */
    @Test
    fun touchExplorationLeavesTheKeyboardAway() {
        val automation = instrumentation.uiAutomation
        val manager = application.getSystemService(AccessibilityManager::class.java)
        val before = automation.serviceInfo
        automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE }
        try {
            rule.waitUntil("touch exploration is on", TIMEOUT) { manager.isTouchExplorationEnabled }
            launch().use { scenario ->
                waitFor(LibraryTags.LIST)
                rule.onNodeWithTag(TestTags.LIBRARY_TITLE).assertIsDisplayed()
                scenario.assertNoSearchComes()
            }
        } finally {
            automation.serviceInfo = before.apply { flags = flags and AccessibilityServiceInfo.FLAG_REQUEST_TOUCH_EXPLORATION_MODE.inv() }
            rule.waitUntil("touch exploration is off", TIMEOUT) { !manager.isTouchExplorationEnabled }
        }
    }

    private companion object {
        const val TIMEOUT = 15_000L
    }
}
