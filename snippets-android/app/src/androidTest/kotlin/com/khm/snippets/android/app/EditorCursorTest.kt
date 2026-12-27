package com.khm.snippets.android.app

import android.os.SystemClock
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.click
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextLayoutResult
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.ui.components.editRow
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/** Long texts in the editor: the cursor stays where it can be seen, and a letter costs no more than it did. */
@RunWith(AndroidJUnit4::class)
class EditorCursorTest {
    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    // The test says where the keyboard is.
    private val app = AppHarness(rule).apply { hasKeyboard = false }
    private val instrumentation = InstrumentationRegistry.getInstrumentation()

    private fun open(content: String) {
        app.start()
        instrumentation.runOnMainSync {
            app.container.fakes.store.mutate {
                val index = ordinaryIndex(DemoLibrary.id(Demo.QUICK_REPLY))
                ordinary[index] = ordinary[index].copy(content = content)
            }
        }
        app.row(Demo.QUICK_REPLY)
        rule.onNodeWithTag(AppHarness.rowTag(Demo.QUICK_REPLY)).editRow()
        app.waitFor(EditorTags.BODY)
    }

    private fun lines(count: Int) = (1..count).joinToString("\n") { "Line $it" }

    /** Of the screen: the handle of a cursor is a window, and a root, of its own. */
    private val height get() = rule.onNodeWithTag(EditorTags.SCREEN).fetchSemanticsNode().size.height

    private fun keyboard(share: Float) {
        val bottom = (height * share).toInt()
        instrumentation.runOnMainSync {
            val view = rule.activity.window.decorView
            val type = WindowInsetsCompat.Type.ime()
            val insets = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view)!!)
                .setInsets(type, Insets.of(0, 0, 0, bottom)).setVisible(type, bottom > 0).build()
            ViewCompat.dispatchApplyWindowInsets(view, insets)
        }
        rule.waitForIdle()
    }

    /** The cursor in the coordinates of the root. The field has the same space above and below its text. */
    private fun cursor(): Rect {
        val node = rule.onNodeWithTag(EditorTags.BODY).fetchSemanticsNode()
        val layouts = ArrayList<TextLayoutResult>()
        rule.runOnIdle { node.config[SemanticsActions.GetTextLayoutResult].action!!(layouts) }
        val layout = layouts.single()
        val top = node.positionInRoot.y + (node.size.height - layout.size.height) / 2f
        return layout.getCursorRect(node.config[SemanticsProperties.TextSelectionRange].end).translate(Offset(0f, top))
    }

    private fun assertCursorIsSeen(what: String, keyboardShare: Float) {
        rule.waitForIdle()
        val cursor = cursor()
        val top = rule.onNodeWithTag(EditorTags.MORE).fetchSemanticsNode().boundsInRoot.bottom
        assertTrue("$what: $cursor is not between $top and ${height * (1 - keyboardShare)}", cursor.top >= top && cursor.bottom <= height * (1 - keyboardShare) + 1)
    }

    private fun tapAt(share: Float) =
        rule.onRoot().performTouchInput { click(Offset(width / 2f, height * share)) }

    private fun key(code: Int) {
        val now = SystemClock.uptimeMillis()
        for (action in listOf(KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP)) instrumentation.sendKeySync(KeyEvent(now, now, action, code, 0))
        rule.waitForIdle()
    }

    @Test
    fun theKeyboardDoesNotCoverTheCursor() {
        open(lines(120))
        tapAt(0.8f)
        assertCursorIsSeen("tapped", 0f)
        keyboard(KEYBOARD)
        assertCursorIsSeen("keyboard", KEYBOARD)
    }

    @Test
    fun newLinesAboveTheKeyboardStayInView() {
        open(lines(120))
        tapAt(0.4f)
        keyboard(KEYBOARD)
        repeat(20) { key(KeyEvent.KEYCODE_ENTER) }
        assertCursorIsSeen("20 new lines", KEYBOARD)
        repeat(60) { key(KeyEvent.KEYCODE_DPAD_UP) }
        assertCursorIsSeen("60 lines up", KEYBOARD)
    }

    /** The numbers land beside the pictures. The limit is generous: it catches another order of magnitude only. */
    @Test
    fun typingInALongText() {
        open((1..3_000).joinToString("\n") { "Line $it with some words that are long enough to fill it" })
        val body = rule.onNodeWithTag(EditorTags.BODY)
        body.requestFocus()
        body.performTextInput("warm")
        val times = List(30) {
            val start = SystemClock.elapsedRealtimeNanos()
            body.performTextInput("x")
            rule.waitForIdle()
            (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        }.sorted()
        val folder = File(app.context.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        File(folder, "editor-typing.txt").writeText("a letter in 3000 lines: median %.0f ms, worst %.0f ms\n".format(times[15], times.last()))
        assertTrue("a letter takes ${times[15]} ms", times[15] < 2_000)
    }

    private companion object {
        /** The share of the screen a keyboard takes. */
        const val KEYBOARD = 0.4f
    }
}
