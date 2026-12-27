package com.khm.snippets.android.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.currentRecomposeScope
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch

/**
 * [BasicTextField] that does not lose a letter. Every text field of the app is one of these two.
 *
 * `BasicTextField` puts its edit buffer back to the `value` it was last composed with whenever it is composed again,
 * and after each edit it asks for that itself, without its caller. In a frame that is right: the caller is composed
 * first and brings the new value. But a layout composes what is inside a `SubcomposeLayout` (`Scaffold`,
 * `BoxWithConstraints`) too, and a layout can come between two frames: a keyboard that turns back halfway changes the
 * insets at once, and a touch, an accessibility service or content capture then asks for the layout. Then only the
 * field is composed, with the value from before the edit: the buffer loses what was typed, and the next letter, when it
 * comes before the frame, takes the place of the one before it (foundation 1.11.4, `CoreTextField` and
 * `EditProcessor.reset`; `TypingInTheRealAppTest`).
 *
 * So until the next frame what was typed counts, and from that frame on [value] again: a caller that did not take an
 * edit gets its own text back, as in `BasicTextField`.
 *
 * `BasicTextField` also keeps an edit to itself that leads back to the `value` it was last composed with: a letter typed
 * and deleted within a frame came back. See [reported].
 */
@Composable
internal fun SteadyTextField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    modifier: Modifier,
    textStyle: TextStyle,
    cursorBrush: Brush,
    keyboardOptions: KeyboardOptions,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    minLines: Int = 1,
    maxLines: Int = if (singleLine) 1 else Int.MAX_VALUE,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    onTextLayout: (TextLayoutResult) -> Unit = {},
    interactionSource: MutableInteractionSource? = null,
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit,
) {
    val typing = rememberTyping<TextFieldValue>(currentRecomposeScope)
    BasicTextField(
        value = reported(typing.shown(value)),
        onValueChange = {
            val edited = TextFieldValue(it.text, it.selection, it.composition)
            if (edited != typing.over(value)) {
                typing.onTyped(edited, value)
                onValueChange(edited)
            }
        },
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        minLines = minLines,
        maxLines = maxLines,
        visualTransformation = visualTransformation,
        onTextLayout = onTextLayout,
        interactionSource = interactionSource,
        cursorBrush = cursorBrush,
        decorationBox = decorationBox,
    )
}

/**
 * [value] with a mark that no edit carries and that nothing shows, copies or reads aloud. `BasicTextField` reports what
 * differs from its value, so it reports every edit; what is one is decided here, by the last one and not by the last
 * composition. Its buffer and the keyboard compare the text only.
 */
private fun reported(value: TextFieldValue): TextFieldValue =
    value.copy(annotatedString = buildAnnotatedString { append(value.text); addStringAnnotation(MARK, "", 0, 0) })

private const val MARK = "steady"

private data class Caret(val selection: TextRange = TextRange.Zero, val composition: TextRange? = null)

/** The same for a caller that does not follow the caret. */
@Composable
internal fun SteadyTextField(
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier,
    textStyle: TextStyle,
    cursorBrush: Brush,
    keyboardOptions: KeyboardOptions,
    enabled: Boolean = true,
    readOnly: Boolean = false,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    singleLine: Boolean = false,
    minLines: Int = 1,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    interactionSource: MutableInteractionSource? = null,
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit,
) {
    val typing = rememberTyping<String>(currentRecomposeScope)
    var caret by remember { mutableStateOf(Caret()) }
    val shown = TextFieldValue(typing.shown(value), caret.selection, caret.composition)
    // The text may have become shorter: then the caret stays where it is now.
    SideEffect { caret = Caret(shown.selection, shown.composition) }
    SteadyTextField(
        value = shown,
        onValueChange = {
            caret = Caret(it.selection, it.composition)
            if (it.text != typing.over(value)) {
                typing.onTyped(it.text, value)
                onValueChange(it.text)
            }
        },
        modifier = modifier,
        enabled = enabled,
        readOnly = readOnly,
        textStyle = textStyle,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        singleLine = singleLine,
        minLines = minLines,
        visualTransformation = visualTransformation,
        interactionSource = interactionSource,
        cursorBrush = cursorBrush,
        decorationBox = decorationBox,
    )
}

/** @param field The scope that is to show what was typed: composed with the text field, and before it. */
@Composable
internal fun <T : Any> rememberTyping(field: RecomposeScope): Typing<T> {
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val typing = remember(lifecycle) { Typing<T>(scope, lifecycle) }.also { it.field = field }
    LifecycleEventEffect(Lifecycle.Event.ON_STOP) { typing.field.invalidate() }
    return typing
}

/**
 * What was typed since the last frame: also for a callback, which otherwise knows the value of the last composition
 * only. No snapshot state, which would reach the composition with the next frame.
 */
internal class Typing<T : Any>(private val scope: CoroutineScope, private val lifecycle: Lifecycle) {
    lateinit var field: RecomposeScope
    private var typed: T? = null

    /** The caller's value when it was typed. Another one is the caller's answer to it. */
    private var before: T? = null
    private var awaitsFrame = false

    /**
     * For the composition. Behind the app no frame comes: there what was typed ends with the first composition, and
     * not before it, as the keyboard still reports the text of the buffer when the app goes.
     */
    fun shown(value: T): T {
        if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) clear()
        return over(value)
    }

    /** For a callback: the last text the caller was told of. */
    fun over(value: T): T = typed?.takeIf { value == before } ?: value

    fun onTyped(text: T, value: T) {
        typed = text
        before = value
        field.invalidate()
        if (awaitsFrame) return
        awaitsFrame = true
        // Undispatched, and in the callback: this is the first thing in the frame that composes the caller.
        scope.launch(start = CoroutineStart.UNDISPATCHED) {
            withFrameNanos {
                awaitsFrame = false
                clear()
                field.invalidate()
            }
        }
    }

    private fun clear() {
        typed = null
        before = null
    }
}
