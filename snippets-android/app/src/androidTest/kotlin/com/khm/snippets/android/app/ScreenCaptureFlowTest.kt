package com.khm.snippets.android.app

import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.feature.settings.SettingsTags
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.editRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Secret material is absent from the system's screenshots, and with them from recordings and Recents (DESIGN.md §11). */
@RunWith(AndroidJUnit4::class)
class ScreenCaptureFlowTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)

    private fun node(tag: String) = rule.onNodeWithTag(tag, useUnmergedTree = true)

    /** The window's flag reaches the compositor a moment after the content does. */
    private fun assertCaptured(tag: String, isCaptured: Boolean) {
        app.waitFor(tag)
        rule.waitUntil(15_000) { coloursOnScreenshot(node(tag).fetchSemanticsNode()).let { if (isCaptured) it > PLAIN else it <= PLAIN } }
    }

    private fun flag() = rule.runOnIdle { rule.activity.window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE != 0 }

    private fun openSecureSettings() {
        app.waitFor(LibraryTags.SCREEN)
        rule.runOnIdle { app.container.shortcuts.dispatch(AppShortcut.Settings) }
        app.waitFor(TestTags.settingsRow("secure"))
        node(TestTags.settingsRow("secure")).performScrollTo().performClick()
        app.waitFor(SettingsTags.SECURE)
    }

    @Test
    fun aRevealedBodyIsNotCaptured() {
        app.start()
        app.row(Demo.ATLAS_TOKEN)
        rule.onNodeWithTag(AppHarness.rowTag(Demo.ATLAS_TOKEN)).editRow()
        assertCaptured(TestTags.SECURE_PANEL, isCaptured = true)
        assertEquals(false, flag())
        node(TestTags.SECURE_REVEAL).performClick()
        assertCaptured(TestTags.SECURE_BODY, isCaptured = false)
        assertEquals(true, flag())
        // It is there for the user all the same.
        val drawn = node(TestTags.SECURE_PANEL).captureToImage().asAndroidBitmap()
        val pixels = IntArray(drawn.width * drawn.height).also { drawn.getPixels(it, 0, drawn.width, 0, 0, drawn.width, drawn.height) }
        assertTrue(pixels.toHashSet().size > PLAIN)
        node(TestTags.SECURE_LOCK).performClick()
        app.waitUntilGone(TestTags.SECURE_BODY)
        assertCaptured(TestTags.SECURE_PANEL, isCaptured = true)
        assertEquals(false, flag())
        assertTrue(rule.onNodeWithTag(EditorTags.SCREEN).fetchSemanticsNode().size.width > 0)
    }

    @Test
    fun aNewRecoveryKeyIsNotCaptured() {
        app.start { fakes.vault.setVault(exists = true, details = VaultDetails(hasRecoveryKey = false)) }
        openSecureSettings()
        assertCaptured(TestTags.settingsRow("add-recovery-key"), isCaptured = true)
        node(TestTags.settingsRow("add-recovery-key")).performScrollTo().performClick()
        assertCaptured(TestTags.SECRET_CODE, isCaptured = false)
        assertCaptured(TestTags.SECRET_HEADING, isCaptured = false)
        node(TestTags.SECRET_CLOSE).performClick()
        app.waitUntilGone(TestTags.SECRET_SCREEN)
        assertCaptured(TestTags.settingsRow("add-recovery-key"), isCaptured = true)
    }

    @Test
    fun aTypedRecoveryKeyIsNotCaptured() {
        app.start()
        openSecureSettings()
        node(TestTags.settingsRow("restore")).performScrollTo().performClick()
        assertCaptured(SettingsTags.RESTORE_FIELD, isCaptured = true)
        node(SettingsTags.RESTORE_FIELD).performTextInput("7k2m-9qxd")
        assertCaptured(SettingsTags.RESTORE_FIELD, isCaptured = false)
    }

    private companion object {
        /** A protected window is one colour; nothing the app draws has so few. */
        const val PLAIN = 1
    }
}
