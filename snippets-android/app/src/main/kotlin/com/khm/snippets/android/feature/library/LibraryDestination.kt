package com.khm.snippets.android.feature.library

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.pluralStringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.requestFocusIfAttached
import com.khm.snippets.android.feature.shared.requestFocusOnceAttached
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.components.SnackbarKind
import com.khm.snippets.android.ui.components.rememberAnnouncer
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.model.SnippetRowAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * The `library` entry of the navigation host: creates the ViewModel, turns its effects into
 * navigation, snackbars, haptics and announcements, handles the hardware-keyboard shortcuts
 * and back with a query (DESIGN.md §3.3 rule 4), then draws [LibraryScreen].
 */
@Composable
fun LibraryDestination(
    container: AppContainer,
    navigator: AppNavigator,
    layout: WindowLayout,
) {
    val viewModel: LibraryViewModel = viewModel(factory = LibraryViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val countdown by viewModel.countdown.collectAsStateWithLifecycle()
    val isTwoPane = layout.isTwoPane
    val selectedId = if (isTwoPane) navigator.selectedSnippetId else null
    val searchFocus = remember { FocusRequester() }
    val firstRowFocus = remember { FocusRequester() }
    val returnFocus = remember { FocusRequester() }
    var focusedRowId by remember { mutableStateOf<String?>(null) }
    // Unlike [focusedRowId] not the last one while the focus is on something else in the list.
    var rowWithFocus by remember { mutableStateOf<String?>(null) }
    var lastRowId by remember { mutableStateOf<String?>(null) }
    val snackbars = LocalAppSnackbars.current
    val haptics = rememberSnippetsHaptics()
    val announcer = rememberAnnouncer()
    val context = LocalContext.current
    val resources = LocalResources.current
    val activity = LocalActivity.current
    val keyboard = LocalSoftwareKeyboardController.current
    val focusManager = LocalFocusManager.current
    val listState = rememberLazyListState()

    LaunchedEffect(selectedId) { viewModel.onSelectionChanged(selectedId) }

    var initialFocusDecided by rememberSaveable { mutableStateOf(false) }
    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            is LibraryEffect.OpenEditor -> navigator.openEditor(effect.id, effect.focusBody)
            is LibraryEffect.SelectAfterRemoval -> if (isTwoPane) {
                val next = effect.id
                if (next != null) navigator.openEditor(next) else navigator.selectedSnippetId?.let(navigator::closeEditor)
            }
            is LibraryEffect.Navigate -> navigator.navigate(effect.route)
            is LibraryEffect.OpenSettings -> navigator.openSettings(effect.pane, isTwoPane)
            is LibraryEffect.ShowSnackbar -> snackbars.show(effect.request)
            is LibraryEffect.Haptic -> haptics.perform(effect.haptic)
            is LibraryEffect.Announce -> announcer.announce(effect.message.resolve(resources))
            LibraryEffect.OpenSecuritySettings -> context.openSecuritySettings()
            LibraryEffect.ShowKeyboardShortcuts -> activity?.requestShowKeyboardShortcuts()
            LibraryEffect.FocusSearch -> {
                initialFocusDecided = true
                searchFocus.requestFocusOnceAttached()
                keyboard?.show()
            }
            LibraryEffect.ScrollToTop -> listState.scrollToItem(0)
        }
    }

    DisposableEffect(viewModel, snackbars) {
        viewModel.onVisibilityChanged(true)
        onDispose {
            viewModel.onVisibilityChanged(false)
            snackbars.dismiss(SnackbarKind.Tip)
        }
    }
    LaunchedEffect(container.overlays) { container.overlays.dismissals.collect { viewModel.dismissOverlays() } }

    // Rule 4 of back: a query is cleared first. Tag filters stay.
    BackHandler(enabled = viewModel.query.isNotEmpty() && state.sheet == null && state.dialog == null) {
        viewModel.onClearQuery()
        focusManager.clearFocus(force = true)
    }

    // `%d results`, once typing has paused for a second (§2.9).
    val results = pluralStringResource(R.plurals.library_results_announcement, state.visibleCount, state.visibleCount)
    LaunchedEffect(viewModel.query, state.visibleCount) {
        if (viewModel.query.isBlank()) return@LaunchedEffect
        delay(RESULTS_ANNOUNCEMENT_DELAY_MILLIS)
        announcer.announce(results)
    }

    // A hardware-keyboard launch starts with focus on the first row (§8). Decided once, when
    // the first rows appear: switching input mode later must never move focus.
    val inputModeManager = LocalInputModeManager.current
    LaunchedEffect(Unit) {
        if (initialFocusDecided) return@LaunchedEffect
        viewModel.uiState.first { it.content !is LibraryContent.Loading }
        // Whoever came for the search has the focus there already.
        if (initialFocusDecided) return@LaunchedEffect
        initialFocusDecided = true
        if (inputModeManager.inputMode == InputMode.Keyboard && viewModel.uiState.value.content == LibraryContent.Rows) {
            firstRowFocus.requestFocusOnceAttached()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    // Made anew with the window's context, and the effect outlives that.
    val currentSnackbars by rememberUpdatedState(snackbars)
    LaunchedEffect(container.shortcuts, lifecycleOwner, isTwoPane) {
        lifecycleOwner.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            container.shortcuts.shortcuts.collect { shortcut ->
                when (shortcut) {
                    AppShortcut.Search -> {
                        searchFocus.requestFocusIfAttached()
                        keyboard?.show()
                    }
                    AppShortcut.NewSnippet -> viewModel.onNewSnippet()
                    AppShortcut.NewFromClipboard -> viewModel.onNewFromClipboard()
                    AppShortcut.EditSnippet -> if (!isTwoPane) focusedRowId?.let { navigator.openEditor(it) }
                    // Only a row that has the focus, as on iOS: not from a switch of the editor.
                    AppShortcut.DeleteSnippet -> rowWithFocus?.let { viewModel.onRowAction(it, SnippetRowAction.Delete) }
                    AppShortcut.ReturnToList -> {
                        val listing = viewModel.uiState.value
                        val index = listOfNotNull(navigator.selectedSnippetId, lastRowId).firstNotNullOfOrNull(listing::listIndexOf)
                        if (index == null) {
                            listState.scrollToItem(0)
                            firstRowFocus.requestFocusOnceAttached()
                        } else {
                            if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                                listState.scrollToItem(index)
                            }
                            returnFocus.requestFocusOnceAttached()
                        }
                    }
                    AppShortcut.Import -> viewModel.onImport()
                    AppShortcut.Export -> viewModel.onExport()
                    AppShortcut.Undo -> currentSnackbars.undoIfShowing()
                    AppShortcut.Settings -> viewModel.onOpenSettings()
                }
            }
        }
    }

    LibraryScreen(
        state = state,
        query = viewModel.query,
        countdown = countdown,
        actions = viewModel,
        layout = layout,
        isTwoPane = isTwoPane,
        selectedId = selectedId,
        onSelect = { id -> navigator.openEditor(id) },
        searchFocus = searchFocus,
        firstRowFocus = firstRowFocus,
        listState = listState,
        onRowFocused = { id ->
            val movedBetweenRows = focusedRowId != null
            focusedRowId = id
            rowWithFocus = id
            if (id != null) lastRowId = id
            // Two panes: the selection follows focus moving from row to row (§8, ↓ / ↑). Focus
            // arriving in the list from elsewhere (first focus, a resized window) keeps it.
            if (isTwoPane && movedBetweenRows && id != null && id != navigator.selectedSnippetId) navigator.openEditor(id)
        },
        returnRow = selectedId?.takeIf { state.listIndexOf(it) != null } ?: lastRowId,
        returnFocus = returnFocus,
        onRowLeft = { id -> if (rowWithFocus == id) rowWithFocus = null },
    )
}

private const val RESULTS_ANNOUNCEMENT_DELAY_MILLIS = 1_000L
