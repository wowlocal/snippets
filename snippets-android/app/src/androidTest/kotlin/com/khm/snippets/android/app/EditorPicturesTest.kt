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
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.editRow
import org.junit.Rule
import org.junit.Test
import java.io.File

/**
 * Pictures of the editor for a person to look at: each tab, a locked secure snippet, a new one over the keyboard, the
 * largest text on a small phone, tablet. Dark or light as the device is set. They land in `screenshots/editor-…`.
 */
class EditorPicturesTest {
    @get:Rule val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule)

    private fun picture(name: String, bitmap: Bitmap = rule.onRoot().captureToImage().asAndroidBitmap()) {
        val mode = app.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val look = if (mode == Configuration.UI_MODE_NIGHT_YES) "dark" else "light"
        val folder = File(app.context.getExternalFilesDir(null), "screenshots/editor-$look").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun open(number: Int) {
        app.row(number)
        rule.onNodeWithTag(AppHarness.rowTag(number)).editRow()
        app.waitFor(EditorTags.SCREEN)
    }

    private fun details() {
        rule.onNodeWithTag(EditorTags.TAB_DETAILS).performClick()
        app.waitFor(EditorTags.SECURE)
        app.waitUntilGone(EditorTags.BODY)
    }

    @Test
    fun ordinary() {
        app.start()
        open(Demo.MEETING_NOTES)
        picture("content")
        rule.onNodeWithTag(EditorTags.PREVIEW_TOGGLE).performClick()
        app.waitFor(EditorTags.PREVIEW_TEXT)
        picture("content-preview")
        details()
        picture("details")
        rule.onNodeWithTag(EditorTags.KEYWORD).requestFocus()
        rule.waitForIdle()
        picture("details-focus")
    }

    @Test
    fun narrowPhone() {
        app.size = DpSize(360.dp, 740.dp)
        app.start()
        open(Demo.PROJECT_BRIEF)
        picture("narrow-content")
        details()
        picture("narrow-details")
    }

    @Test
    fun secureLocked() {
        app.start()
        open(Demo.ATLAS_TOKEN)
        app.waitFor(TestTags.SECURE_PANEL)
        picture("secure-locked")
    }

    /** The whole screen, as the keyboard is not part of the app. */
    @Test
    fun aNewSnippetWithTheKeyboard() {
        app.start()
        rule.onNodeWithTag(TestTags.LIBRARY_FAB).performClick()
        app.waitFor(EditorTags.BODY)
        rule.waitForIdle()
        Thread.sleep(1_500)
        picture("new", InstrumentationRegistry.getInstrumentation().uiAutomation.takeScreenshot())
    }

    @Test
    fun smallPhoneWithTheLargestText() {
        app.size = DpSize(360.dp, 640.dp)
        app.fontScale = 2f
        app.start()
        open(Demo.MEETING_NOTES)
        picture("small-large-text")
        details()
        picture("small-large-text-details")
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
