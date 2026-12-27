package com.khm.snippets.android.app

import android.content.ClipboardManager
import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.SoftwareKeyboardController
import androidx.compose.ui.test.DeviceConfigurationOverride
import androidx.compose.ui.test.FontScale
import androidx.compose.ui.test.ForcedSize
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.then
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.feature.library.LaunchSearch
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.library.LibraryViewModel
import com.khm.snippets.android.platform.QrScanner
import com.khm.snippets.android.ui.components.TestTags
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay

/**
 * Runs the whole app UI ([SnippetsApp]) on a fresh [AppContainer] per test. The window size and
 * font scale are forced through [DeviceConfigurationOverride], so phone, tablet and rotation
 * cases never resize the emulator. Tests reach the fakes through [container].
 */
internal class AppHarness(private val rule: ComposeContentTestRule) {
    val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    lateinit var container: AppContainer
        private set

    /** The window the app gets; [PHONE] by default. Change it to rotate or resize. */
    var size: DpSize by mutableStateOf(PHONE)
    var fontScale: Float by mutableFloatStateOf(1f)

    /** Most tests do not start from the launcher: the search field takes the focus only when a test asks for it. */
    var launch = LaunchSearch(isWanted = false)

    /** Stands in for the on-screen keyboard's controller. */
    var keyboard: SoftwareKeyboardController? by mutableStateOf(null)

    /** Stands in for the device's vibration. */
    var haptics: HapticFeedback? = null

    /**
     * False keeps the device's keyboard away. It moves the screen when it comes and goes, which the test clock knows
     * nothing of: a click is then sent to where the button was, and hits nothing.
     */
    var hasKeyboard = true

    /** Ends when the tip about the first copy is due. */
    var swipeTipDelay: suspend () -> Unit = { delay(LibraryViewModel.SWIPE_TIP_DELAY_MILLIS) }

    /** False starts as with a hardware keyboard in use. The device keeps the mode of the test before. */
    var isTouch = true

    /** Builds the container on the main thread, lets [configure] seed the fakes, shows the app. */
    fun start(demo: Boolean = true, offer: SyncOffer = GIT_ONLY, scanner: QrScanner? = null, configure: AppContainer.() -> Unit = {}) {
        prepare(demo, offer, scanner, configure)
        rule.setContent { App() }
        rule.waitForIdle()
    }

    /** [start] without setting the content, for a test that composes [App] itself. */
    fun prepare(demo: Boolean = true, offer: SyncOffer = GIT_ONLY, scanner: QrScanner? = null, configure: AppContainer.() -> Unit = {}) {
        InstrumentationRegistry.getInstrumentation().setInTouchMode(isTouch)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            container = AppContainer(context, hermetic = true, offer = offer, scanner = scanner, swipeTipDelay = { swipeTipDelay() })
            if (demo) container.fakes.seed(DemoLibrary.standard())
            container.configure()
        }
    }

    @OptIn(ExperimentalComposeUiApi::class)
    @Composable
    fun App() {
        DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size) then DeviceConfigurationOverride.FontScale(fontScale)) {
            CompositionLocalProvider(
                LocalSoftwareKeyboardController provides (keyboard ?: LocalSoftwareKeyboardController.current),
                LocalHapticFeedback provides (haptics ?: LocalHapticFeedback.current),
            ) {
                if (hasKeyboard) {
                    SnippetsApp(container, launch)
                } else {
                    InterceptPlatformTextInput({ _, _ -> awaitCancellation() }) { SnippetsApp(container, launch) }
                }
            }
        }
    }

    fun waitFor(tag: String, timeoutMillis: Long = TIMEOUT) {
        rule.waitUntil(timeoutMillis) { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    fun waitUntilGone(tag: String, timeoutMillis: Long = TIMEOUT) {
        rule.waitUntil(timeoutMillis) { rule.onAllNodes(hasTestTag(tag), useUnmergedTree = true).fetchSemanticsNodes().isEmpty() }
    }

    fun waitFor(matcher: SemanticsMatcher, timeoutMillis: Long = TIMEOUT) {
        rule.waitUntil(timeoutMillis) { rule.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty() }
    }

    /** Scrolls the library list to a row and returns it. */
    fun row(number: Int): SemanticsNodeInteraction {
        val tag = rowTag(number)
        // While a pane is entering, its list can be merged into the transition's node for a frame.
        rule.waitUntil(TIMEOUT) { rule.onAllNodes(hasTestTag(LibraryTags.LIST)).fetchSemanticsNodes().isNotEmpty() }
        rule.onNodeWithTag(LibraryTags.LIST).performScrollToNode(hasTestTag(tag))
        return rule.onNodeWithTag(tag)
    }

    /** Waits until the count footer (at the end of the list, scrolled to) reads [text]. */
    fun waitForCount(text: String, timeoutMillis: Long = TIMEOUT) {
        rule.waitUntil(timeoutMillis) {
            try {
                rule.onNodeWithTag(LibraryTags.LIST).performScrollToNode(hasTestTag(TestTags.LIBRARY_COUNT))
                rule.onAllNodes(hasTestTag(TestTags.LIBRARY_COUNT) and hasText(text), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
            } catch (_: AssertionError) {
                false
            }
        }
    }

    /** Every tag is there while the search is open. */
    fun openSearch() {
        rule.onNodeWithTag(TestTags.LIBRARY_SEARCH).performClick()
        waitFor(TestTags.LIBRARY_SEARCH_BACK)
        rule.waitForIdle()
    }

    /** Opens the search when it is closed, scrolls the tag chip row to a chip and returns it. */
    fun chip(folded: String): SemanticsNodeInteraction {
        val tag = TestTags.tagChip(folded)
        if (rule.onAllNodes(hasTestTag(TestTags.LIBRARY_SEARCH_BACK)).fetchSemanticsNodes().isEmpty()) openSearch()
        rule.onNodeWithTag(TestTags.LIBRARY_TAG_ROW).performScrollToNode(hasTestTag(tag))
        return rule.onNodeWithTag(tag)
    }

    fun clipboardText(): String? {
        var text: String? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val manager = context.getSystemService(ClipboardManager::class.java)
            text = manager.primaryClip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text?.toString()
        }
        return text
    }

    fun clearClipboard() {
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            context.getSystemService(ClipboardManager::class.java).clearPrimaryClip()
        }
    }

    companion object {
        val PHONE = DpSize(411.dp, 891.dp)
        val PHONE_LANDSCAPE = DpSize(891.dp, 411.dp)
        val TABLET = DpSize(1280.dp, 800.dp)
        /** Only a failing test waits this long. A busy computer has needed six seconds for one step. */
        const val TIMEOUT = 15_000L
        val GIT_ONLY = SyncOffer(hasICloud = false, hasSnippetsCloud = false)

        /** `library.row.<id>` of demo entry [number] (see [DemoLibrary]). */
        fun rowTag(number: Int): String = TestTags.row(DemoLibrary.id(number).toString())
    }
}

/**
 * Whether the title row shows. It is kept ready above the search bar and not placed while it is hidden, which takes
 * it from the screen, the focus and screen readers, but not from the test's tree.
 */
internal fun ComposeTestRule.showsLibraryTitle(): Boolean =
    onAllNodes(hasTestTag(TestTags.LIBRARY_TITLE)).fetchSemanticsNodes(atLeastOneRootRequired = false).any { it.layoutInfo.isPlaced }

/** Counts instead of touching the emulator's keyboard, which a hardware keyboard may keep away. */
internal class RecordingKeyboard : SoftwareKeyboardController {
    var hides = 0
    override fun show() = Unit
    override fun hide() {
        hides += 1
    }
}

/** Demo entries by number, as [DemoLibrary] defines them. */
internal object Demo {
    const val MEETING_ROOM = 1
    const val PROJECT_BRIEF = 2
    const val MEETING_NOTES = 3
    const val ATLAS_TOKEN = 4
    const val QUICK_REPLY = 5
    const val TRAVEL = 6
    const val TEAM_DASHBOARD = 9
}
