package com.khm.snippets.android.ui.components

import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.ExtractedTextRequest
import android.view.inputmethod.InputConnection
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.runtime.currentRecomposeScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.khm.snippets.android.ui.theme.SnippetsTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.lang.ref.WeakReference

/**
 * The app is stopped between a letter and its frame: Compose goes on composing, but `withFrameNanos` waits until the
 * app is back. Without a compose rule, which has a clock of its own; the lifecycle is the test's, so that the stop
 * comes in the same frame.
 */
@RunWith(AndroidJUnit4::class)
class SteadyTextFieldBehindTheAppTest {
    private class Owner : LifecycleOwner {
        override val lifecycle = LifecycleRegistry(this)
    }

    private var text by mutableStateOf("")
    private var isThere by mutableStateOf(true)
    private val focus = FocusRequester()
    private val owner = Owner()
    private lateinit var composeView: ComposeView
    private var typing: WeakReference<Typing<String>>? = null

    private fun withField(block: (ActivityScenario<ComponentActivity>) -> Unit) {
        ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
            scenario.onActivity { activity ->
                owner.lifecycle.currentState = Lifecycle.State.RESUMED
                composeView = ComposeView(activity).apply {
                    setViewTreeLifecycleOwner(owner)
                    setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                    setContent {
                        SnippetsTheme {
                            BoxWithConstraints {
                                if (isThere) {
                                    typing = WeakReference(rememberTyping<String>(currentRecomposeScope))
                                    LabeledField(text, { text = it }, caption = "Name in $maxWidth", modifier = Modifier.focusRequester(focus), tag = "field")
                                }
                            }
                        }
                    }
                }
                activity.setContentView(composeView, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }
            Thread.sleep(500)
            scenario.onActivity { focus.requestFocus() }
            Thread.sleep(500)
            block(scenario)
        }
    }

    private fun connection(): InputConnection {
        fun find(view: View): InputConnection? =
            view.onCreateInputConnection(EditorInfo()) ?: (view as? ViewGroup)?.let { group -> (0 until group.childCount).firstNotNullOfOrNull { find(group.getChildAt(it)) } }
        return checkNotNull(find(composeView)) { "no field has the focus" }
    }

    /**
     * The device's keyboard marks the word at the caret as its own, and a commit replaces a marked word: so none may be
     * marked. On the main thread and right before the test types, or the keyboard marks it again.
     */
    private fun type(letters: String) {
        connection().finishComposingText()
        connection().commitText(letters, 1)
    }

    private fun shownText() = connection().getExtractedText(ExtractedTextRequest(), 0).text.toString()

    /** The caller has emptied the field as the app went: nothing of it is shown or held behind the app. */
    @Test
    fun textThatTheCallerTookAwayIsNotShownBehindTheApp() = withField { scenario ->
        scenario.onActivity {
            type("fictional")
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            text = ""
        }
        Thread.sleep(1_000)
        scenario.onActivity { assertEquals("", shownText()) }
    }

    @Test
    fun theFieldWorksAgainWhenTheAppIsBack() = withField { scenario ->
        scenario.onActivity {
            type("a")
            owner.lifecycle.currentState = Lifecycle.State.CREATED
        }
        Thread.sleep(500)
        scenario.onActivity {
            assertEquals("a", text)
            assertEquals("a", shownText())
            text = "other "
        }
        Thread.sleep(500)
        scenario.onActivity {
            assertEquals("other ", shownText())
            owner.lifecycle.currentState = Lifecycle.State.RESUMED
        }
        Thread.sleep(500)
        scenario.onActivity {
            connection().setSelection(6, 6)
            type("b")
        }
        Thread.sleep(500)
        scenario.onActivity {
            assertEquals("other b", text)
            assertEquals("other b", shownText())
        }
    }

    /** The clock that stands still keeps no field that has gone, nor what was typed into it. */
    @Test
    fun aFieldThatGoesBehindTheAppIsNotHeldByTheClock() = withField { scenario ->
        scenario.onActivity {
            typing!!.get()!!.onTyped("fictional", "")
            owner.lifecycle.currentState = Lifecycle.State.CREATED
            isThere = false
        }
        Thread.sleep(1_000)
        for (attempt in 1..20) {
            if (typing!!.get() == null) break
            Runtime.getRuntime().gc()
            Thread.sleep(100)
        }
        scenario.onActivity { assertTrue(owner.lifecycle.currentState == Lifecycle.State.CREATED) }
        assertNull(typing!!.get())
    }
}
