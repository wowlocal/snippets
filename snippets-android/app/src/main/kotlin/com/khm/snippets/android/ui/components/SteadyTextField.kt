package com.khm.snippets.android.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.RecomposeScope
import androidx.compose.runtime.currentRecomposeScope
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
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
    visualTransformation: VisualTransformation = VisualTransformation.None,
    interactionSource: MutableInteractionSource? = null,
    decorationBox: @Composable (innerTextField: @Composable () -> Unit) -> Unit,
) {
    val typing = rememberTyping<TextFieldValue>(currentRecomposeScope)
    BasicTextField(
        value = typing.over(value),
        onValueChange = {
            typing.onTyped(it, value)
            onValueChange(it)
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
    BasicTextField(
        value = typing.over(value),
        onValueChange = {
            typing.onTyped(it, value)
            onValueChange(it)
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
    return remember { Typing<T>(scope) }.also { it.field = field }
}

/**
 * What was typed since the last frame: also for a callback, which otherwise knows the value of the last composition
 * only. No snapshot state, which would reach the composition with the next frame.
 */
internal class Typing<T : Any>(private val scope: CoroutineScope) {
    lateinit var field: RecomposeScope
    private var typed: T? = null

    /** The caller's value when it was typed. Another one is the caller's answer to it. */
    private var before: T? = null
    private var awaitsFrame = false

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
                typed = null
                before = null
                field.invalidate()
            }
        }
    }
}
