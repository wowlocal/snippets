package com.khm.snippets.android.ui.components

import android.os.SystemClock
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.input.InputModeManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.ui.theme.SnippetsTheme
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** The field without a box (components.md §11.5). Its place in the editor: `EditorPageTest` and `EditorCursorTest`. */
@RunWith(AndroidJUnit4::class)
class PageFieldTest {
    @get:Rule
    val rule = createComposeRule()

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private var value by mutableStateOf(TextFieldValue())
    private var isBoxed by mutableStateOf(false)

    @After
    fun touchAgain() = instrumentation.setInTouchMode(true)

    private fun show() = rule.setThemedContent {
        val viewport = remember { PageViewport() }
        // The box of the editor before: the same field, style and scrolling around it.
        if (isBoxed) {
            Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                LabeledField(
                    value = value,
                    onValueChange = { value = it },
                    caption = "Snippet",
                    tag = TAG,
                    singleLine = false,
                    textStyle = SnippetsTheme.typography.monoBody,
                )
            }
        } else {
            Column(Modifier.fillMaxSize().pageViewport(viewport).verticalScroll(rememberScrollState())) {
                PageField(
                    value = value,
                    onValueChange = { value = it },
                    description = "Snippet",
                    placeholder = "Snippet text",
                    textStyle = SnippetsTheme.typography.monoBody,
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    keyboardOptions = KeyboardOptions.Default,
                    tag = TAG,
                    viewport = viewport,
                )
            }
        }
    }

    /** Milliseconds from a letter to a drawn screen, the median of [LETTERS]. */
    private fun timeOfALetter(): Double {
        val field = rule.onNodeWithTag(TAG)
        field.requestFocus()
        repeat(3) { field.performTextInput("w") }
        rule.waitForIdle()
        return List(LETTERS) {
            val start = SystemClock.elapsedRealtimeNanos()
            field.performTextInput("x")
            rule.waitForIdle()
            (SystemClock.elapsedRealtimeNanos() - start) / 1e6
        }.sorted()[LETTERS / 2]
    }

    /** In turns, so that a machine that gets slower or faster changes both. */
    @Test
    fun typingInALongTextIsNotSlowerThanInABox() {
        val text = (1..1_200).joinToString("\n") { "Line $it with some words that are long enough to fill it" }
        value = TextFieldValue(text, TextRange(text.length))
        isBoxed = true
        show()
        val boxed = ArrayList<Double>()
        val open = ArrayList<Double>()
        repeat(3) {
            rule.runOnIdle { isBoxed = true }
            boxed += timeOfALetter()
            rule.runOnIdle { isBoxed = false }
            open += timeOfALetter()
        }
        val report = "a letter in 1200 lines: boxed %s ms, page %s ms".format(boxed.map { it.toInt() }, open.map { it.toInt() })
        val folder = File(instrumentation.targetContext.getExternalFilesDir(null), "screenshots").apply { mkdirs() }
        File(folder, "field-typing.txt").writeText(report + "\n")
        assertTrue(report, open.min() <= boxed.min() * 1.3)
    }

    @Test
    fun aLineShowsTheFocusOfAKeyboardOnly() {
        var primary = Color.Unspecified
        lateinit var inputMode: InputModeManager
        rule.setThemedContent {
            primary = MaterialTheme.colorScheme.primary
            inputMode = LocalInputModeManager.current
            PageField(
                value = TextFieldValue("Text"),
                onValueChange = {},
                description = "Snippet",
                placeholder = "",
                textStyle = SnippetsTheme.typography.monoBody,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                keyboardOptions = KeyboardOptions.Default,
                tag = TAG,
            )
        }
        fun lineColour(): Color {
            rule.waitForIdle()
            val pixels = rule.onNodeWithTag(TAG).captureToImage().toPixelMap()
            return pixels[with(rule.density) { 9.dp.roundToPx() }, 2]
        }
        /** The window hears of the mode some time after it is set. */
        fun focusIn(mode: InputMode) {
            instrumentation.setInTouchMode(mode == InputMode.Touch)
            rule.waitUntil(5_000) { inputMode.inputMode == mode }
            rule.onNodeWithTag(TAG).requestFocus()
            rule.onNodeWithTag(TAG).assertIsFocused()
        }
        focusIn(InputMode.Touch)
        assertTrue("touch", lineColour() != primary)
        focusIn(InputMode.Keyboard)
        assertEquals("keyboard", primary, lineColour())
    }

    private companion object {
        const val TAG = "page.field"
        const val LETTERS = 15
    }
}
