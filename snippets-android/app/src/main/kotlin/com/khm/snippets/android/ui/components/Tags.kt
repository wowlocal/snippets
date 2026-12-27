package com.khm.snippets.android.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.onClick
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import com.khm.snippets.android.R
import com.khm.snippets.android.ui.icons.Glyph
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.TagFilterUi
import com.khm.snippets.android.ui.model.TagUi
import com.khm.snippets.android.ui.model.highlightedString
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsPageStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing
import com.khm.snippets.android.ui.theme.TagColor

/** Text colour and fill of [tag]: its palette slot, or the warning pair for `conflict`. */
@Composable
fun tagColorOf(tag: TagUi): TagColor = if (tag.isConflict) {
    TagColor(
        text = SnippetsTheme.colors.onWarningContainer,
        fill = SnippetsTheme.colors.warningContainer,
    )
} else {
    SnippetsTheme.tagPalette.colorFor(tag.folded)
}

/**
 * A read-only tag pill (components.md §3.1). It always carries text; the fill is opaque. The
 * `conflict` tag uses the warning colours and a warning icon.
 */
@Composable
fun TagPill(
    tag: TagUi,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tagColor = tagColorOf(tag)
    val highlightBackground = colors.tertiaryContainer
    val highlightForeground = colors.onTertiaryContainer
    val text = remember(tag, highlightBackground, highlightForeground) {
        highlightedString(tag.name, tag.highlights, highlightBackground, highlightForeground)
    }
    Row(
        modifier = modifier
            .heightIn(min = Dimens.pillMinHeight)
            .background(color = tagColor.fill, shape = MaterialTheme.shapes.small)
            .padding(horizontal = Dimens.pillPaddingHorizontal),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (tag.isConflict) {
            Glyph(SnippetsIcon.Warning, contentDescription = null, tint = tagColor.text, size = Dimens.iconPill)
            Spacer(Modifier.width(Dimens.pillIconGap))
        }
        Text(
            text = text,
            color = tagColor.text,
            style = MaterialTheme.typography.labelSmall,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * The chip row under the search bar (components.md §3.2). It does not scroll with the list.
 *
 * @param tags In display order: selected chips first, in the order they were selected, then the
 *   rest alphabetically. The caller owns that order.
 * @param onToggleTag Toggles one filter. Perform [SnippetsHaptic.TagFilterToggled] there.
 * @param onClear Removes every filter: the button after the chips. Null leaves it out.
 */
@Composable
fun TagFilterRow(
    tags: List<TagFilterUi>,
    onToggleTag: (TagUi) -> Unit,
    modifier: Modifier = Modifier,
    onClear: (() -> Unit)? = null,
    listState: LazyListState = rememberLazyListState(),
) {
    val activeCount = tags.count { it.selected }
    // Selecting a chip moves it to the front; follow it.
    var previousActiveCount by remember { mutableIntStateOf(activeCount) }
    LaunchedEffect(activeCount) {
        if (activeCount > previousActiveCount) listState.animateScrollToItem(0)
        previousActiveCount = activeCount
    }
    LazyRow(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = Dimens.filterRowMinHeight)
            .testTag(TestTags.LIBRARY_TAG_ROW),
        state = listState,
        contentPadding = PaddingValues(horizontal = Dimens.marginCompact),
        horizontalArrangement = Arrangement.spacedBy(Dimens.chipGap),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        items(items = tags, key = { it.tag.folded }) { filter ->
            TagFilterChip(
                filter = filter,
                onClick = { onToggleTag(filter.tag) },
                modifier = Modifier.animateItem(),
            )
        }
        if (onClear != null) {
            // Not a folded tag, which has no upper-case letters.
            item(key = "CLEAR") {
                val clickLabel = stringResource(R.string.tags_clear_click_label)
                TextButton(
                    onClick = onClear,
                    modifier = Modifier
                        .animateItem()
                        .testTag(TestTags.LIBRARY_FILTER_CLEAR)
                        .semantics { onClick(label = clickLabel, action = null) },
                ) {
                    Text(stringResource(R.string.tags_clear))
                }
            }
        }
    }
}

/** Opens the tag filter sheet. A dot says that a filter is on; TalkBack hears how many. */
@Composable
internal fun TagFilterButton(
    activeCount: Int,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val state = if (activeCount == 0) {
        stringResource(R.string.library_filter_state_none)
    } else {
        pluralStringResource(R.plurals.library_filter_state_active, activeCount, activeCount)
    }
    Box(modifier) {
        SnippetsIconButton(
            icon = SnippetsIcon.FilterList,
            contentDescription = stringResource(R.string.library_filter_description),
            onClick = onClick,
            tag = TestTags.LIBRARY_FILTER,
            stateDescription = state,
            clickLabel = stringResource(R.string.library_filter_click_label),
        )
        if (activeCount > 0) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(Dimens.filterDotInset)
                    .size(Dimens.filterDot)
                    .background(MaterialTheme.colorScheme.primary, CircleShape)
                    .testTag(TestTags.LIBRARY_FILTER_BADGE),
            )
        }
    }
}

/** Filled, without an outline. A selected one has a cross: tapping it takes the filter away. */
@Composable
private fun TagFilterChip(
    filter: TagFilterUi,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = MaterialTheme.colorScheme
    val tag = filter.tag
    val label = stringResource(R.string.library_tag_chip_description, tag.name)
    val onOff = stringResource(
        if (filter.selected) R.string.library_tag_chip_state_on else R.string.library_tag_chip_state_off,
    )
    val state = stringResource(
        R.string.library_tag_chip_state,
        onOff,
        pluralStringResource(R.plurals.library_count, filter.count, filter.count),
    )
    Surface(
        selected = filter.selected,
        onClick = onClick,
        modifier = modifier
            .testTag(TestTags.tagChip(tag.folded))
            .semantics {
                role = Role.Checkbox
                contentDescription = label
                stateDescription = state
            },
        shape = MaterialTheme.shapes.small,
        color = if (filter.selected) colors.secondaryContainer else colors.surfaceContainer,
        contentColor = if (filter.selected) colors.onSecondaryContainer else colors.onSurface,
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = Dimens.chipMinHeight)
                .padding(start = Spacing.m, end = if (filter.selected) Spacing.s else Spacing.m)
                .clearAndSetSemantics { },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(text = tag.name, style = MaterialTheme.typography.labelLarge, maxLines = 1)
            if (filter.selected) {
                Spacer(Modifier.width(Dimens.chipCrossGap))
                Glyph(SnippetsIcon.Close, contentDescription = null, size = Dimens.iconSmall)
            } else {
                Spacer(Modifier.width(Spacing.xs))
                Text(
                    text = filter.count.toString(),
                    style = MaterialTheme.typography.labelMedium,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                )
            }
        }
    }
}

/**
 * Content of the tag filter sheet (components.md §3.3); host it in a `ModalBottomSheet` with
 * `skipPartiallyExpanded = false` and a 640 dp maximum width. There is no Done button: handle,
 * scrim and back dismiss.
 *
 * @param tags The rows to show, alphabetical and already narrowed by [query].
 * @param libraryTagCount Number of tags in the library; the search field shows above 12, the
 *   empty state at 0.
 * @param activeFilterCount Number of active filters, for the title and the `Clear` button.
 * @param onToggleTag Applies or removes one filter immediately.
 * @param onClear Removes every filter; the sheet stays open.
 */
@Composable
fun TagFilterSheetContent(
    tags: List<TagFilterUi>,
    libraryTagCount: Int,
    activeFilterCount: Int,
    query: String,
    onQueryChange: (String) -> Unit,
    onToggleTag: (TagUi) -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val announcer = rememberAnnouncer()
    val clearedAnnouncement = stringResource(R.string.tags_cleared_announcement)
    val clearClickLabel = stringResource(R.string.tags_clear_click_label)
    Column(modifier = modifier.fillMaxWidth().testTag(TestTags.TAGS_SHEET)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                // The height of the button, so the list keeps its place when it comes and goes.
                .heightIn(min = Dimens.touchTarget)
                .padding(start = Dimens.marginCompact, end = Spacing.s),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (activeFilterCount > 0) {
                    stringResource(R.string.tags_sheet_title_count, activeFilterCount)
                } else {
                    stringResource(R.string.tags_sheet_title)
                },
                modifier = Modifier
                    .weight(1f)
                    .testTag(TestTags.TAGS_TITLE)
                    .semantics { heading() },
                style = SnippetsPageStyles.title,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (activeFilterCount > 0) {
                TextButton(
                    onClick = {
                        onClear()
                        announcer.announce(clearedAnnouncement)
                    },
                    modifier = Modifier
                        .testTag(TestTags.TAGS_CLEAR)
                        .semantics { onClick(label = clearClickLabel, action = null) },
                ) {
                    Text(stringResource(R.string.tags_clear))
                }
            }
        }
        if (libraryTagCount == 0) {
            EmptyState(
                tagArea = "tags",
                title = stringResource(R.string.tags_empty_title),
                message = stringResource(R.string.tags_empty_message),
                icon = SnippetsIcon.Label,
                modifier = Modifier.padding(vertical = Spacing.xl),
            )
            return@Column
        }
        if (libraryTagCount > TAG_SEARCH_THRESHOLD) {
            SearchField(
                query = query,
                onQueryChange = onQueryChange,
                placeholder = stringResource(R.string.tags_search_placeholder),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
                fieldTag = TestTags.TAGS_SEARCH,
            )
        }
        if (tags.isEmpty()) {
            Text(
                text = stringResource(R.string.tags_no_match, query),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = Dimens.marginCompact, vertical = Spacing.xl)
                    .testTag(TestTags.TAGS_NO_MATCH),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        } else {
            LazyColumn(modifier = Modifier.weight(1f, fill = false)) {
                items(items = tags, key = { it.tag.folded }) { filter ->
                    TagSheetRow(filter = filter, onToggle = { onToggleTag(filter.tag) })
                }
            }
        }
        Text(
            text = stringResource(R.string.tags_footer),
            modifier = Modifier
                .fillMaxWidth()
                .padding(Dimens.marginCompact)
                .testTag(TestTags.TAGS_FOOTER),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The filter sheet offers its search field when the library has more tags than this. */
const val TAG_SEARCH_THRESHOLD = 12

@Composable
private fun TagSheetRow(
    filter: TagFilterUi,
    onToggle: () -> Unit,
) {
    val tag = filter.tag
    val value = pluralStringResource(
        if (filter.selected) R.plurals.tags_row_value_selected else R.plurals.tags_row_value_not_selected,
        filter.count,
        filter.count,
    )
    val clickLabel = stringResource(
        if (filter.selected) R.string.tags_row_click_remove else R.string.tags_row_click_apply,
    )
    // The name alone: a label icon on every row of a list of tags says nothing.
    Row(
        modifier = Modifier
            .testTag(TestTags.tagsRow(tag.folded))
            .toggleable(value = filter.selected, role = Role.Checkbox, onValueChange = { onToggle() })
            .semantics {
                contentDescription = tag.name
                stateDescription = value
                onClick(label = clickLabel, action = null)
            }
            .fillMaxWidth()
            .heightIn(min = Dimens.touchTarget)
            .padding(horizontal = Dimens.marginCompact, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = tag.name,
            modifier = Modifier
                .weight(1f)
                .clearAndSetSemantics { },
            style = SnippetsPageStyles.rowName,
            color = MaterialTheme.colorScheme.onSurface,
        )
        Text(
            text = filter.count.toString(),
            modifier = Modifier
                .padding(horizontal = Spacing.l)
                .clearAndSetSemantics { },
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Checkbox(checked = filter.selected, onCheckedChange = null, modifier = Modifier.clearAndSetSemantics { })
    }
}
