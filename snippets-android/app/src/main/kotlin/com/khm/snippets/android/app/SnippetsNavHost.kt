package com.khm.snippets.android.app

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContentTransitionScope
import androidx.compose.animation.ContentTransform
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.lifecycle.viewmodel.navigation3.rememberViewModelStoreNavEntryDecorator
import androidx.navigation3.runtime.EntryProviderScope
import androidx.navigation3.runtime.NavBackStack
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberSaveableStateHolderNavEntryDecorator
import androidx.navigation3.scene.Scene
import androidx.navigation3.scene.SinglePaneSceneStrategy
import androidx.navigation3.ui.NavDisplay
import com.khm.snippets.android.feature.editor.EditorDestination
import com.khm.snippets.android.feature.editor.EditorEmptyPane
import com.khm.snippets.android.feature.git.GitDestination
import com.khm.snippets.android.feature.icloud.ICloudDestination
import com.khm.snippets.android.feature.library.LibraryDestination
import com.khm.snippets.android.feature.secure.SecureSettingsDestination
import com.khm.snippets.android.feature.settings.AboutSettingsDestination
import com.khm.snippets.android.feature.settings.AppearanceSettingsDestination
import com.khm.snippets.android.feature.settings.BackupSettingsScreen
import com.khm.snippets.android.feature.settings.DiagnosticsSettingsDestination
import com.khm.snippets.android.feature.settings.NoticesDestination
import com.khm.snippets.android.feature.settings.SettingsHighlight
import com.khm.snippets.android.feature.settings.SettingsHomeDestination
import com.khm.snippets.android.feature.sync.SyncReviewDestination
import com.khm.snippets.android.feature.sync.SyncSettingsDestination
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.EditorRoute
import com.khm.snippets.android.nav.LibraryRoute
import com.khm.snippets.android.nav.OverlaySceneStrategy
import com.khm.snippets.android.nav.Panes
import com.khm.snippets.android.nav.PlaceholderScreen
import com.khm.snippets.android.nav.Route
import com.khm.snippets.android.nav.SettingsAboutRoute
import com.khm.snippets.android.nav.SettingsAppearanceRoute
import com.khm.snippets.android.nav.SettingsBackupRoute
import com.khm.snippets.android.nav.SettingsDiagnosticsRoute
import com.khm.snippets.android.nav.SettingsNoticesRoute
import com.khm.snippets.android.nav.SettingsRoute
import com.khm.snippets.android.nav.SettingsSecureRoute
import com.khm.snippets.android.nav.SettingsSyncCloudRoute
import com.khm.snippets.android.nav.SettingsSyncGitRoute
import com.khm.snippets.android.nav.SettingsSyncICloudRoute
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.nav.SyncReviewRoute
import com.khm.snippets.android.nav.TwoPaneSceneStrategy
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.ui.theme.Dimens
import com.khm.snippets.android.ui.theme.Motion
import com.khm.snippets.android.ui.theme.SnippetsTheme

/**
 * The one navigation host (DESIGN.md §3): a Navigation 3 back stack of [Route]s that is saved
 * across process death, the two-pane scene of §4, and shared-axis transitions. Back and Up go
 * through [AppNavigator.back], which applies [com.khm.snippets.android.nav.BackPolicy].
 *
 * Every route has an entry. Routes whose screen is not built yet show [PlaceholderScreen] with
 * their route name; whoever builds one replaces its line here.
 */
@Composable
fun SnippetsNavHost(container: AppContainer, backStack: NavBackStack<NavKey>, navigator: AppNavigator, layout: WindowLayout) {
    val highlight = remember { SettingsHighlight() }
    val twoPane = remember(layout) { TwoPaneSceneStrategy<NavKey>(layout) }
    val reducedMotion = SnippetsTheme.reducedMotion
    val slidePx = with(LocalDensity.current) { Dimens.sharedAxisOffset.roundToPx() }
    val back: () -> Unit = remember(navigator, layout.isTwoPane) { { navigator.back(layout.isTwoPane) } }
    NavDisplay(
        backStack = backStack,
        modifier = Modifier.fillMaxSize(),
        onBack = back,
        entryDecorators = listOf(
            rememberSaveableStateHolderNavEntryDecorator(),
            rememberViewModelStoreNavEntryDecorator(),
        ),
        sceneStrategies = listOf(OverlaySceneStrategy(), twoPane, SinglePaneSceneStrategy()),
        transitionSpec = { sharedAxis(forward = true, slidePx, reducedMotion) },
        popTransitionSpec = { sharedAxis(forward = false, slidePx, reducedMotion) },
        entryProvider = entryProvider {
            entry<LibraryRoute>(metadata = Panes.list(width = { it.listPaneWidth }, placeholder = { EditorEmptyPane() })) {
                LibraryDestination(container, navigator, layout)
            }
            entry<EditorRoute>(metadata = Panes.detail()) { route ->
                EditorDestination(route, container, navigator, layout)
            }
            entry<SettingsRoute>(metadata = Panes.list(width = { it.settingsPaneWidth }, placeholder = { Box(Modifier.fillMaxSize()) })) {
                SettingsHomeDestination(container, navigator, layout, highlight)
            }
            entry<SettingsSyncRoute>(metadata = Panes.detail()) { SyncSettingsDestination(container, navigator, layout, highlight, back) }
            entry<SettingsSecureRoute>(metadata = Panes.detail()) { SecureSettingsDestination(container, navigator, layout, highlight, back) }
            entry<SettingsBackupRoute>(metadata = Panes.detail()) { BackupSettingsScreen(layout, highlight, container.transfers::send, back) }
            entry<SettingsAppearanceRoute>(metadata = Panes.detail()) { AppearanceSettingsDestination(container, layout, highlight, back) }
            entry<SettingsDiagnosticsRoute>(metadata = Panes.detail()) { DiagnosticsSettingsDestination(container, layout, highlight, back) }
            entry<SettingsAboutRoute>(metadata = Panes.detail()) {
                AboutSettingsDestination(container, layout, highlight, onOpenNotices = { navigator.navigate(SettingsNoticesRoute) }, back)
            }
            // Pushed inside the detail pane, so they keep their Up arrow there.
            entry<SettingsNoticesRoute>(metadata = Panes.detail()) { NoticesDestination(container, layout, back) }
            entry<SettingsSyncGitRoute>(metadata = Panes.detail()) { GitDestination(container, navigator, layout, back) }
            entry<SettingsSyncICloudRoute>(metadata = Panes.detail()) { ICloudDestination(container, navigator, layout, back) }
            settingsPane<SettingsSyncCloudRoute>(back, layout, nested = true)
            // A dialog of its own over whatever screen opened it.
            entry<SyncReviewRoute>(metadata = OverlaySceneStrategy.overlay()) {
                // NavDisplay goes back from the scene below the overlay, which in two panes would leave Settings too.
                BackHandler { navigator.close(SyncReviewRoute) }
                SyncReviewDestination(container, onClose = { navigator.close(it) })
            }
        },
    )
}

/** A Settings pane: the detail pane in two panes, where only a nested pane has an Up arrow. */
private inline fun <reified K : Route> EntryProviderScope<NavKey>.settingsPane(
    noinline back: () -> Unit,
    layout: WindowLayout,
    nested: Boolean = false,
) {
    entry<K>(metadata = Panes.detail()) { route ->
        PlaceholderScreen(route, onBack = back, showBack = nested || !layout.isTwoPane)
    }
}

/** Shared axis X (DESIGN.md §9): a 30 dp slide with a fade; a short fade under reduced motion. */
private fun <T : Any> AnimatedContentTransitionScope<Scene<T>>.sharedAxis(
    forward: Boolean,
    slidePx: Int,
    reducedMotion: Boolean,
): ContentTransform {
    if (reducedMotion) return fadeIn(tween(Motion.REDUCED_FADE)) togetherWith fadeOut(tween(Motion.REDUCED_FADE))
    val enter = slideInHorizontally(tween(Motion.DURATION_MEDIUM_2, easing = Motion.EasingEmphasizedDecelerate)) { if (forward) slidePx else -slidePx } +
        fadeIn(tween(Motion.DURATION_MEDIUM_2, easing = Motion.EasingEmphasizedDecelerate))
    val exit = slideOutHorizontally(tween(Motion.DURATION_MEDIUM_2, easing = Motion.EasingEmphasizedAccelerate)) { if (forward) -slidePx else slidePx } +
        fadeOut(tween(Motion.DURATION_SHORT_4, easing = Motion.EasingEmphasizedAccelerate))
    return enter togetherWith exit
}

