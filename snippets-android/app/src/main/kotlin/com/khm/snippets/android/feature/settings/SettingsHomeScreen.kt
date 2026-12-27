package com.khm.snippets.android.feature.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.icloud.ICloudFlowState
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.nav.WidthClass
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.components.PlainRow
import com.khm.snippets.android.ui.components.SearchField
import com.khm.snippets.android.ui.components.SectionHeader
import com.khm.snippets.android.ui.components.SettingsGroupSpace
import com.khm.snippets.android.ui.components.SettingsRow
import com.khm.snippets.android.ui.components.SettingsRowKind
import com.khm.snippets.android.ui.components.SnippetsIconButton
import com.khm.snippets.android.ui.components.SnippetsSnackbarHost
import com.khm.snippets.android.ui.icons.SnippetsIcon
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Spacing
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The `settings` entry: the list pane on large windows, a screen of its own on a phone. */
@Composable
fun SettingsHomeDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, highlight: SettingsHighlight) {
    val resources = LocalResources.current
    val viewModel: SettingsHomeViewModel = viewModel(factory = SettingsHomeViewModel.factory(container, resources::getString))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val focusManager = LocalFocusManager.current
    val git by container.gitFlow.state.collectAsStateWithLifecycle()
    val iCloud by (container.iCloudFlow?.state ?: NoICloudFlow).collectAsStateWithLifecycle()
    // The steps run in the pane beside it, which must not be left meanwhile (screens-git.md §1).
    val isLocked = layout.isTwoPane && (git.isRunning || iCloud.isBlocking)
    val selected = if (layout.isTwoPane) SettingsPane.entries.firstOrNull { it.route == navigator.settingsPane } else null

    // Two panes never show an empty one: Sync is preselected, also after a phone grew into one.
    LaunchedEffect(layout.isTwoPane, navigator.settingsPane) {
        // While it leaves the screen it is still composed: a pane opened then would replace the editor under it.
        if (layout.isTwoPane && navigator.isInSettings && navigator.settingsPane == null) navigator.openSettingsPane(SettingsSyncRoute, isTwoPane = true)
    }

    // On a phone an open pane is on its way in and has the back button; in two panes only what lies on the pane goes first.
    val isInFront = if (layout.isTwoPane) !navigator.hasPushedSettings else navigator.settingsPane == null
    BackHandler(enabled = viewModel.isSearching && isInFront, onBack = viewModel::onSearchClose)

    SettingsHomeScreen(
        state = state,
        query = viewModel.query,
        isSearching = viewModel.isSearching,
        results = viewModel.results,
        layout = layout,
        selected = selected,
        isLocked = isLocked,
        onQueryChange = viewModel::onQueryChange,
        onSearchOpen = viewModel::onSearchOpen,
        onSearchClose = viewModel::onSearchClose,
        onOpen = { navigator.openSettingsPane(it.route, layout.isTwoPane) },
        onOpenResult = { result ->
            focusManager.clearFocus()
            highlight.target = result.pane to result.target
            navigator.openSettingsPane(result.pane.route, layout.isTwoPane)
        },
        onBack = { if (layout.isTwoPane) navigator.leaveSettings() else navigator.back(isTwoPane = false) },
    )
}

private val NoICloudFlow: StateFlow<ICloudFlowState> = MutableStateFlow(ICloudFlowState())

/**
 * SET (screens-settings-data.md §1, §2): the panes in three groups, each with its live state, or
 * the matches of the query.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsHomeScreen(
    state: SettingsHomeUiState,
    query: String,
    isSearching: Boolean,
    results: List<SettingsResultUi>,
    layout: WindowLayout,
    selected: SettingsPane?,
    onQueryChange: (String) -> Unit,
    onSearchOpen: () -> Unit,
    onSearchClose: () -> Unit,
    onOpen: (SettingsPane) -> Unit,
    onOpenResult: (SettingsResultUi) -> Unit,
    onBack: () -> Unit,
    isLocked: Boolean = false,
) {
    val title = stringResource(R.string.settings_title)
    val scroll = rememberScrollState()
    val snackbars = LocalAppSnackbars.current
    Scaffold(
        modifier = Modifier
            .fillMaxSize()
            .semantics { paneTitle = title }
            .testTag(SettingsTags.SCREEN),
        topBar = {
            SettingsBar(title, query, isSearching, isLocked, scroll, onQueryChange, onSearchOpen, onSearchClose, onBack)
        },
        snackbarHost = {
            SnippetsSnackbarHost(snackbars.controller.hostState, compact = !layout.isTwoPane && layout.widthClass == WidthClass.Compact)
        },
        contentWindowInsets = WindowInsets.safeDrawing,
        containerColor = MaterialTheme.colorScheme.surface,
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .verticalScroll(scroll)
                .padding(padding)
                .imePadding(),
            contentAlignment = Alignment.TopCenter,
        ) {
            Column(
                modifier = Modifier
                    .then(if (layout.isTwoPane) Modifier else Modifier.widthIn(max = Dimens.contentMaxWidthMedium))
                    .fillMaxWidth()
                    .padding(bottom = Dimens.listBottomPadding),
            ) {
                if (query.isBlank()) SettingsSections(state, selected, isLocked, onOpen) else SettingsResults(query, results, isLocked, onOpenResult)
            }
        }
    }
}

/**
 * The title, with the search as an icon. The icon turns the bar into the field and brings the
 * keyboard; the arrow in the field closes the search again. The bar keeps its height, so the list
 * does not move.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SettingsBar(
    title: String,
    query: String,
    isSearching: Boolean,
    isLocked: Boolean,
    scroll: ScrollState,
    onQueryChange: (String) -> Unit,
    onSearchOpen: () -> Unit,
    onSearchClose: () -> Unit,
    onBack: () -> Unit,
) {
    val field = remember { FocusRequester() }
    val opener = remember { FocusRequester() }
    var wasSearching by remember { mutableStateOf(isSearching) }
    // Only the user's own step moves the focus: a search that is shown again brings no keyboard.
    LaunchedEffect(isSearching) {
        if (isSearching != wasSearching) (if (isSearching) field else opener).requestFocus()
        wasSearching = isSearching
    }
    val searchLabel = stringResource(R.string.settings_search_placeholder)
    if (!isSearching) {
        TopAppBar(
            title = { BarTitle(title) },
            modifier = Modifier.lineWhenScrolled(scroll),
            navigationIcon = { UpButton(onBack, if (isLocked) stringResource(R.string.git_back_blocked) else null) },
            actions = {
                SnippetsIconButton(
                    icon = SnippetsIcon.Search,
                    contentDescription = searchLabel,
                    onClick = onSearchOpen,
                    modifier = Modifier.focusRequester(opener),
                    tag = SettingsTags.SEARCH_OPEN,
                )
            },
            colors = settingsBarColors(),
        )
        return
    }
    Box(
        modifier = Modifier
            .lineWhenScrolled(scroll)
            .background(MaterialTheme.colorScheme.surface)
            .fillMaxWidth()
            .windowInsetsPadding(TopAppBarDefaults.windowInsets)
            .heightIn(min = TopAppBarDefaults.TopAppBarExpandedHeight),
        contentAlignment = Alignment.Center,
    ) {
        SearchField(
            query = query,
            onQueryChange = onQueryChange,
            placeholder = searchLabel,
            modifier = Modifier
                .widthIn(max = Dimens.contentMaxWidthMedium)
                .fillMaxWidth()
                .padding(horizontal = Spacing.s, vertical = Spacing.xs),
            fieldTag = SettingsTags.SEARCH,
            clearTag = SettingsTags.SEARCH_CLEAR,
            focusRequester = field,
            leading = {
                SnippetsIconButton(
                    icon = SnippetsIcon.ArrowBack,
                    contentDescription = stringResource(R.string.settings_search_close),
                    onClick = onSearchClose,
                    tag = SettingsTags.SEARCH_CLOSE,
                )
            },
        )
    }
}

@Composable
private fun SettingsSections(state: SettingsHomeUiState, selected: SettingsPane?, isLocked: Boolean, onOpen: (SettingsPane) -> Unit) {
    for (section in SettingsSection.entries) {
        if (section != SettingsSection.entries.first()) SettingsGroupSpace()
        for (pane in section.panes) {
            val row = state.rows[pane]
            val isSelected = pane == selected
            Box(
                modifier = if (isSelected) {
                    Modifier
                        .padding(horizontal = Dimens.rowSelectedInset)
                        .clip(MaterialTheme.shapes.medium)
                        .background(MaterialTheme.colorScheme.secondaryContainer)
                } else {
                    Modifier
                },
            ) {
                SettingsRow(
                    key = pane.key,
                    title = stringResource(pane.titleRes),
                    modifier = if (selected != null) Modifier.semantics { this.selected = isSelected } else Modifier,
                    kind = when {
                        isLocked -> SettingsRowKind.Disabled
                        row?.needsAttention == true -> SettingsRowKind.Attention
                        else -> SettingsRowKind.Navigation
                    },
                    icon = pane.icon,
                    detail = row?.detail?.resolve(),
                    detailIsError = row?.isError == true,
                    startInset = if (isSelected) Dimens.rowSelectedInset else Spacing.none,
                    onClick = { onOpen(pane) },
                )
            }
        }
    }
}

@Composable
private fun SettingsResults(query: String, results: List<SettingsResultUi>, isLocked: Boolean, onOpen: (SettingsResultUi) -> Unit) {
    if (results.isEmpty()) {
        Text(
            text = stringResource(R.string.settings_search_empty, query.trim()),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = Dimens.marginCompact, vertical = Spacing.xl)
                .testTag(SettingsTags.SEARCH_EMPTY),
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.bodyMedium,
            textAlign = TextAlign.Center,
        )
        return
    }
    SectionHeader(stringResource(R.string.settings_search_header), tag = SettingsTags.SEARCH_HEADER)
    for (result in results) {
        PlainRow(
            title = result.title,
            modifier = Modifier
                .clickable(enabled = !isLocked, role = Role.Button) { onOpen(result) }
                .testTag(SettingsTags.result(result.key)),
            detail = result.paneTitle,
        )
    }
}
