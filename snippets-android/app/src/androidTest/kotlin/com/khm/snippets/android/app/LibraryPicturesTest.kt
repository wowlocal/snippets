package com.khm.snippets.android.app

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeUp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.data.DeletionReview
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.library.LaunchSearch
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.ui.components.TestTags
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the library for a person to look at: phone, small phone with the largest text, tablet.
 * Dark or light as the device is set. They land in `screenshots/library-…`.
 */
class LibraryPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)

    /** @param ofDevice The whole screen, with the windows over the app: a menu, the keyboard. */
    private fun picture(name: String, ofDevice: Boolean = false) {
        val mode = app.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val look = if (mode == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
        val folder = File(app.context.getExternalFilesDir(null), "screenshots/library-$look").apply { mkdirs() }
        val bitmap = if (ofDevice) {
            InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot()
        } else {
            rule.onRoot().captureToImage().asAndroidBitmap()
        }
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun phone() {
        app.start()
        app.row(Demo.MEETING_ROOM)
        picture("phone")
        app.row(Demo.QUICK_REPLY).performClick()
        rule.mainClock.autoAdvance = false
        rule.mainClock.advanceTimeBy(400)
        picture("copied")
        rule.mainClock.autoAdvance = true
    }

    @Test
    fun smallPhoneWithTheLargestText() {
        app.size = DpSize(360.dp, 640.dp)
        app.fontScale = 2f
        app.start()
        app.row(Demo.MEETING_ROOM)
        picture("small-large-text")
    }

    @Test
    fun launchedFromTheLauncher() {
        app.launch = LaunchSearch(isWanted = true)
        app.start()
        rule.waitUntil(AppHarness.TIMEOUT) {
            rule.runOnIdle { ViewCompat.getRootWindowInsets(rule.activity.window.decorView)?.isVisible(WindowInsetsCompat.Type.ime()) == true }
        }
        // The keyboard says that it is there when it begins to come.
        Thread.sleep(1_000)
        picture("launch", ofDevice = true)
    }

    /** Without the device's keyboard, which is not in the picture anyway. */
    @Test
    fun searchOpen() {
        app.hasKeyboard = false
        app.start()
        app.openSearch()
        picture("search-open")
        rule.onNodeWithTag(TestTags.LIBRARY_SEARCH).performTextInput("me")
        rule.waitForIdle()
        picture("search-typed")
    }

    @Test
    fun filtered() {
        app.hasKeyboard = false
        app.start()
        app.chip("work").performClick()
        app.chip("links").performClick()
        picture("filters-search-open")
        rule.onNodeWithTag(TestTags.LIBRARY_SEARCH_BACK).performClick()
        app.waitFor(TestTags.LIBRARY_FILTER_CLEAR)
        rule.waitForIdle()
        picture("filtered")
    }

    private fun startStopped() = app.start {
        fakes.sync.setStatus(
            SyncStatus(
                isEnabled = true, provider = SyncProvider.Git("github.com/example/snippets", "main"),
                state = SyncState.Halted(SyncHaltReason.MassDeletion, DeletionReview(8, 12, 4, 5)), hasFetchedLibrary = true,
                recoveryAction = SyncRecoveryAction.ApplyRemoteDeletions,
            ),
        )
    }

    private fun copySecure() {
        app.row(Demo.ATLAS_TOKEN).performClick()
        app.waitFor(TestTags.COUNTDOWN_ROW)
        rule.onNodeWithTag(LibraryTags.LIST).performScrollToIndex(0)
        app.waitUntilGone(AppHarness.rowTag(Demo.ATLAS_TOKEN) + TestTags.Row.COPIED)
        rule.waitForIdle()
    }

    @Test
    fun countdownAndSyncStopped() {
        startStopped()
        copySecure()
        picture("countdown-sync-stopped")
    }

    @Test
    fun countdownAndSyncStoppedWithTheLargestText() {
        app.size = DpSize(360.dp, 1_100.dp)
        app.fontScale = 2f
        startStopped()
        copySecure()
        picture("countdown-sync-stopped-large-text")
    }

    @Test
    fun scrolledAndMenu() {
        app.start()
        rule.onNodeWithTag(TestTags.LIBRARY_MORE).performClick()
        rule.waitForIdle()
        picture("menu", ofDevice = true)
        rule.onNodeWithTag(TestTags.menuItem("settings")).performClick()
        app.waitFor(TestTags.TOPBAR_BACK)
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
        app.waitUntilGone(TestTags.TOPBAR_BACK)
        rule.onNodeWithTag(LibraryTags.LIST).performTouchInput { swipeUp() }
        rule.waitForIdle()
        picture("scrolled")
    }

    @Test
    fun landscape() {
        app.size = AppHarness.PHONE_LANDSCAPE
        app.start()
        picture("landscape")
    }

    @Test
    fun tablet() {
        app.size = AppHarness.TABLET
        app.start()
        app.row(Demo.MEETING_NOTES).performClick()
        app.waitFor(EditorTags.PREVIEW_TEXT)
        picture("tablet")
    }
}
