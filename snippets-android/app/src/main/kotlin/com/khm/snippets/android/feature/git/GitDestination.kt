package com.khm.snippets.android.feature.git

import androidx.activity.compose.BackHandler
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.LocalAppSnackbars
import com.khm.snippets.android.nav.AppNavigator
import com.khm.snippets.android.nav.SettingsSyncRoute
import com.khm.snippets.android.nav.WindowLayout
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.platform.openWebPage
import com.khm.snippets.android.platform.sync.GitServices
import com.khm.snippets.android.ui.components.rememberSnippetsHaptics
import kotlinx.coroutines.android.awaitFrame

/** `settings/sync/git`: a screen on a phone, inside the detail pane in two panes. */
@Composable
fun GitDestination(container: AppContainer, navigator: AppNavigator, layout: WindowLayout, onBack: () -> Unit) {
    val viewModel: GitViewModel = viewModel(factory = GitViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val snackbars = LocalAppSnackbars.current
    val haptics = rememberSnippetsHaptics()
    val context = LocalContext.current
    val focus = remember { GitField.entries.associateWith { FocusRequester() } }
    CollectEffects(viewModel.effects) { effect ->
        when (effect) {
            is GitEffect.OpenPage -> context.openWebPage(effect.url)
            is GitEffect.Navigate -> navigator.navigate(effect.route)
            GitEffect.OpenSyncSettings -> navigator.closeTo(SettingsSyncRoute)
            GitEffect.OpenSecuritySettings -> context.openSecuritySettings()
            is GitEffect.Focus -> {
                // The field may only now come into being.
                repeat(2) { awaitFrame() }
                try {
                    focus.getValue(effect.field).requestFocus()
                } catch (_: IllegalStateException) {
                    // Not on screen after all.
                }
            }
            is GitEffect.ShareText -> container.shareSheet.shareText(effect.text, GitServices.KEY_COMMENT)
            is GitEffect.ShowSnackbar -> snackbars.show(effect.request)
            is GitEffect.Haptic -> haptics.perform(effect.haptic)
        }
    }
    // Decisions are windows of their own; what is blocked here is leaving while steps run.
    BackHandler(enabled = state.flow.isRunning) {}
    GitScreen(state, viewModel, viewModel, focus, layout, onBack)
    GitDecisions(state.flow.decision, viewModel::onAnswer)
}
