package com.khm.snippets.android.app

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import androidx.compose.ui.node.RootForTest
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.core.graphics.Insets
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.khm.snippets.android.MainActivity
import com.khm.snippets.android.SnippetsApplication
import com.khm.snippets.android.feature.editor.EditorTags
import com.khm.snippets.android.ui.components.TestTags
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.random.Random

/**
 * Typing into the real activity with the real recomposer. Without a compose rule on purpose: that recomposes when
 * the test says so and not with the frames of the display, which is what decides here whether a letter can get lost.
 * Why one could, see `SteadyTextField`.
 */
@RunWith(AndroidJUnit4::class)
class TypingInTheRealAppTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val application = instrumentation.targetContext.applicationContext as SnippetsApplication
    private lateinit var container: AppContainer
    private lateinit var scenario: ActivityScenario<MainActivity>

    @Before
    fun launch() {
        instrumentation.runOnMainSync {
            container = AppContainer(application, hermetic = true)
            application.replaceContainer(container)
            container.fakes.seed(DemoLibrary.standard())
        }
        scenario = ActivityScenario.launch(Intent(application, MainActivity::class.java))
    }

    @After
    fun close() = scenario.close()

    private fun <T> onMain(block: () -> T): T {
        var result: Result<T>? = null
        instrumentation.runOnMainSync { result = runCatching(block) }
        return result!!.getOrThrow()
    }

    private fun awaitTrue(what: String, condition: () -> Boolean) {
        val deadline = SystemClock.uptimeMillis() + 10_000
        while (!onMain(condition)) {
            check(SystemClock.uptimeMillis() < deadline) { "never: $what in ${onMain(::tags)}" }
            Thread.sleep(20)
        }
    }

    // What the compose rule would do

    private fun roots(): List<View> {
        val found = ArrayList<View>()
        fun visit(view: View) {
            if (view is RootForTest) found += view
            if (view is ViewGroup) for (index in 0 until view.childCount) visit(view.getChildAt(index))
        }
        scenario.onActivity { visit(it.window.decorView) }
        return found
    }

    private var root: View? = null
    private fun compose(): View = root ?: roots().single().also { root = it }

    private fun node(tag: String): SemanticsNode? {
        fun find(node: SemanticsNode): SemanticsNode? =
            if (node.config.getOrNull(SemanticsProperties.TestTag) == tag) node else node.children.firstNotNullOfOrNull(::find)
        return find((compose() as RootForTest).semanticsOwner.unmergedRootSemanticsNode)
    }

    private fun tags(): List<String> {
        val found = ArrayList<String>()
        fun visit(node: SemanticsNode) {
            node.config.getOrNull(SemanticsProperties.TestTag)?.let(found::add)
            node.children.forEach(::visit)
        }
        visit((compose() as RootForTest).semanticsOwner.unmergedRootSemanticsNode)
        return found
    }

    private fun click(tag: String) {
        awaitTrue(tag) { node(tag) != null }
        fun action(node: SemanticsNode): (() -> Boolean)? =
            node.config.getOrNull(SemanticsActions.OnClick)?.action ?: node.children.firstNotNullOfOrNull(::action)
        onMain { checkNotNull(action(node(tag)!!)) { tag }() }
    }

    private fun editRow(tag: String) {
        awaitTrue(tag) { node(tag) != null }
        onMain { node(tag)!!.config[SemanticsActions.CustomActions].single { it.label == "Edit" }.action() }
    }

    private fun touch(x: Float, y: Float) {
        val down = SystemClock.uptimeMillis()
        for (action in listOf(MotionEvent.ACTION_DOWN, MotionEvent.ACTION_UP)) {
            val event = MotionEvent.obtain(down, SystemClock.uptimeMillis(), action, x, y, 0).apply { source = InputDevice.SOURCE_TOUCHSCREEN }
            instrumentation.sendPointerSync(event)
            event.recycle()
        }
    }

    private fun tap(tag: String) {
        awaitTrue(tag) { node(tag) != null }
        val (x, y) = onMain {
            val origin = IntArray(2).also(compose()::getLocationOnScreen)
            node(tag)!!.boundsInRoot.let { origin[0] + it.center.x to origin[1] + it.top + 40f }
        }
        touch(x, y)
    }

    private fun keyboard() = WindowCompat.getInsetsController((compose().context as Activity).window, compose())

    private fun connection(): InputConnection = checkNotNull(compose().onCreateInputConnection(EditorInfo()))

    /**
     * The device's keyboard marks the word at the caret as its own, and a commit replaces a marked word: so none may be
     * marked. On the main thread and right before the test types, or the keyboard marks it again.
     */
    private fun finishWord() = connection().finishComposingText()

    /** The app's own answer: what is stored, and what the field says. */
    private class Field(val number: Int, val tag: String, val isDetail: Boolean = false, val stored: AppContainer.() -> String)

    private val secure = Field(Demo.ATLAS_TOKEN, TestTags.SECURE_BODY) { fakes.store.read { secure.getValue(DemoLibrary.id(Demo.ATLAS_TOKEN)).body } }
    private val fields = listOf(
        secure,
        Field(Demo.QUICK_REPLY, EditorTags.BODY) { snippet().content },
        Field(Demo.QUICK_REPLY, EditorTags.NAME) { snippet().name },
        Field(Demo.QUICK_REPLY, EditorTags.KEYWORD, isDetail = true) { snippet().keyword },
    )

    private fun AppContainer.snippet() = library.snapshot.value.entry(DemoLibrary.id(Demo.QUICK_REPLY))!!.snippet

    private fun open(field: Field) {
        val row = AppHarness.rowTag(field.number)
        editRow(row)
        if (field.isDetail) click(EditorTags.TAB_DETAILS)
        if (field === secure) click(TestTags.SECURE_REVEAL)
        tap(field.tag)
        awaitTrue("an input connection") { compose().onCreateInputConnection(EditorInfo()) != null }
    }

    private fun leave() {
        click(TestTags.TOPBAR_BACK)
        awaitTrue("back") { node(EditorTags.SCREEN) == null }
    }

    private fun assertTyped(name: String, field: Field, before: String, letters: String) {
        val deadline = SystemClock.uptimeMillis() + 5_000
        while (SystemClock.uptimeMillis() < deadline && field.stored(container).length != before.length + letters.length) Thread.sleep(50)
        val after = field.stored(container)
        assertTrue("$name, ${field.tag}: $letters is not in $after", letters in after)
        assertEquals("$name, ${field.tag}", before.length + letters.length, after.length)
    }

    /** The keyboard comes: new insets, and before the next frame something asks for the layout, here a touch. */
    private fun insetsAndTouch(bottom: Int) {
        val view = compose()
        val insets = WindowInsetsCompat.Builder(ViewCompat.getRootWindowInsets(view)!!)
            .setInsets(IME, Insets.of(0, 0, 0, bottom))
            .setVisible(IME, bottom > 0).build()
        ViewCompat.dispatchApplyWindowInsets(view.rootView, insets)
        val now = SystemClock.uptimeMillis()
        val hover = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, 5f, 5f, 0).apply { source = InputDevice.SOURCE_MOUSE }
        view.dispatchGenericMotionEvent(hover)
        hover.recycle()
    }

    private fun resize(by: Int) {
        val view = compose()
        view.measure(
            View.MeasureSpec.makeMeasureSpec(view.width, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(view.height - by, View.MeasureSpec.EXACTLY),
        )
        view.layout(view.left, view.top, view.right, view.bottom - by)
    }

    /** Both letters and a layout between them, before the display's next frame. */
    @Test
    fun aLayoutBetweenTwoLettersLosesNeither() {
        val lost = ArrayList<String>()
        for ((name, layout) in mapOf<String, (Int) -> Unit>("nothing" to {}, "insets and a touch" to { insetsAndTouch(300 + it) }, "a new size" to { resize(60 + it) })) {
            for (field in fields) {
                open(field)
                val before = field.stored(container)
                onMain {
                    finishWord()
                    connection().commitText("q", 1)
                    layout(1)
                    connection().commitText("w", 1)
                    layout(2)
                    connection().commitText("e", 1)
                }
                try {
                    assertTyped(name, field, before, "qwe")
                } catch (failure: AssertionError) {
                    lost += failure.message.orEmpty()
                }
                leave()
            }
        }
        assertEquals("", lost.joinToString("\n"))
    }

    /** Nothing made up: the keyboard is on its way in, the user types, turns it back and touches the screen, all within a frame. */
    @Test
    fun aKeyboardThatTurnsBackLosesNothing() {
        val lost = ArrayList<String>()
        var tries = 0
        for (delay in listOf(40L, 120L, 200L)) for (field in fields) {
            open(field)
            val before = field.stored(container)
            onMain { keyboard().hide(IME) }
            Thread.sleep(600)
            onMain { keyboard().show(IME) }
            Thread.sleep(delay)
            onMain {
                finishWord()
                connection().commitText("q", 1)
                keyboard().hide(IME)
                hover(Random(1))
                connection().commitText("w", 1)
            }
            tries += 1
            try {
                assertTyped("$delay ms", field, before, "qw")
            } catch (failure: AssertionError) {
                lost += failure.message.orEmpty()
            }
            if (field.tag == EditorTags.KEYWORD) onMain { container.fakes.seed(DemoLibrary.standard()) }
            leave()
        }
        assertEquals("$tries tries", "", lost.joinToString("\n"))
    }

    /** As a user does it: a tap, the keyboard comes and goes, touches elsewhere, a busy main thread; many times. */
    @Test
    fun typingWhileTheKeyboardMovesLosesNothing() {
        val seconds = InstrumentationRegistry.getArguments().getString("typingSeconds")?.toLong() ?: 10
        val end = SystemClock.uptimeMillis() + seconds * 1_000
        val random = Random(5)
        val lost = ArrayList<String>()
        var rounds = 0
        while (SystemClock.uptimeMillis() < end) {
            val field = fields[rounds++ % fields.size]
            open(field)
            val before = field.stored(container)
            val letters = (0 until 12).joinToString("") { "abcdefghij"[it % 10].toString() }
            for ((index, letter) in letters.withIndex()) {
                val busy = if (random.nextInt(3) == 0) random.nextLong(5, 60) else 0
                compose().post { Thread.sleep(busy) }
                compose().post {
                    finishWord()
                    connection().commitText(letter.toString(), 1)
                }
                if (random.nextInt(4) == 0) compose().post { hover(random) }
                if (index % 5 == 4) compose().post {
                    if (random.nextBoolean()) keyboard().hide(IME) else keyboard().show(IME)
                }
                Thread.sleep(if (random.nextInt(3) == 0) random.nextLong(1, 60) else 0)
            }
            try {
                assertTyped("round $rounds", field, before, letters)
            } catch (failure: AssertionError) {
                lost += failure.message.orEmpty()
            }
            if (field.tag == EditorTags.KEYWORD || rounds % 8 == 0) onMain { container.fakes.seed(DemoLibrary.standard()) }
            leave()
        }
        assertEquals("rounds $rounds", "", lost.joinToString("\n"))
    }

    private fun hover(random: Random) {
        val now = SystemClock.uptimeMillis()
        val event = MotionEvent.obtain(now, now, MotionEvent.ACTION_HOVER_MOVE, random.nextInt(5, 200).toFloat(), 5f, 0).apply { source = InputDevice.SOURCE_MOUSE }
        compose().dispatchGenericMotionEvent(event)
        event.recycle()
    }

    private companion object {
        val IME = WindowInsetsCompat.Type.ime()
    }
}
