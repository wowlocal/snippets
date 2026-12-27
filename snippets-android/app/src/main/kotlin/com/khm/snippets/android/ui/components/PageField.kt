package com.khm.snippets.android.ui.components

import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.LayoutDirection
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * A text field without a box: its text stands on the page (components.md §11.5). It has no caption on the screen, so
 * [description] is what accessibility services call it.
 *
 * With a hardware keyboard a 2 dp `primary` line at its start edge shows the focus, as a cursor alone is easily missed.
 *
 * @param contentPadding Part of the field: a tap there puts the cursor into the text.
 * @param viewport Where the page scrolls, for a text that may be longer than it. The cursor is then kept in view.
 */
@Composable
fun PageField(
    value: TextFieldValue,
    onValueChange: (TextFieldValue) -> Unit,
    description: String,
    placeholder: String,
    textStyle: TextStyle,
    contentPadding: PaddingValues,
    keyboardOptions: KeyboardOptions,
    modifier: Modifier = Modifier,
    tag: String? = null,
    placeholderMaxLines: Int = 1,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    maxLines: Int = Int.MAX_VALUE,
    visualTransformation: VisualTransformation = VisualTransformation.None,
    viewport: PageViewport? = null,
) {
    val colors = MaterialTheme.colorScheme
    val hint = SnippetsTheme.colors.quiet
    val line = colors.primary
    val style = textStyle.copy(color = colors.onSurface)
    val source = remember { MutableInteractionSource() }
    val isFocused by source.collectIsFocusedAsState()
    val inputMode = LocalInputModeManager.current
    val text = remember { LaidOutText() }
    SteadyTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier
            .fillMaxWidth()
            .then(if (tag != null) Modifier.testTag(tag) else Modifier)
            .semantics { contentDescription = description }
            .drawBehind {
                if (!isFocused || inputMode.inputMode != InputMode.Keyboard) return@drawBehind
                val width = Dimens.focusOutline.toPx()
                val start = (contentPadding.calculateStartPadding(layoutDirection) - Spacing.s).toPx().coerceAtLeast(0f)
                drawRect(line, Offset(if (layoutDirection == LayoutDirection.Ltr) start else size.width - start - width, 0f), Size(width, size.height))
            }
            .then(if (viewport != null) keepingCursorInView(value.selection, isFocused, text, contentPadding, viewport) else Modifier),
        textStyle = style,
        keyboardOptions = keyboardOptions,
        keyboardActions = keyboardActions,
        maxLines = maxLines,
        visualTransformation = visualTransformation,
        onTextLayout = { text.layout = it },
        interactionSource = source,
        cursorBrush = SolidColor(colors.primary),
        decorationBox = { innerTextField ->
            Box(Modifier.padding(contentPadding)) {
                if (value.text.isEmpty()) {
                    Text(placeholder, color = hint, style = textStyle, maxLines = placeholderMaxLines, overflow = TextOverflow.Ellipsis)
                }
                innerTextField()
            }
        },
    )
}

/** The part of a scrolling page that can be seen. Set by [pageViewport] on the scrolling element. */
@Stable
class PageViewport {
    internal var coordinates: LayoutCoordinates? = null
    internal var height by mutableIntStateOf(0)
}

fun Modifier.pageViewport(viewport: PageViewport): Modifier = onGloballyPositioned {
    viewport.coordinates = it
    viewport.height = it.size.height
}

private class LaidOutText {
    var layout: TextLayoutResult? = null
    var field: LayoutCoordinates? = null
}

/**
 * Scrolls to the cursor when it moves, when the field gets the focus and when the keyboard is about to cover it.
 *
 * `BasicTextField` does this only within itself and once, when it gets the focus. In a page that scrolls around it a new
 * line went under the keyboard, and the tap that opened the keyboard scrolled to where the cursor had been before it
 * (foundation 1.11.4, `CoreTextField`). So its own requests end here.
 */
@Composable
private fun keepingCursorInView(
    selection: TextRange,
    isFocused: Boolean,
    text: LaidOutText,
    contentPadding: PaddingValues,
    viewport: PageViewport,
): Modifier {
    val requester = remember { BringIntoViewRequester() }
    val density = LocalDensity.current
    val current by rememberUpdatedState(selection)

    /** The line of the cursor in the field, with a little space around it. */
    fun cursor(): Rect? {
        val layout = text.layout ?: return null
        val top = with(density) { contentPadding.calculateTopPadding().toPx() }
        val cursor = layout.getCursorRect(current.end.coerceAtMost(layout.layoutInput.text.length)).translate(0f, top)
        val space = with(density) { Spacing.s.toPx() }
        return cursor.copy(top = (cursor.top - space).coerceAtLeast(0f), bottom = cursor.bottom + space)
    }

    suspend fun bringIntoView() {
        // By then the text is laid out.
        withFrameNanos { }
        cursor()?.let { requester.bringIntoView(it) }
    }

    fun isSeenIn(height: Int): Boolean {
        val page = viewport.coordinates?.takeIf { it.isAttached } ?: return false
        val field = text.field?.takeIf { it.isAttached } ?: return false
        val cursor = cursor() ?: return false
        val top = page.localPositionOf(field, cursor.topLeft).y
        return top + cursor.height > 0 && top < height
    }

    val before = remember { arrayOf(selection) }
    LaunchedEffect(isFocused, selection) {
        val old = before[0]
        before[0] = selection
        if (!isFocused) return@LaunchedEffect
        // Of a selection only the end that moves is followed; "Select all" moves nothing.
        val isWhole = selection.min == 0 && selection.max == text.layout?.layoutInput?.text?.length
        if (selection.collapsed || (selection.start == old.start && !isWhole)) bringIntoView()
    }
    LaunchedEffect(isFocused, viewport) {
        if (!isFocused) return@LaunchedEffect
        var last = viewport.height
        // The keyboard comes in steps: what was seen before the first one is followed until the last.
        var isKept = false
        var following: Job? = null
        snapshotFlow { viewport.height }.collect { height ->
            if (height > last) isKept = false
            if (height < last) {
                if (isSeenIn(last)) isKept = true
                if (isKept && following?.isActive != true) {
                    following = launch {
                        bringIntoView()
                        if (isSeenIn(viewport.height)) isKept = false
                    }
                }
            }
            last = height
        }
    }
    return Modifier
        .onGloballyPositioned { text.field = it }
        .bringIntoViewRequester(requester)
        .then(OwnRequestsEndHereElement)
}

private data object OwnRequestsEndHereElement : ModifierNodeElement<OwnRequestsEndHere>() {
    override fun create() = OwnRequestsEndHere()
    override fun update(node: OwnRequestsEndHere) = Unit
    override fun InspectorInfo.inspectableProperties() {
        name = "ownRequestsEndHere"
    }
}

private class OwnRequestsEndHere : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) = Unit
}
