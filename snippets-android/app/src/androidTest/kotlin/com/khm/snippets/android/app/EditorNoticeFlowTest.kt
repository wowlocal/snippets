package com.khm.snippets.android.app

import android.graphics.Bitmap
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.DpSize
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.R
import com.khm.snippets.android.data.EditorNotice
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.fake.FakeSecureRecord
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.ui.components.SnackbarTiming
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.core.merge.LocalMerge
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** What the editor has to say about text that went elsewhere: on its banner, and on the next screen once it has gone. */
@RunWith(AndroidJUnit4::class)
class EditorNoticeFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)
    private val snippet = DemoLibrary.id(Demo.QUICK_REPLY)
    private val copy = LocalMerge.typedCopyId(snippet, TYPED)

    private fun onMain(block: () -> Unit) = InstrumentationRegistry.getInstrumentation().runOnMainSync(block)

    private fun openEditor(number: Int) {
        app.row(number)
        if (app.size == AppHarness.TABLET) {
            rule.onNodeWithTag(AppHarness.rowTag(number)).performClick()
        } else {
            rule.onNodeWithTag(AppHarness.rowTag(number) + TestTags.Row.EDIT, useUnmergedTree = true).performClick()
        }
        app.waitFor(EditorTags.SCREEN)
    }

    /** Typed, and not written yet. */
    private fun typeWhatCannotBeSaved() {
        openEditor(Demo.QUICK_REPLY)
        app.waitFor(EditorTags.BODY)
        onMain { app.container.fakes.controls.writeError = LibraryError.RecoveryRequired }
        rule.onNodeWithTag(EditorTags.BODY).performTextReplacement(TYPED)
        app.waitFor(EditorTags.SAVE_ERROR)
    }

    private fun secureElsewhere() = onMain {
        app.container.fakes.store.mutate {
            val moved = ordinary.removeAt(ordinaryIndex(snippet))
            secure[snippet] = FakeSecureRecord(moved.copy(content = ""), moved.content)
        }
        app.container.fakes.controls.writeError = null
    }

    private fun unseen() = app.container.settings.editorNotices.value

    // The editor has gone

    @Test
    fun aCopyMadeAfterLeavingIsToldWhereTheUserIsAndOpens() {
        app.start()
        typeWhatCannotBeSaved()
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
        secureElsewhere()
        // The editor's last save tries again after two seconds.
        rule.waitUntil(LONG) { unseen().isNotEmpty() }
        app.waitFor(TestTags.SNACKBAR_ACTION, LONG)
        rule.onNodeWithTag(TestTags.SNACKBAR, useUnmergedTree = true).assertTextEquals(app.context.getString(R.string.snackbar_kept_as_ordinary))
        saveScreenshot("snackbar-phone")
        assertEquals(listOf(EditorNotice.KeptAsOrdinary(copy)), unseen())
        rule.onNodeWithTag(TestTags.SNACKBAR_ACTION).performClick()
        rule.waitUntil(AppHarness.TIMEOUT) { rule.onAllNodes(hasTestTag(EditorTags.BODY) and hasText(TYPED)).fetchSemanticsNodes().isNotEmpty() }
        rule.waitUntil(AppHarness.TIMEOUT) { unseen().isEmpty() }
        app.waitUntilGone(TestTags.SNACKBAR)
    }

    /** The next editor says that a secure edit waits, and shows it to the owner only. */
    @Test
    fun theNextEditorHasTheSecureTextThatWaits() {
        val token = DemoLibrary.id(Demo.ATLAS_TOKEN)
        app.start()
        openEditor(Demo.ATLAS_TOKEN)
        rule.onNodeWithTag(TestTags.SECURE_REVEAL).performClick()
        app.waitFor(TestTags.SECURE_BODY)
        onMain { app.container.fakes.controls.bodyError = VaultError.WriteFailed }
        // Outside the semantics tree: key events reach it.
        rule.onNodeWithTag(TestTags.SECURE_BODY, useUnmergedTree = true).performClick()
        rule.waitForIdle()
        InstrumentationRegistry.getInstrumentation().sendStringSync("NEW")
        app.waitFor(EditorTags.SAVE_ERROR)
        rule.onNodeWithTag(TestTags.TOPBAR_BACK).performClick()
        app.waitUntilGone(EditorTags.SCREEN)
        onMain { app.container.appScope.launch { app.container.vault.lock(VaultLockCause.LeftApp) } }
        openEditor(Demo.ATLAS_TOKEN)
        app.waitFor(hasTestTag(EditorTags.SAVE_ERROR) and hasText(app.context.getString(R.string.editor_secure_edit_waits)))
        rule.onAllNodesWithTag(TestTags.SECURE_BODY, useUnmergedTree = true).assertCountEquals(0)
        onMain { app.container.fakes.controls.bodyError = null }
        rule.onNodeWithTag(TestTags.SECURE_REVEAL).performClick()
        app.waitFor(TestTags.SECURE_BODY)
        app.waitUntilGone(EditorTags.SAVE_ERROR)
        assertTrue("saved as the owner opened the vault", app.container.fakes.store.read { "NEW" in secure.getValue(token).body })
    }

    @Test
    fun whatCameWhileNoScreenWasThereIsToldAtTheNextStart() {
        app.start { runBlocking { settings.addEditorNotice(EditorNotice.SecureEditDropped) } }
        app.waitFor(TestTags.SNACKBAR)
        rule.onNodeWithTag(TestTags.SNACKBAR, useUnmergedTree = true).assertTextEquals(app.context.getString(R.string.editor_secure_edit_dropped))
        rule.waitUntil(LONG) { unseen().isEmpty() }
        app.waitUntilGone(TestTags.SNACKBAR)
    }

    /** Cut short by the snackbar of something the user did: that one first, then this again. */
    @Test
    fun anotherSnackbarDoesNotSwallowIt() {
        app.start { runBlocking { settings.addEditorNotice(EditorNotice.SecureEditDropped) } }
        val dropped = hasTestTag(TestTags.SNACKBAR) and hasText(app.context.getString(R.string.editor_secure_edit_dropped))
        app.waitFor(dropped)
        app.row(Demo.QUICK_REPLY)
        rule.onNodeWithTag(AppHarness.rowTag(Demo.QUICK_REPLY) + TestTags.Row.EDIT, useUnmergedTree = true).performClick()
        app.waitFor(EditorTags.SCREEN)
        rule.onNodeWithTag(EditorTags.MORE).performClick()
        rule.onNodeWithTag(TestTags.menuItem(EditorTags.ACTION_DELETE)).performClick()
        app.waitFor(TestTags.SNACKBAR_ACTION)
        assertEquals(listOf(EditorNotice.SecureEditDropped), unseen())
        // Snackbars go by the test's clock, which is slower than the wall's while a test waits.
        rule.mainClock.advanceTimeBy(SnackbarTiming.WITH_ACTION_MILLIS)
        app.waitFor(dropped, LONG)
        rule.waitUntil(LONG) { unseen().isEmpty() }
    }

    // The banner

    private fun showBanner(name: String, size: DpSize = AppHarness.PHONE, fontScale: Float = 1f, theme: ThemePreference = ThemePreference.Dark) {
        app.size = size
        app.fontScale = fontScale
        app.start { runBlocking { settings.setTheme(theme) } }
        typeWhatCannotBeSaved()
        secureElsewhere()
        app.waitFor(EditorTags.KEPT_AS_ORDINARY)
        app.waitUntilGone(EditorTags.SAVE_ERROR)
        saveScreenshot(name)
        val banner = rule.onNodeWithTag(EditorTags.KEPT_AS_ORDINARY).assertIsDisplayed()
        val message = app.context.getString(R.string.editor_kept_as_ordinary)
        banner.assertTextEquals(message)
        // A moment later than it is drawn: what TalkBack says about the field that has gone would cut it short.
        // That second is the test clock's, and a busy computer draws only a few of its frames in a real one.
        rule.mainClock.advanceTimeBy(1_000)
        rule.waitUntil("it is announced", AppHarness.TIMEOUT) {
            banner.fetchSemanticsNode().config.getOrNull(SemanticsProperties.LiveRegion) == LiveRegionMode.Assertive
        }
        banner.assertContentDescriptionEquals(message)
        assertTrue("read once", banner.fetchSemanticsNode().children.isEmpty())
        rule.waitUntil("its editor showed it", LONG) { unseen().isEmpty() }
    }

    @Test
    fun theBannerInTheLightTheme() = showBanner("banner-light", theme = ThemePreference.Light)

    @Test
    fun theBannerInTheDarkTheme() = showBanner("banner-dark")

    @Test
    fun theBannerAtTwiceTheTextSize() = showBanner("banner-dark-200", fontScale = 2f)

    @Test
    fun theBannerOnATablet() = showBanner("banner-dark-tablet", size = AppHarness.TABLET)

    @Test
    fun theBannerOnATabletAtTwiceTheTextSize() = showBanner("banner-light-tablet-200", size = AppHarness.TABLET, fontScale = 2f, theme = ThemePreference.Light)

    @Test
    fun theBannerOnALowWindowAtTwiceTheTextSize() = showBanner("banner-dark-landscape-200", size = AppHarness.PHONE_LANDSCAPE, fontScale = 2f)

    private fun saveScreenshot(name: String) {
        rule.waitForIdle()
        val bitmap = rule.onRoot().captureToImage().asAndroidBitmap()
        val directory = File(app.context.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        File(directory, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private companion object {
        const val TYPED = "typed here"
        const val LONG = 20_000L
    }
}
