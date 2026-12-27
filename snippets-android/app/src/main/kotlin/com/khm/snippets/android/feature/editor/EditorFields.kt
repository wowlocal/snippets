package com.khm.snippets.android.feature.editor

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.wrapContentWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SuggestionChip
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import com.khm.snippets.android.R
import com.khm.snippets.android.data.ExistingKeywords
import com.khm.snippets.android.feature.shared.requestFocusIfAttached
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.LocalWindowLayout
import com.khm.snippets.android.nav.WidthClass
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.KeywordField
import com.khm.snippets.android.ui.components.PageField
import com.khm.snippets.android.ui.components.PageViewport
import com.khm.snippets.android.ui.components.SecureBodyPanel
import com.khm.snippets.android.ui.components.SingleLineInput
import com.khm.snippets.android.ui.components.SwitchRow
import com.khm.snippets.android.ui.components.TagField
import com.khm.snippets.android.ui.components.pageViewport
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.components.tabMovesFocus
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsEditorStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing

/**
 * The page of the editor: the name, then what [tab] holds. Without a tab (two panes, §6.9) everything in one form, the
 * preview always open.
 *
 * The page scrolls as a whole, so the name leaves a long text the room. It is at least as high as what can be seen of it,
 * and the text takes all the height the rest leaves.
 */
@Composable
internal fun EditorPage(
    tab: EditorTab?,
    state: EditorUiState,
    draft: EditorDraft,
    actions: EditorActions,
    focus: EditorFocus,
    scroll: ScrollState,
) {
    val layout = LocalWindowLayout.current
    val isTwoPane = tab == null
    val isLarge = isTwoPane && layout.widthClass == WidthClass.Large
    val margin = if (isTwoPane) Dimens.marginMedium else layout.horizontalMargin
    val margins = PaddingValues(start = if (isLarge) Spacing.xxxl else margin, end = margin)
    val viewport = remember { PageViewport() }
    FillingColumn(
        modifier = Modifier
            .fillMaxSize()
            // The viewport ends at the keyboard: what is scrolled into view is then seen.
            .imePadding()
            .pageViewport(viewport)
            .verticalScroll(scroll)
            .wrapContentWidth(if (isLarge) Alignment.Start else Alignment.CenterHorizontally)
            .then(maxWidthOf(layout, isTwoPane))
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom))
            .padding(top = Spacing.xs, bottom = Spacing.l),
        above = { NameField(tab, state, draft, actions, focus, margins) },
        filling = {
            if (tab == null) {
                FormPart(state, draft, actions, focus, margins, viewport)
            } else {
                TabContent(tab) { shown ->
                    when (shown) {
                        EditorTab.Content -> ContentPart(state, draft, actions, focus, margins, viewport)
                        EditorTab.Details -> Column(Modifier.fillMaxWidth()) { DetailFields(state, draft, actions, focus, margins) }
                    }
                }
            }
        },
    )
}

/** Shared-axis X between the tabs (DESIGN.md §9). The height follows at once: an animated one would also follow every new line. */
@Composable
private fun TabContent(tab: EditorTab, content: @Composable (EditorTab) -> Unit) {
    val reducedMotion = SnippetsTheme.reducedMotion
    val slidePx = with(LocalDensity.current) { Dimens.sharedAxisOffset.roundToPx() }
    AnimatedContent(
        targetState = tab,
        transitionSpec = {
            val change = if (reducedMotion) {
                fadeIn(tween(Motion.REDUCED_FADE)) togetherWith fadeOut(tween(Motion.REDUCED_FADE))
            } else {
                val forward = targetState.ordinal > initialState.ordinal
                val slide = tween<IntOffset>(Motion.DURATION_MEDIUM_2, easing = Motion.EasingEmphasizedDecelerate)
                (slideInHorizontally(slide) { if (forward) slidePx else -slidePx } + fadeIn(tween(Motion.DURATION_MEDIUM_2))) togetherWith
                    (slideOutHorizontally(slide) { if (forward) -slidePx else slidePx } + fadeOut(tween(Motion.DURATION_SHORT_2)))
            }
            change using null
        },
        label = "editorTab",
    ) { shown -> content(shown) }
}

/** Phone `Content` tab: the text (or the secure panel), Preview Placeholders, footer. */
@Composable
private fun ContentPart(
    state: EditorUiState,
    draft: EditorDraft,
    actions: EditorActions,
    focus: EditorFocus,
    margins: PaddingValues,
    viewport: PageViewport,
) {
    FillingColumn(
        filling = { BodyField(state, draft, actions, focus, Dimens.bodyFieldMinHeight, margins, viewport) },
        below = {
            Column(Modifier.padding(margins)) {
                if (state.preview != null) PreviewDisclosure(state.preview)
                Footer(state)
            }
        },
    )
}

/** The detail pane: every field in reading order. */
@Composable
private fun FormPart(
    state: EditorUiState,
    draft: EditorDraft,
    actions: EditorActions,
    focus: EditorFocus,
    margins: PaddingValues,
    viewport: PageViewport,
) {
    FillingColumn(
        filling = { BodyField(state, draft, actions, focus, Dimens.bodyFieldMinHeightTwoPane, margins, viewport) },
        below = {
            Column {
                state.preview?.let { preview ->
                    Column(Modifier.padding(margins)) {
                        FieldCaption(stringResource(R.string.editor_preview_caption))
                        PreviewBlock(preview)
                    }
                    Spacer(Modifier.height(Spacing.s))
                }
                DetailFields(state, draft, actions, focus, margins)
                Box(Modifier.padding(margins)) { Footer(state) }
            }
        },
    )
}

/** Keyword, Tags, then the Enabled and Secure switches: the phone's `Details` tab. */
@Composable
private fun DetailFields(state: EditorUiState, draft: EditorDraft, actions: EditorActions, focus: EditorFocus, margins: PaddingValues) {
    Column(Modifier.padding(margins).padding(top = Spacing.s)) {
        KeywordInput(state, draft, actions, focus)
        Spacer(Modifier.height(Dimens.formSectionGap))
        TagsInput(state, draft, actions, focus)
        Spacer(Modifier.height(Spacing.m))
    }
    Switches(state, actions, margins)
}

/**
 * [above], [filling] and [below] under each other. [filling] gets at least the height that the others leave of this
 * layout's own minimum, and more when it needs more: a weight cannot do that in a page that scrolls.
 */
@Composable
private fun FillingColumn(
    filling: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    above: @Composable () -> Unit = {},
    below: @Composable () -> Unit = {},
) {
    Layout(contents = listOf(above, filling, below), modifier = modifier) { (aboveParts, fillingParts, belowParts), constraints ->
        val loose = constraints.copy(minHeight = 0)
        val top = aboveParts.map { it.measure(loose) }
        val bottom = belowParts.map { it.measure(loose) }
        val rest = (constraints.minHeight - top.sumOf { it.height } - bottom.sumOf { it.height }).coerceAtLeast(0)
        val middle = fillingParts.map { it.measure(constraints.copy(minHeight = rest)) }
        val parts = top + middle + bottom
        layout(
            width = parts.maxOfOrNull { it.width } ?: constraints.minWidth,
            height = parts.sumOf { it.height }.coerceAtLeast(constraints.minHeight),
        ) {
            var y = 0
            parts.forEach {
                it.placeRelative(0, y)
                y += it.height
            }
        }
    }
}

/** Fields end at 640 dp at medium widths and at 720 dp in a detail pane (DESIGN.md §4). */
private fun maxWidthOf(layout: WindowLayout, isTwoPane: Boolean): Modifier = when {
    isTwoPane -> Modifier.widthIn(max = Dimens.formMaxWidthExpanded)
    layout.widthClass == WidthClass.Medium -> Modifier.widthIn(max = Dimens.contentMaxWidthMedium)
    else -> Modifier
}

/** The heading of the page. It wraps, but is one line of text: Enter goes on to the next field. */
@Composable
private fun NameField(
    tab: EditorTab?,
    state: EditorUiState,
    draft: EditorDraft,
    actions: EditorActions,
    focus: EditorFocus,
    margins: PaddingValues,
) {
    val textVersion = draft.textVersion
    val onNext: () -> Unit = {
        when {
            tab == EditorTab.Details -> focus.keyword.requestFocusIfAttached()
            !state.isSecure -> focus.body.requestFocusIfAttached()
        }
    }
    SingleLineInput {
        PageField(
            value = draft.nameField,
            onValueChange = { actions.onNameChange(it, textVersion) },
            description = stringResource(R.string.editor_name_caption),
            placeholder = state.namePlaceholder.resolve(),
            textStyle = SnippetsEditorStyles.name,
            contentPadding = margins.plusVertical(Dimens.editorNamePaddingVertical),
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.Sentences,
                autoCorrectEnabled = true,
                keyboardType = KeyboardType.Text,
                imeAction = ImeAction.Next,
            ),
            modifier = Modifier
                .heightIn(min = Dimens.touchTarget)
                .tabMovesFocus()
                .onPreviewKeyEvent { event ->
                    if (event.key != Key.Enter && event.key != Key.NumPadEnter) return@onPreviewKeyEvent false
                    if (event.type == KeyEventType.KeyDown) onNext()
                    true
                }
                .focusRequester(focus.name)
                .onFocusChanged { actions.onFieldFocusChanged(EditorField.Name, it.hasFocus) },
            tag = EditorTags.NAME,
            keyboardActions = KeyboardActions(onNext = { onNext() }),
            maxLines = Dimens.editorNameMaxLines,
        )
    }
}

@Composable
private fun PaddingValues.plusVertical(vertical: Dp): PaddingValues {
    val direction = LocalLayoutDirection.current
    return PaddingValues(start = calculateStartPadding(direction), end = calculateEndPadding(direction), top = vertical, bottom = vertical)
}

@Composable
private fun BodyField(
    state: EditorUiState,
    draft: EditorDraft,
    actions: EditorActions,
    focus: EditorFocus,
    minHeight: Dp,
    margins: PaddingValues,
    viewport: PageViewport,
) {
    if (state.isSecure) {
        Box(Modifier.padding(margins).padding(vertical = Spacing.s)) {
            SecureBodyPanel(
                state = draft.securePanel,
                onReveal = actions::onReveal,
                onLock = actions::onLock,
                onBodyChange = actions::onSecureBodyChange,
                onUnavailableAction = actions::onSecureUnavailableAction,
                bodyModifier = Modifier
                    .tabMovesFocus()
                    .focusRequester(focus.secureBody)
                    .onFocusChanged { actions.onFieldFocusChanged(EditorField.SecureBody, it.isFocused) },
            )
        }
        return
    }
    val tint = MaterialTheme.colorScheme.primary
    val transformation = remember(state.bodyPlaceholders, tint) { PlaceholderTint(state.bodyPlaceholders, tint) }
    val textVersion = draft.textVersion
    PageField(
        value = draft.bodyField,
        onValueChange = { actions.onBodyChange(it, textVersion) },
        description = stringResource(R.string.editor_body_caption),
        placeholder = stringResource(R.string.editor_body_placeholder),
        textStyle = SnippetsTheme.typography.monoBody,
        contentPadding = margins.plusVertical(Spacing.s),
        keyboardOptions = KeyboardOptions(
            capitalization = KeyboardCapitalization.None,
            autoCorrectEnabled = false,
            keyboardType = KeyboardType.Text,
            imeAction = ImeAction.Default,
        ),
        modifier = Modifier
            .heightIn(min = minHeight)
            .tabMovesFocus()
            .focusRequester(focus.body)
            .onFocusChanged { actions.onFieldFocusChanged(EditorField.Body, it.hasFocus) },
        tag = EditorTags.BODY,
        visualTransformation = transformation,
        viewport = viewport,
    )
}

/** `Preview Placeholders` (§6.4): collapsed by default; the state survives rotation. */
@Composable
private fun PreviewDisclosure(preview: String) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val reducedMotion = SnippetsTheme.reducedMotion
    val primary = MaterialTheme.colorScheme.primary
    Row(
        modifier = Modifier
            .heightIn(min = Dimens.touchTarget)
            .clip(MaterialTheme.shapes.small)
            .clickable(role = Role.Button) { expanded = !expanded }
            .testTag(EditorTags.PREVIEW_TOGGLE)
            .padding(end = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Glyph(
            icon = if (expanded) SnippetsIcon.ExpandLess else SnippetsIcon.ExpandMore,
            contentDescription = null,
            // The drawing starts at the edge of the text above it, not the empty space of the icon.
            modifier = Modifier.offset(x = -Spacing.xs),
            tint = primary,
        )
        Text(stringResource(R.string.editor_preview_toggle), color = primary, style = MaterialTheme.typography.labelLarge)
    }
    AnimatedVisibility(
        visible = expanded,
        enter = if (reducedMotion) fadeIn(tween(Motion.REDUCED_FADE)) else expandVertically(tween(Motion.DISCLOSURE)) + fadeIn(tween(Motion.DISCLOSURE)),
        exit = if (reducedMotion) fadeOut(tween(Motion.REDUCED_FADE)) else shrinkVertically(tween(Motion.DISCLOSURE)) + fadeOut(tween(Motion.DISCLOSURE)),
    ) {
        Column {
            PreviewBlock(preview)
            Spacer(Modifier.height(Spacing.s))
        }
    }
}

@Composable
private fun PreviewBlock(preview: String) {
    val colors = MaterialTheme.colorScheme
    val description = stringResource(R.string.editor_preview_description)
    Text(
        text = preview,
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .background(colors.surfaceContainerLow)
            .padding(Spacing.l)
            .semantics { contentDescription = description }
            .testTag(EditorTags.PREVIEW_TEXT),
        style = SnippetsTheme.typography.monoBody,
        color = colors.onSurfaceVariant,
    )
}

/** `Saved … at …`, or the save failure in `error`. Footer changes are not announced. */
@Composable
private fun Footer(state: EditorUiState) {
    val error = state.saveError
    val text = error?.resolve() ?: state.savedAt?.resolve() ?: return
    Text(
        text = text,
        modifier = Modifier
            .padding(top = Spacing.xs)
            .testTag(EditorTags.FOOTER),
        style = MaterialTheme.typography.bodySmall,
        color = if (error != null) MaterialTheme.colorScheme.error else SnippetsTheme.colors.quiet,
    )
}

@Composable
private fun KeywordInput(state: EditorUiState, draft: EditorDraft, actions: EditorActions, focus: EditorFocus) {
    val message = state.keywordMessage
    val textVersion = draft.textVersion
    KeywordField(
        value = draft.keyword,
        onValueChange = { actions.onKeywordChange(it, textVersion) },
        caption = stringResource(R.string.editor_keyword_caption),
        modifier = Modifier
            .focusRequester(focus.keyword)
            .onFocusChanged { actions.onFieldFocusChanged(EditorField.Keyword, it.hasFocus) }
            .onPreviewKeyEvent { event ->
                // Tab completes when it can; otherwise it moves focus as usual.
                event.key == Key.Tab && !event.isShiftPressed && event.type == KeyEventType.KeyDown && actions.onKeywordTab()
            },
        tag = EditorTags.KEYWORD,
        message = message?.text?.resolve(),
        messageIsWarning = message?.isWarning == true,
        keyboardActions = KeyboardActions(onNext = { focus.tags.requestFocus() }),
        helpWhileFocused = {
            KeywordHelp(
                keyword = draft.keyword.text,
                suggestions = state.keywordSuggestions,
                existing = state.existingKeywords,
                onSuggestion = actions::onKeywordSuggestion,
            )
        },
    )
}

/** The strip under the focused keyword field: suggestions while empty, else existing keywords. */
@Composable
private fun KeywordHelp(
    keyword: String,
    suggestions: List<String>,
    existing: ExistingKeywords,
    onSuggestion: (String) -> Unit,
) {
    val token = SnippetsTheme.typography.monoToken
    if (keyword.isEmpty()) {
        if (suggestions.isEmpty()) return
        Row(horizontalArrangement = Arrangement.spacedBy(Dimens.chipGap)) {
            suggestions.forEach { suggestion ->
                val description = stringResource(R.string.editor_keyword_suggestion_description, suggestion)
                SuggestionChip(
                    onClick = { onSuggestion(suggestion) },
                    label = { Text(stringResource(R.string.keyword_token, suggestion), style = token) },
                    modifier = Modifier
                        .testTag(EditorTags.keywordSuggestion(suggestion))
                        .semantics { contentDescription = description },
                )
            }
        }
        return
    }
    if (existing.shown.isEmpty()) return
    val separator = stringResource(R.string.editor_keyword_existing_separator)
    val tokens = existing.shown.map { stringResource(R.string.keyword_token, it) }
    val more = if (existing.moreCount > 0) pluralStringResource(R.plurals.editor_keyword_existing_more, existing.moreCount, existing.moreCount) else null
    val line = stringResource(R.string.editor_keyword_existing, (tokens + listOfNotNull(more)).joinToString(separator))
    val description = stringResource(R.string.editor_keyword_existing_description, tokens.joinToString(", ")) + " " +
        stringResource(R.string.editor_keyword_existing_hint)
    Text(
        text = line,
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = Dimens.fieldSupportingInset)
            .semantics { contentDescription = description }
            .testTag(EditorTags.KEYWORD_EXISTING),
        style = token,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        maxLines = 1,
        softWrap = false,
    )
}

@Composable
private fun TagsInput(state: EditorUiState, draft: EditorDraft, actions: EditorActions, focus: EditorFocus) {
    TagField(
        tags = state.tags,
        input = draft.tagInput,
        onInputChange = actions::onTagInputChange,
        onCommitInput = actions::onTagCommit,
        onRemoveTag = actions::onRemoveTag,
        onRemoveLastTag = actions::onRemoveLastTag,
        caption = stringResource(R.string.editor_tags_caption),
        modifier = Modifier.onFocusChanged { actions.onFieldFocusChanged(EditorField.Tags, it.hasFocus) },
        tag = EditorTags.TAGS,
        inputModifier = Modifier.focusRequester(focus.tags),
        onEnterKey = actions::onTagEnter,
        onTabKey = actions::onTagTab,
    )
    if (state.tagCompletions.isNotEmpty()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(top = Spacing.xs),
            horizontalArrangement = Arrangement.spacedBy(Dimens.chipGap),
        ) {
            state.tagCompletions.forEach { tag ->
                val description = stringResource(R.string.editor_tags_completion_description, tag.name)
                SuggestionChip(
                    onClick = { actions.onTagCompletion(tag) },
                    label = { Text(tag.name, modifier = Modifier.clearAndSetSemantics { }) },
                    modifier = Modifier
                        .testTag(EditorTags.tagCompletion(tag.folded))
                        .semantics { contentDescription = description },
                )
            }
        }
    }
}

@Composable
private fun Switches(state: EditorUiState, actions: EditorActions, margins: PaddingValues) {
    val haptics = rememberSnippetsHaptics()
    // A list item has a 16 dp inset of its own: its text lines up with the fields.
    val direction = LocalLayoutDirection.current
    val outer = Modifier.padding(
        start = margins.calculateStartPadding(direction) - Dimens.marginCompact,
        end = margins.calculateEndPadding(direction) - Dimens.marginCompact,
    )
    SwitchRow(
        modifier = outer,
        title = stringResource(R.string.editor_enabled_title),
        checked = state.isEnabled,
        onCheckedChange = actions::onEnabledChange,
        tag = EditorTags.ENABLED,
        supportingText = stringResource(R.string.editor_enabled_supporting),
        clickLabel = stringResource(R.string.editor_enabled_click_label),
    )
    SwitchRow(
        modifier = outer,
        title = stringResource(R.string.editor_secure_title),
        checked = state.isSecure,
        onCheckedChange = { secure ->
            haptics.toggle(secure)
            actions.onSecureChange(secure)
        },
        tag = EditorTags.SECURE,
        supportingText = stringResource(R.string.editor_secure_supporting),
        enabled = !state.isConverting,
        clickLabel = stringResource(R.string.editor_secure_click_label),
    )
}

@Composable
private fun FieldCaption(caption: String) {
    Text(
        text = caption,
        modifier = Modifier.padding(bottom = Dimens.quietFieldCaptionGap),
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        style = SnippetsEditorStyles.caption,
    )
}
