package com.khm.snippets.android.feature.editor

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.calculateEndPadding
import androidx.compose.foundation.layout.calculateStartPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import com.khm.snippets.android.R
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.ui.components.ErrorBanner
import com.khm.snippets.android.ui.components.SecureCopyCountdown
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.SnippetsSnackbarHost
import com.khm.snippets.android.ui.components.TestTags
import com.khm.snippets.android.ui.components.WarningBanner
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.model.CountdownUi
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.SnippetsEditorStyles
import com.khm.snippets.android.ui.theme.SnippetsTheme
import com.khm.snippets.android.ui.theme.Spacing

/** The two tabs of the phone editor (DESIGN.md D10). */
enum class EditorTab { Content, Details }

/** Focus targets the destination moves focus to (new entry, reveal, Next, Ctrl+E). */
class EditorFocus {
    val name = FocusRequester()
    val body = FocusRequester()
    val secureBody = FocusRequester()
    val keyword = FocusRequester()
    val tags = FocusRequester()
}

/**
 * EDIT (screens-library-editor.md §6): the bar (Up, the `Content` / `Details` tabs on phones, Copy, More), the countdown
 * row or save-error banner, and the page: the name as its heading and the fields, in a detail pane as one form. Autosave
 * only: back is never intercepted.
 */
@Composable
fun EditorScreen(
    state: EditorUiState,
    draft: EditorDraft,
    countdown: CountdownUi?,
    actions: EditorActions,
    isTwoPane: Boolean,
    onBack: () -> Unit,
    focus: EditorFocus,
    onClearClipboardNow: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var tab by rememberSaveable { mutableStateOf(EditorTab.Content) }
    val scroll = rememberScrollState()
    val untitled = stringResource(R.string.library_row_untitled)
    val title = state.title.ifBlank { untitled }
    val snackbars = LocalAppSnackbars.current
    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .semantics { paneTitle = title }
            .testTag(EditorTags.SCREEN),
        topBar = {
            EditorBar(
                isScrolled = { scroll.value > 0 },
                up = { if (!isTwoPane) UpButton(onBack) },
                tabs = {
                    if (!isTwoPane) {
                        EditorTabs(
                            selected = tab,
                            onSelect = {
                                // Each tab starts at its top, in the same frame.
                                if (it != tab) scroll.dispatchRawDelta(-scroll.value.toFloat())
                                tab = it
                            },
                            hasWarning = state.hasKeywordWarning,
                        )
                    }
                },
                actions = { BarActions(state, actions) },
            )
        },
        // In two panes the list pane hosts the window's snackbars.
        snackbarHost = { if (!isTwoPane) SnippetsSnackbarHost(snackbars.controller.hostState) },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        val direction = LocalLayoutDirection.current
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(
                    top = padding.calculateTopPadding(),
                    start = padding.calculateStartPadding(direction),
                    end = padding.calculateEndPadding(direction),
                ),
        ) {
            if (countdown != null) SecureCopyCountdown(state = countdown, onClearNow = onClearClipboardNow)
            state.saveError?.let { ErrorBanner(it.resolve(), EditorTags.SAVE_ERROR) }
            if (state.isKeptAsOrdinary) WarningBanner(stringResource(R.string.editor_kept_as_ordinary), EditorTags.KEPT_AS_ORDINARY)
            EditorPage(tab.takeIf { !isTwoPane }, state, draft, actions, focus, scroll)
        }
    }
    AppDialogHost(dialog = state.dialog, onConfirm = actions::onConfirmDialog, onDismiss = actions::onDismissDialog)
}

/**
 * The bar of the editor: no title, the name is the heading of the page under it. The tabs stand between [up] and
 * [actions] when they fit there, otherwise, and with large text, in a row of their own. Measured, so that it holds in
 * every window and language.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EditorBar(
    isScrolled: () -> Boolean,
    up: @Composable () -> Unit,
    tabs: @Composable () -> Unit,
    actions: @Composable () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    val line = colors.outlineVariant
    val isLargeText = LocalDensity.current.fontScale > Dimens.largeFontScale
    Layout(
        contents = listOf(up, tabs, actions),
        modifier = Modifier
            .fillMaxWidth()
            .background(colors.surface)
            .drawBehind {
                val height = Dimens.borderThin.toPx()
                if (isScrolled()) drawRect(line, Offset(0f, size.height - height), Size(size.width, height))
            }
            .windowInsetsPadding(TopAppBarDefaults.windowInsets)
            .padding(horizontal = Spacing.xs)
            .semantics { isTraversalGroup = true },
    ) { (upParts, tabParts, actionParts), constraints ->
        val loose = constraints.copy(minWidth = 0, minHeight = 0)
        val barHeight = Dimens.editorBarHeight.roundToPx()
        val start = upParts.map { it.measure(loose) }
        val end = actionParts.map { it.measure(loose) }
        val startWidth = start.sumOf { it.width }
        val endWidth = end.sumOf { it.width }
        val room = (constraints.maxWidth - startWidth - endWidth).coerceAtLeast(0)
        val isBeside = !isLargeText && tabParts.sumOf { it.maxIntrinsicWidth(barHeight) } <= room
        val middle = tabParts.map { it.measure(loose.copy(maxWidth = if (isBeside) room else constraints.maxWidth)) }
        layout(constraints.maxWidth, barHeight + if (isBeside) 0 else middle.sumOf { it.height }) {
            start.forEach { it.placeRelative(0, (barHeight - it.height) / 2) }
            middle.forEach { if (isBeside) it.placeRelative(startWidth, (barHeight - it.height) / 2) else it.placeRelative(0, barHeight) }
            end.forEach { it.placeRelative(constraints.maxWidth - endWidth, (barHeight - it.height) / 2) }
        }
    }
}

@Composable
private fun UpButton(onBack: () -> Unit) = SnippetsIconButton(
    icon = SnippetsIcon.ArrowBack,
    contentDescription = stringResource(R.string.action_back),
    onClick = onBack,
    tag = TestTags.TOPBAR_BACK,
    tint = MaterialTheme.colorScheme.onSurface,
)

@Composable
private fun BarActions(state: EditorUiState, actions: EditorActions) {
    var menuOpen by rememberSaveable { mutableStateOf(false) }
    val tint = MaterialTheme.colorScheme.onSurface
    Row {
        SnippetsIconButton(
            icon = when {
                state.isSecure -> SnippetsIcon.LockOpen
                state.showsCopiedCheck -> SnippetsIcon.Check
                else -> SnippetsIcon.ContentCopy
            },
            contentDescription = stringResource(if (state.isSecure) R.string.editor_copy_secure else R.string.editor_copy),
            onClick = actions::onCopy,
            tag = EditorTags.COPY,
            tint = tint,
        )
        Box {
            SnippetsIconButton(
                icon = SnippetsIcon.MoreVert,
                contentDescription = stringResource(R.string.action_more),
                onClick = {
                    actions.onMenuOpened()
                    menuOpen = true
                },
                tag = EditorTags.MORE,
                tint = tint,
            )
            EditorMoreMenu(
                expanded = menuOpen,
                onDismiss = { menuOpen = false },
                isSecure = state.isSecure,
                isPinned = state.isPinned,
                actions = actions,
            )
        }
    }
}

@Composable
private fun EditorTabs(selected: EditorTab, onSelect: (EditorTab) -> Unit, hasWarning: Boolean) {
    val detailsWarning = stringResource(R.string.editor_tab_details_warning)
    Row(Modifier.selectableGroup()) {
        TextTab(
            label = stringResource(R.string.editor_tab_content),
            isSelected = selected == EditorTab.Content,
            onClick = { onSelect(EditorTab.Content) },
            modifier = Modifier.testTag(EditorTags.TAB_CONTENT),
        )
        TextTab(
            label = stringResource(R.string.editor_tab_details),
            isSelected = selected == EditorTab.Details,
            onClick = { onSelect(EditorTab.Details) },
            modifier = Modifier
                .testTag(EditorTags.TAB_DETAILS)
                .then(if (hasWarning) Modifier.semantics { contentDescription = detailsWarning } else Modifier),
        ) {
            if (hasWarning) {
                Spacer(Modifier.width(Spacing.s))
                Box(
                    modifier = Modifier
                        .size(Dimens.warningDot)
                        .background(SnippetsTheme.colors.warning, CircleShape)
                        .testTag(EditorTags.TAB_DETAILS_DOT),
                )
            }
        }
    }
}

/** A tab that is only its label, with a line under it while it is selected. */
@Composable
private fun TextTab(label: String, isSelected: Boolean, onClick: () -> Unit, modifier: Modifier, trailing: @Composable () -> Unit = {}) {
    val colors = MaterialTheme.colorScheme
    Row(
        modifier = modifier
            .heightIn(min = Dimens.touchTarget)
            .clip(MaterialTheme.shapes.small)
            .selectable(selected = isSelected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = Dimens.editorTabPadding, vertical = Spacing.s),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.drawBehind {
                if (!isSelected) return@drawBehind
                val top = size.height + Dimens.editorTabLineGap.toPx()
                val height = Dimens.borderThick.toPx()
                drawRoundRect(colors.primary, Offset(0f, top), Size(size.width, height), CornerRadius(height / 2))
            },
        ) {
            // The bolder label holds the width, so that a selection moves nothing.
            Text(label, Modifier.alpha(0f).clearAndSetSemantics { }, style = SnippetsEditorStyles.selectedTab, maxLines = 1)
            Text(
                text = label,
                color = if (isSelected) colors.onSurface else colors.onSurfaceVariant,
                style = if (isSelected) SnippetsEditorStyles.selectedTab else SnippetsEditorStyles.tab,
                maxLines = 1,
            )
        }
        trailing()
    }
}
