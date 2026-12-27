package com.khm.snippets.android.feature.library

import androidx.activity.compose.BackHandler
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.isImeVisible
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
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.InputMode
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalInputModeManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.pluralStringResource
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.FocusMoves
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.model.CountdownUi
import com.khm.snippets.android.ui.components.SnackbarKind
import com.khm.snippets.android.ui.components.rememberAnnouncer
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import com.khm.snippets.android.ui.components.rememberTouchExplorationEnabled
import com.khm.snippets.android.ui.model.SnippetRowAction
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/**
 * The `library` entry of the navigation host: creates the ViewModel, turns its effects into
 * navigation, snackbars, haptics and announcements, handles the hardware-keyboard shortcuts
 * and back with an open search (DESIGN.md §3.3 rule 4), then draws [LibraryScreen].
 *
 * @param launch The search field's chance to get the focus after a launch (§2.11).
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun LibraryDestination(
    container: AppContainer,
    navigator: AppNavigator,
    layout: WindowLayout,
    launch: LaunchSearch,
) {
    val viewModel: LibraryViewModel = viewModel(factory = LibraryViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val countdown by viewModel.countdown.collectAsStateWithLifecycle()
    val isTwoPane = layout.isTwoPane
    val selectedId = if (isTwoPane) navigator.selectedSnippetId else null
    val searchFocus = remember { FocusRequester() }
    val firstRowFocus = remember { FocusRequester() }
    val returnFocus = remember { FocusRequester() }
    val focusMoves = remember { FocusMoves() }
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

    // From the field's focus until nothing in the top area has it: Tab goes through the tags there.
    var searchHasFocus by remember { mutableStateOf(false) }
    val touchExploration = rememberTouchExplorationEnabled()
    // Drawn as open from the first frame: a title row that leaves at once would only be a flicker.
    // Not over a copied secret either: a keyboard may show the start of the clip above its keys.
    val opensAtLaunch = launch.isPending && !touchExploration && countdown !is CountdownUi.Running && when (state.content) {
        LibraryContent.Rows -> true
        is LibraryContent.Empty -> false
        is LibraryContent.Loading -> container.library.snapshot.value.let {
            it.availability == LibraryAvailability.Loading || it.entries.isNotEmpty()
        }
    }
    val searchOpen = searchHasFocus || viewModel.query.isNotEmpty() || opensAtLaunch
    val closeSearch: () -> Unit = {
        launch.drop()
        searchHasFocus = false
        viewModel.onClearQuery()
        focusManager.clearFocus(force = true)
        keyboard?.hide()
    }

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
                launch.drop()
                focusMoves.onceAttached(searchFocus)
                keyboard?.show()
            }
            LibraryEffect.ScrollToTop -> listState.scrollToItem(0)
        }
    }

    DisposableEffect(viewModel, snackbars) {
        viewModel.onVisibilityChanged(true)
        onDispose {
            launch.drop()
            viewModel.onVisibilityChanged(false)
            snackbars.dismiss(SnackbarKind.Tip)
        }
    }
    LaunchedEffect(container.overlays) { container.overlays.dismissals.collect { viewModel.dismissOverlays() } }

    // Rule 4 of back: an open search closes first. Tag filters stay.
    BackHandler(enabled = searchOpen && state.sheet == null && state.dialog == null, onBack = closeSearch)

    // A search without a query is only its keyboard. When that goes, by the back gesture for one, the search is
    // over; and when another window takes the focus, the keyboard must not be back after it.
    val hasKeyboard = WindowInsets.isImeVisible
    var hadKeyboard by remember { mutableStateOf(false) }
    LaunchedEffect(hasKeyboard, searchHasFocus) {
        val keyboardLeft = hadKeyboard && !hasKeyboard
        hadKeyboard = searchHasFocus && hasKeyboard
        if (keyboardLeft && searchHasFocus && viewModel.query.isEmpty()) closeSearch()
    }
    val windowInfo = LocalWindowInfo.current
    LaunchedEffect(windowInfo.isWindowFocused) {
        if (!windowInfo.isWindowFocused && searchHasFocus && viewModel.query.isEmpty()) closeSearch()
    }

    // `%d results`, once typing has paused for a second (§2.9).
    val results = pluralStringResource(R.plurals.library_results_announcement, state.visibleCount, state.visibleCount)
    LaunchedEffect(viewModel.query, state.visibleCount) {
        if (viewModel.query.isBlank()) return@LaunchedEffect
        delay(RESULTS_ANNOUNCEMENT_DELAY_MILLIS)
        announcer.announce(results)
    }

    // Where the focus is first, decided once, when the first rows appear: in the search field after a launch
    // (§2.11), else with a hardware keyboard on the first row (§8). Switching input mode later never moves it.
    val inputModeManager = LocalInputModeManager.current
    val currentOpensAtLaunch by rememberUpdatedState(opensAtLaunch)
    LaunchedEffect(Unit) {
        if (initialFocusDecided) return@LaunchedEffect launch.drop()
        viewModel.uiState.first { it.content !is LibraryContent.Loading }
        if (launch.isPending && currentOpensAtLaunch) {
            // Without the focus of the window the keyboard would not come.
            snapshotFlow { windowInfo.isWindowFocused || !launch.isPending || !currentOpensAtLaunch }.first { it }
        }
        // Whoever came for the search has the focus there already.
        if (initialFocusDecided) return@LaunchedEffect launch.drop()
        initialFocusDecided = true
        if (launch.isPending && currentOpensAtLaunch && navigator.isAtLibrary && focusMoves.onceAttached(searchFocus)) {
            searchHasFocus = true
            keyboard?.show()
            launch.drop()
            return@LaunchedEffect
        }
        launch.drop()
        if (inputModeManager.inputMode == InputMode.Keyboard && viewModel.uiState.value.content == LibraryContent.Rows) {
            focusMoves.onceAttached(firstRowFocus)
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
                        focusMoves.to(searchFocus)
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
                            focusMoves.onceAttached(firstRowFocus)
                        } else {
                            if (listState.layoutInfo.visibleItemsInfo.none { it.index == index }) {
                                listState.scrollToItem(index)
                            }
                            focusMoves.onceAttached(returnFocus)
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
        onSelect = { id ->
            // The keyboard would cover half of what was chosen.
            if (searchHasFocus && viewModel.query.isEmpty()) closeSearch()
            navigator.openEditor(id)
        },
        search = LibrarySearch(
            focus = searchFocus,
            onFocused = { searchHasFocus = true },
            onLeft = { searchHasFocus = false },
            onClose = closeSearch,
        ),
        searchOpen = searchOpen,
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
