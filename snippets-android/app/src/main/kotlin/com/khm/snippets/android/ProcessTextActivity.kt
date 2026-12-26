package com.khm.snippets.android

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Toast
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.AppTheme
import com.khm.snippets.android.app.BuildVariant
import com.khm.snippets.android.feature.processtext.ProcessTextEffect
import com.khm.snippets.android.feature.processtext.ProcessTextScreen
import com.khm.snippets.android.feature.processtext.ProcessTextSurface
import com.khm.snippets.android.feature.processtext.ProcessTextViewModel
import com.khm.snippets.android.feature.shared.AppDialogHost
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.nav.windowLayoutOf
import com.khm.snippets.android.platform.SecureWindowEffect
import com.khm.snippets.android.platform.openSecuritySettings
import com.khm.snippets.android.ui.components.rememberSnackbarController

/**
 * `Insert Snippet` in the text selection menu of other apps (`ACTION_PROCESS_TEXT`,
 * screens-system.md §1): shows the library over the calling app and returns the chosen text, or
 * copies it when the selection cannot be replaced.
 *
 * It ends itself when it is stopped instead of using `noHistory`: on API 28-29 the screen lock
 * step of a prompt is an activity of its own, and `noHistory` would end this one behind it.
 */
class ProcessTextActivity : FragmentActivity() {
    private val container: AppContainer get() = (application as SnippetsApplication).container
    private val isReadOnly get() = intent.getBooleanExtra(Intent.EXTRA_PROCESS_TEXT_READONLY, false)
    private val initialQuery get() = ProcessTextViewModel.queryOf(intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT))
    private val viewModel: ProcessTextViewModel by viewModels { ProcessTextViewModel.factory(container, initialQuery, isReadOnly) }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        setResult(Activity.RESULT_CANCELED)
        BuildVariant.onLaunch(application as SnippetsApplication, intent)
        container.resumedActivity.follow(this)
        setContent { Content() }
    }

    @Composable
    private fun Content() {
        AppTheme(container.settings) {
            val state by viewModel.uiState.collectAsStateWithLifecycle()
            val snackbarHost = remember { SnackbarHostState() }
            val snackbars = rememberSnackbarController(snackbarHost)
            CollectEffects(viewModel.effects) { effect ->
                when (effect) {
                    is ProcessTextEffect.Return -> {
                        setResult(Activity.RESULT_OK, Intent().putExtra(Intent.EXTRA_PROCESS_TEXT, effect.text))
                        finish()
                    }
                    is ProcessTextEffect.Copied -> {
                        Toast.makeText(applicationContext, effect.message.resolve(resources), Toast.LENGTH_LONG).show()
                        finish()
                    }
                    is ProcessTextEffect.ShowSnackbar -> snackbars.show(effect.message.resolve(resources))
                    ProcessTextEffect.OpenSecuritySettings -> openSecuritySettings()
                }
            }
            SecureWindowEffect(active = state.showsSecure)
            BoxWithConstraints(Modifier.fillMaxSize()) {
                ProcessTextSurface(windowLayoutOf(maxWidth, maxHeight), secure = state.showsSecure, onClose = ::finish) {
                    ProcessTextScreen(
                        state = state,
                        query = viewModel.query,
                        isReadOnly = viewModel.isReadOnly,
                        focusSearch = initialQuery.isEmpty(),
                        snackbars = snackbarHost,
                        onQueryChange = viewModel::onQueryChange,
                        onChoose = viewModel::onChoose,
                        onClose = ::finish,
                    )
                }
            }
            AppDialogHost(state.dialog, onConfirm = viewModel::onConfirmDialog, onDismiss = viewModel::onDismissDialog)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        container.windowFocus.changed(this, hasFocus)
    }

    override fun onDestroy() {
        container.windowFocus.changed(this, hasFocus = false)
        super.onDestroy()
    }

    override fun onStop() {
        super.onStop()
        if (!isChangingConfigurations && !container.authenticator.isPromptAnActivity) finish()
    }
}
