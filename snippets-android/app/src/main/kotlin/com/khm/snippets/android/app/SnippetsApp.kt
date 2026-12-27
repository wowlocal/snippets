package com.khm.snippets.android.app

import android.graphics.Color
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.LocalActivity
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.testTagsAsResourceId
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation3.runtime.rememberNavBackStack
import com.khm.snippets.android.data.AppSettings
import com.khm.snippets.android.data.ThemePreference
import com.khm.snippets.android.feature.editor.EditorNoticeHost
import com.khm.snippets.android.feature.git.GitCodeHost
import com.khm.snippets.android.feature.incoming.IncomingHost
import com.khm.snippets.android.feature.library.LaunchSearch
import com.khm.snippets.android.feature.secure.RecoveryKeyHost
import com.khm.snippets.android.feature.shared.LibraryCommand
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.feature.shared.SnackbarAction
import com.khm.snippets.android.feature.shared.TransferRequest
import com.khm.snippets.android.feature.shared.rememberAppSnackbars
import com.khm.snippets.android.feature.sync.SwitchHost
import com.khm.snippets.android.feature.transfer.TransferHost
import com.khm.snippets.android.feature.unsaved.UnsavedHost
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.LibraryRoute
import com.khm.snippets.android.nav.LocalWindowLayout
import com.khm.snippets.android.nav.RouteSavedStateConfiguration
import com.khm.snippets.android.nav.windowLayoutOf
import com.khm.snippets.android.platform.AppShortcut
import com.khm.snippets.android.ui.components.LocalDialogShown
import com.khm.snippets.android.ui.components.rememberSnackbarController
import com.khm.snippets.android.ui.theme.SnippetsTheme
import kotlinx.coroutines.launch

/**
 * The root of the UI: theme from Settings › Appearance, the window layout of DESIGN.md §4, the
 * window's snackbars, the navigation host and the recovery-key screen over everything.
 *
 * The layout comes from the size the root is given, which is the window: tests can force any
 * size or rotation (`DeviceConfigurationOverride`) and get the layout that window would have.
 *
 * @param launch Whether the search may take the focus; without one it does not.
 */
@Composable
fun SnippetsApp(container: AppContainer, launch: LaunchSearch = remember { LaunchSearch(isWanted = false) }) {
    AppTheme(container.settings) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surface)
                .semantics { testTagsAsResourceId = true },
        ) {
            val layout = windowLayoutOf(maxWidth, maxHeight)
            val backStack = rememberNavBackStack(RouteSavedStateConfiguration, LibraryRoute)
            val navigator = remember(backStack) { AppNavigator(backStack) }
            val controller = rememberSnackbarController()
            val onAction: (SnackbarAction) -> Unit = remember(container, navigator) { { perform(it, container, navigator) } }
            val snackbars = rememberAppSnackbars(controller, onAction)
            CompositionLocalProvider(
                LocalWindowLayout provides layout,
                LocalAppSnackbars provides snackbars,
                LocalDialogShown provides launch::drop,
            ) {
                GlobalShortcuts(container, navigator, layout.isTwoPane)
                SnippetsNavHost(container, backStack, navigator, layout, launch)
                // Flows that run on top of whatever screen is open.
                TransferHost(container)
                UnsavedHost(container)
                EditorNoticeHost(container.editorNotices)
                IncomingHost(container, navigator)
                SwitchHost(container)
                RecoveryKeyHost(container.recoveryKeys, container.clipboard)
                GitCodeHost(container.gitCodes, container.clipboard)
            }
        }
    }
}

/**
 * The shortcuts that work everywhere (screens-library-editor.md §8), for the time the library, which
 * handles them itself, is not on screen. They take the ways that lead here from outside the app.
 */
@Composable
private fun GlobalShortcuts(container: AppContainer, navigator: AppNavigator, isTwoPane: Boolean) {
    DisposableEffect(container, navigator, isTwoPane) {
        val handle = container.shortcuts.handleGlobally { shortcut ->
            if (navigator.showsLibrary(isTwoPane)) return@handleGlobally false
            when (shortcut) {
                AppShortcut.NewSnippet -> container.incoming.offer(IncomingRequest.NewSnippet)
                AppShortcut.NewFromClipboard -> container.incoming.offer(IncomingRequest.NewFromClipboard)
                AppShortcut.Search -> container.incoming.offer(IncomingRequest.Search)
                AppShortcut.Import -> container.transfers.send(TransferRequest.Import)
                AppShortcut.Export -> container.transfers.send(TransferRequest.ExportForSharing)
                AppShortcut.Settings -> if (navigator.isInSettings) return@handleGlobally false else navigator.openSettings(null, isTwoPane)
                AppShortcut.EditSnippet, AppShortcut.DeleteSnippet, AppShortcut.ReturnToList, AppShortcut.Undo -> return@handleGlobally false
            }
            true
        }
        onDispose { handle.close() }
    }
}

/** The theme of Settings › Appearance, for every activity. */
@Composable
fun AppTheme(settings: AppSettings, content: @Composable () -> Unit) {
    val appearance by settings.appearance.collectAsStateWithLifecycle()
    val isDark = when (appearance.theme) {
        ThemePreference.System -> isSystemInDarkTheme()
        ThemePreference.Light -> false
        ThemePreference.Dark -> true
    }
    SystemBars(isDark)
    SnippetsTheme(darkTheme = isDark, dynamicColor = appearance.useDynamicColor, content = content)
}

/**
 * Transparent bars whose icons follow the app's theme. Left to itself the system goes by its own
 * theme: a dark app on a light system got dark icons, and a light strip behind the three buttons.
 */
@Composable
private fun SystemBars(isDark: Boolean) {
    val activity = LocalActivity.current as? ComponentActivity ?: return
    LaunchedEffect(activity, isDark) {
        val style = if (isDark) SystemBarStyle.dark(Color.TRANSPARENT) else SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
        activity.enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) activity.window.isNavigationBarContrastEnforced = false
    }
}

/** Runs the action of a snackbar, whichever screen asked for it. */
private fun perform(action: SnackbarAction, container: AppContainer, navigator: AppNavigator) {
    when (action) {
        is SnackbarAction.Undo -> container.operations.undoDelete(action.token)
        is SnackbarAction.DiscardCreated -> {
            navigator.closeEditor(action.id.toString())
            container.appScope.launch { container.operations.delete(action.id) }
        }
        is SnackbarAction.OpenCopy -> {
            container.libraryCommands.send(LibraryCommand.ShowEverything)
            navigator.openFromOutside(action.id.toString())
        }
        is SnackbarAction.ShareDocument -> container.shareSheet.shareDocument(action.uri, action.mimeType)
    }
}
