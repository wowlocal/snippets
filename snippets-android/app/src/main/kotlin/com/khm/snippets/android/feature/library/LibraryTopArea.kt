package com.khm.snippets.android.feature.library

import android.content.res.Configuration
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Dp
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.SyncMenuAction
import com.khm.snippets.android.feature.shared.SyncPresentation
import com.khm.snippets.android.feature.shared.requestFocusIfAttached
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.ui.components.LibraryMoreButton
import com.khm.snippets.android.ui.components.LibrarySearchBar
import com.khm.snippets.android.ui.components.SnippetsMenuItem
import com.khm.snippets.android.ui.components.TagFilterRow
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.LibraryTitleStyle
import com.khm.snippets.android.ui.theme.Spacing

/** What the top area reports about its search field. The search is open with the focus or a query. */
@Stable
internal class LibrarySearch(
    val focus: FocusRequester,
    val onFocused: () -> Unit,
    /** Nothing in the top area has the focus any more. */
    val onLeft: () -> Unit,
    val onClose: () -> Unit,
)

/**
 * The part above the list (components.md §3.2, §4.1): the title row, which scrolls away, the
 * search bar, which never does, and the tag row, which is there on demand. [top] says how much of
 * the title and the tags shows; [contentModifier] is the centred maximum width.
 *
 * A short window has no title row, and More is in the search bar there.
 *
 * With a hardware keyboard Android gives the first focus of a window to the first thing in it that
 * takes one: at launch, and again after every system prompt. That would be in here. It goes to
 * [firstRowFocus] instead (§8), while there are rows. The field is still one Shift+Tab, `Up` or
 * Ctrl+F away.
 */
@Composable
internal fun LibraryTopArea(
    query: String,
    state: LibraryUiState,
    actions: LibraryActions,
    top: LibraryTopState,
    search: LibrarySearch,
    searchOpen: Boolean,
    hasTitle: Boolean,
    firstRowFocus: FocusRequester,
    topInset: Dp,
    modifier: Modifier = Modifier,
    contentModifier: Modifier = Modifier,
) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val content by rememberUpdatedState(state.content)
    val tagsAreOut by remember(top) { derivedStateOf { top.tags > 0f } }
    val menu: @Composable () -> Unit = {
        LibraryMoreMenu(
            expanded = menuOpen,
            onDismiss = { menuOpen = false },
            syncAction = state.syncMenu,
            actions = actions,
        )
    }
    Box(
        modifier = modifier
            .padding(top = topInset)
            .onFocusChanged { if (!it.hasFocus) search.onLeft() }
            .focusProperties {
                onEnter = {
                    // `Down` is the window's own request, `Next` a Tab from nowhere. Nothing lies above this area.
                    val isFromWindow = requestedFocusDirection == FocusDirection.Down || requestedFocusDirection == FocusDirection.Next
                    if (isFromWindow) {
                        when (content) {
                            // The rows are not there yet; `LibraryDestination` gives the first one the focus.
                            is LibraryContent.Loading -> cancelFocusChange()
                            LibraryContent.Rows -> if (!firstRowFocus.requestFocusIfAttached()) cancelFocusChange()
                            is LibraryContent.Empty -> Unit
                        }
                    }
                }
            }
            .focusGroup(),
        contentAlignment = Alignment.TopCenter,
    ) {
        Layout(
            contents = listOf(
                { if (hasTitle) LibraryTitleRow { LibraryMoreButton(onClick = { menuOpen = true }, menu = menu) } },
                {
                    LibrarySearchBar(
                        query = query,
                        onQueryChange = actions::onQueryChange,
                        onMoreClick = if (hasTitle) null else ({ menuOpen = true }),
                        modifier = Modifier
                            .padding(horizontal = Dimens.marginCompact)
                            .padding(top = Dimens.searchBarTopGap, bottom = Dimens.searchBarBottomGap),
                        focusRequester = search.focus,
                        moreMenu = menu,
                        isOpen = searchOpen,
                        onFocusChange = { if (it) search.onFocused() },
                        onClose = search.onClose,
                        activeFilterCount = state.activeFilterCount,
                        onOpenFilters = if (state.offersFilters) actions::onOpenTagSheet else null,
                    )
                },
                {
                    // Also while the row closes, with what it showed.
                    if (state.offersFilters && (state.showsTagRow(searchOpen) || tagsAreOut)) {
                        TagFilterRow(
                            tags = state.tagRow(searchOpen),
                            onToggleTag = actions::onToggleTag,
                            onClear = if (searchOpen || state.activeFilterCount == 0) null else actions::onClearFilters,
                        )
                    }
                },
            ),
            modifier = contentModifier.clipToBounds(),
        ) { (titles, bars, tagRows), constraints ->
            val row = Constraints(minWidth = constraints.maxWidth, maxWidth = constraints.maxWidth)
            val title = titles.firstOrNull()?.measure(row)
            val bar = bars.first().measure(row)
            val tags = tagRows.firstOrNull()?.measure(row)
            top.onMeasured(titleHeight = title?.height ?: 0, tagsHeight = tags?.height ?: 0)
            val titlePx = top.titlePx
            val tagsPx = top.tagsPx
            layout(constraints.maxWidth, titlePx + bar.height + tagsPx) {
                // What does not show is not placed either: no focus and no screen reader finds it.
                if (title != null && titlePx > 0) title.placeWithLayer(0, titlePx - title.height) { alpha = top.title }
                bar.place(0, titlePx)
                if (tags != null && tagsPx > 0) tags.placeWithLayer(0, titlePx + bar.height) { alpha = top.tags }
            }
        }
    }
}

@Composable
private fun LibraryTitleRow(more: @Composable () -> Unit) {
    Row(
        modifier = Modifier
            .heightIn(min = Dimens.libraryTitleMinHeight)
            .padding(start = Dimens.marginCompact, end = Spacing.xs),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.library_pane_title),
            modifier = Modifier
                .weight(1f)
                .testTag(TestTags.LIBRARY_TITLE)
                .semantics { heading() },
            color = MaterialTheme.colorScheme.onSurface,
            style = LibraryTitleStyle,
        )
        more()
    }
}

/** LIB-MORE (screens-library-editor.md §3): flat and short. What Settings has is one item that leads there. */
@Composable
private fun LibraryMoreMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    syncAction: SyncMenuAction,
    actions: LibraryActions,
) {
    val configuration = LocalConfiguration.current
    val hasHardwareKeyboard = configuration.keyboard != Configuration.KEYBOARD_NOKEYS &&
        configuration.hardKeyboardHidden == Configuration.HARDKEYBOARDHIDDEN_NO
    fun item(action: () -> Unit): () -> Unit = {
        onDismiss()
        action()
    }
    DropdownMenu(expanded = expanded, onDismissRequest = onDismiss) {
        SnippetsMenuItem(
            label = stringResource(R.string.library_menu_new_from_clipboard),
            icon = SnippetsIcon.ContentPaste,
            action = LibraryTags.ACTION_NEW_FROM_CLIPBOARD,
            onClick = item(actions::onNewFromClipboard),
        )
        SnippetsMenuItem(
            label = stringResource(R.string.library_menu_transfer),
            icon = SnippetsIcon.FileOpen,
            action = LibraryTags.ACTION_TRANSFER,
            onClick = item(actions::onOpenBackup),
        )
        SnippetsMenuItem(
            label = syncMenuTitle(syncAction),
            icon = SnippetsIcon.Sync,
            action = LibraryTags.ACTION_SYNC,
            onClick = item(actions::onSyncMenuAction),
        )
        if (hasHardwareKeyboard) {
            SnippetsMenuItem(
                label = stringResource(R.string.library_menu_shortcuts),
                icon = SnippetsIcon.Keyboard,
                action = LibraryTags.ACTION_SHORTCUTS,
                onClick = item(actions::onShowKeyboardShortcuts),
            )
        }
        SnippetsMenuItem(
            label = stringResource(R.string.library_menu_settings),
            icon = SnippetsIcon.Settings,
            action = LibraryTags.ACTION_SETTINGS,
            onClick = item(actions::onOpenSettings),
        )
    }
}

/** The title of the menu's sync item, first match (§3). */
@Composable
internal fun syncMenuTitle(action: SyncMenuAction): String = when (action) {
    is SyncMenuAction.Recovery -> stringResource(SyncPresentation.recoveryTitle(action.action))
    SyncMenuAction.OpenSyncSettings -> stringResource(R.string.sync_action_open_settings)
    SyncMenuAction.SyncNow -> stringResource(R.string.sync_action_sync_now)
    is SyncMenuAction.TurnOn -> stringResource(R.string.sync_action_turn_on, action.provider.resolve())
    SyncMenuAction.SetUp -> stringResource(R.string.sync_action_set_up)
}
