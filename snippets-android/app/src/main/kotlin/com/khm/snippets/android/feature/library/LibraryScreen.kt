package com.khm.snippets.android.feature.library

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.pulltorefresh.PullToRefreshBox
import androidx.compose.material3.pulltorefresh.PullToRefreshDefaults
import androidx.compose.material3.pulltorefresh.rememberPullToRefreshState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.zIndex
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.WidthClass
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.NewSnippetFab
import com.khm.snippets.android.ui.components.ErrorBanner
import com.khm.snippets.android.ui.components.SecureCopyCountdown
import com.khm.snippets.android.ui.components.SnippetsSnackbarHost
import com.khm.snippets.android.ui.model.CountdownUi
import com.khm.snippets.android.ui.theme.Dimens

/**
 * LIB — the library (screens-library-editor.md §1 to §5): title, search bar, tags on demand,
 * countdown card, then the scrolling list (sync row, `Pinned`, rows, count footer) or an empty
 * state, under pull to refresh. The FAB, sheets and dialogs belong to it as well.
 *
 * @param query The search text, read from the ViewModel's snapshot state so typing never waits.
 * @param searchOpen The search field has the focus or a query, or is about to get the focus.
 * @param selectedId The entry the detail pane shows (two-pane only).
 * @param showsSnackbars This pane hosts the window's snackbars (always, in every layout).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun LibraryScreen(
    state: LibraryUiState,
    query: String,
    countdown: CountdownUi?,
    actions: LibraryActions,
    layout: WindowLayout,
    isTwoPane: Boolean,
    selectedId: String?,
    onSelect: (String) -> Unit,
    search: LibrarySearch,
    searchOpen: Boolean,
    firstRowFocus: FocusRequester,
    onRowFocused: (String?) -> Unit,
    returnRow: String?,
    returnFocus: FocusRequester,
    onRowLeft: (String) -> Unit,
    modifier: Modifier = Modifier,
    listState: LazyListState = rememberLazyListState(),
) {
    val snackbars = LocalAppSnackbars.current
    val hasRows = state.content == LibraryContent.Rows
    val isScrolled by remember(listState) { derivedStateOf { listState.canScrollBackward } }
    val imeVisible = WindowInsets.isImeVisible
    val keyboard = LocalSoftwareKeyboardController.current
    val top = rememberLibraryTopState(
        list = listState,
        searchOpen = searchOpen,
        showsTags = state.showsTagRow(searchOpen),
        hasRows = hasRows,
        isReady = state.content !is LibraryContent.Loading,
    )
    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag(LibraryTags.SCREEN),
        snackbarHost = {
            SnippetsSnackbarHost(snackbars.controller.hostState, compact = !isTwoPane && layout.widthClass == WidthClass.Compact)
        },
        floatingActionButton = {
            if (state.showFab && !imeVisible) {
                NewSnippetFab(onClick = actions::onNewSnippet, small = layout.isShort)
            }
        },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        val direction = LocalLayoutDirection.current
        val paneTitle = stringResource(R.string.library_pane_title)
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(start = padding.calculateStartPadding(direction), end = padding.calculateEndPadding(direction))
                .nestedScroll(top.connection)
                .pointerInput(top) { top.watchPointer(this) }
                .semantics { this.paneTitle = paneTitle },
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            val contentWidth = Modifier
                .fillMaxWidth()
                .then(if (isTwoPane) Modifier else Modifier.widthIn(max = Dimens.contentMaxWidthMedium))
            LibraryTopArea(
                query = query,
                state = state,
                actions = actions,
                top = top,
                search = search,
                searchOpen = searchOpen,
                hasTitle = !layout.isShort,
                firstRowFocus = firstRowFocus,
                topInset = padding.calculateTopPadding(),
                modifier = Modifier.fillMaxWidth(),
                contentModifier = contentWidth,
            )
            state.saveError?.let { ErrorBanner(it.resolve(), LibraryTags.SAVE_ERROR) }
            if (countdown != null) {
                SecureCopyCountdown(state = countdown, onClearNow = actions::onClearClipboardNow, modifier = contentWidth)
            }
            if (hasRows && isScrolled) ScrolledUnderLine()
            val pullState = rememberPullToRefreshState()
            PullToRefreshBox(
                isRefreshing = state.isRefreshing,
                onRefresh = actions::onRefresh,
                modifier = contentWidth.weight(1f),
                state = pullState,
                indicator = {
                    PullToRefreshDefaults.Indicator(
                        state = pullState,
                        isRefreshing = state.isRefreshing,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .testTag(LibraryTags.REFRESH),
                        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                        color = MaterialTheme.colorScheme.primary,
                    )
                },
            ) {
                when (val content = state.content) {
                    is LibraryContent.Loading -> LibraryLoading(showSpinner = content.showSpinner)
                    LibraryContent.Rows -> LibraryList(
                        state = state,
                        actions = actions,
                        isTwoPane = isTwoPane,
                        selectedId = selectedId,
                        onSelect = onSelect,
                        listState = listState,
                        onDragged = {
                            // The keyboard would cover half of the rows. Without a query there is nothing to come back to.
                            if (searchOpen && query.isEmpty()) {
                                top.keepTitleAway()
                                search.onClose()
                            } else {
                                keyboard?.hide()
                            }
                        },
                        bottomPadding = padding.calculateBottomPadding() +
                            if (state.showFab) Dimens.listBottomPaddingWithFab else Dimens.listBottomPadding,
                        firstRowFocus = firstRowFocus,
                        onRowFocused = onRowFocused,
                        returnRow = returnRow,
                        returnFocus = returnFocus,
                        onRowLeft = onRowLeft,
                    )
                    is LibraryContent.Empty -> LibraryEmpty(
                        reason = content.reason,
                        state = state,
                        actions = actions,
                        bottomPadding = padding.calculateBottomPadding(),
                    )
                }
            }
        }
    }
    LibrarySheets(state = state, actions = actions)
    AppDialogHost(dialog = state.dialog, onConfirm = actions::onConfirmDialog, onDismiss = actions::onDismissDialog)
}

/** Where rows go under the top area. It takes no room, so the list does not move when it comes. */
@Composable
private fun ScrolledUnderLine() {
    val color = MaterialTheme.colorScheme.outlineVariant
    Spacer(
        Modifier
            .fillMaxWidth()
            .zIndex(1f)
            .drawBehind { drawLine(color, Offset.Zero, Offset(size.width, 0f), Dimens.borderThin.toPx()) },
    )
}

@Composable
private fun LibraryLoading(showSpinner: Boolean) {
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        if (showSpinner) {
            val description = stringResource(R.string.library_loading)
            CircularProgressIndicator(
                modifier = Modifier
                    .size(Dimens.spinnerEmptyState)
                    .testTag(LibraryTags.LOADING)
                    .semantics { contentDescription = description },
                strokeWidth = Dimens.spinnerStroke,
            )
        }
    }
}
