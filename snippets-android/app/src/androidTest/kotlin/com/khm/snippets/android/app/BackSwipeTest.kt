package com.khm.snippets.android.app

import android.content.res.Configuration
import android.graphics.Bitmap
import androidx.activity.BackEventCompat
import androidx.activity.ComponentActivity
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.feature.library.LibraryTags
import com.khm.snippets.android.ui.components.editRow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** The swipe back (DESIGN.md §9): the editor goes with the finger, the library comes from below it. Pictures land in `screenshots/back-…`. */
@RunWith(AndroidJUnit4::class)
class BackSwipeTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()
    private val app = AppHarness(rule).apply { hasKeyboard = false }

    private val back get() = rule.activity.onBackPressedDispatcher
    private fun left(tag: String) = rule.onNodeWithTag(tag).fetchSemanticsNode().positionInRoot.x
    private val width get() = rule.onRoot().fetchSemanticsNode().size.width.toFloat()

    private fun openEditor() {
        app.start()
        app.row(Demo.MEETING_NOTES)
        rule.onNodeWithTag(AppHarness.rowTag(Demo.MEETING_NOTES)).editRow()
        app.waitFor(EditorTags.SCREEN)
        rule.waitForIdle()
    }

    private fun event(progress: Float, edge: Int) = BackEventCompat(progress * width, 500f, progress, edge)

    private fun swipeTo(progress: Float, edge: Int = BackEventCompat.EDGE_LEFT) {
        val start = event(0f, edge)
        val end = event(progress, edge)
        rule.runOnUiThread { back.dispatchOnBackStarted(start) }
        rule.waitForIdle()
        rule.runOnUiThread { back.dispatchOnBackProgressed(end) }
        rule.waitForIdle()
    }

    private fun picture(name: String) {
        val night = app.context.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
        val folder = File(app.context.getExternalFilesDir(null), "screenshots/back-${if (night) "dark" else "light"}").apply { mkdirs() }
        File(folder, "$name.png").outputStream().use { rule.onRoot().captureToImage().asAndroidBitmap().compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun theEditorGoesWithTheFinger() {
        openEditor()
        assertEquals(0f, left(EditorTags.SCREEN), 1f)
        for (progress in listOf(0.15f, 0.5f, 0.8f)) {
            swipeTo(progress)
            assertEquals("editor at $progress", width * progress, left(EditorTags.SCREEN), 3f)
            assertEquals("library at $progress", -width / 4 * (1 - progress), left(LibraryTags.SCREEN), 3f)
            picture("left-${(progress * 100).toInt()}")
        }
    }

    @Test
    fun fromTheRightEdgeItGoesToTheLeft() {
        openEditor()
        swipeTo(0.5f, BackEventCompat.EDGE_RIGHT)
        assertEquals(-width / 2, left(EditorTags.SCREEN), 3f)
        assertTrue(left(LibraryTags.SCREEN) > 0)
        picture("right-50")
    }

    @Test
    fun aSwipeGivenUpLeavesTheEditorWhereItWas() {
        openEditor()
        swipeTo(0.4f)
        rule.runOnUiThread { back.dispatchOnBackCancelled() }
        rule.waitForIdle()
        assertEquals(0f, left(EditorTags.SCREEN), 1f)
        rule.onAllNodesWithTag(LibraryTags.SCREEN).assertCountEquals(0)
    }

    @Test
    fun aFinishedSwipeEndsInTheLibrary() {
        openEditor()
        swipeTo(0.4f)
        rule.runOnUiThread { back.onBackPressed() }
        app.waitUntilGone(EditorTags.SCREEN)
        rule.waitForIdle()
        assertEquals(0f, left(LibraryTags.SCREEN), 1f)
    }
}
