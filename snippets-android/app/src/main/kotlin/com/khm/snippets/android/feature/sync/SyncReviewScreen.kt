package com.khm.snippets.android.feature.sync

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.feature.shared.CollectEffects
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.resolve
import com.khm.snippets.android.platform.TimeFormatter
import com.khm.snippets.android.ui.components.FullScreenDialogHost
import com.khm.snippets.android.ui.components.ReviewScreen
import com.khm.snippets.android.ui.model.ProblemUi
import com.khm.snippets.android.ui.model.ReviewUi
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** @param review What it is about now; the screen closes when there is nothing left to review. */
data class SyncReviewUiState(val review: SyncReview?, val isRunning: Boolean = false, val hasFailed: Boolean = false)

/** ALERT-RECOVERY-CONFIRM: the screen is the confirmation (D23). */
class SyncReviewViewModel(
    private val sync: SyncController,
    library: LibraryRepository,
    time: TimeFormatter,
    private val overlays: Overlays,
) : ViewModel() {
    private data class Attempt(val isRunning: Boolean = false, val hasFailed: Boolean = false)

    private val attempt = MutableStateFlow(Attempt())
    private val closing = EffectChannel<Unit>()

    /** Leave the screen. */
    val closes: Flow<Unit> = closing.flow

    val uiState: StateFlow<SyncReviewUiState> = combine(sync.status, library.snapshot, attempt) { status, snapshot, now ->
        SyncReviewUiState(SyncReviewContent.of(status, snapshot.counts, time), now.isRunning, now.hasFailed)
    }.stateIn(
        viewModelScope, SharingStarted.Eagerly,
        SyncReviewUiState(SyncReviewContent.of(sync.status.value, library.snapshot.value.counts, time)),
    )

    init {
        // Healed by itself, or repaired from another screen: nothing is left to decide.
        viewModelScope.launch { uiState.collect { if (it.review == null && !it.isRunning) close() } }
        viewModelScope.launch { overlays.dismissals.collect { onDismiss() } }
    }

    fun onConfirm() {
        val action = uiState.value.review?.action ?: return
        if (attempt.value.isRunning) return
        attempt.value = Attempt(isRunning = true)
        viewModelScope.launch {
            val result = overlays.whileWorking { sync.performRecovery(action) }
            attempt.value = Attempt(hasFailed = result is Outcome.Failure)
            if (result is Outcome.Success) close()
        }
    }

    fun onDismiss() {
        if (!attempt.value.isRunning) close()
    }

    private fun close() = closing.send(Unit)

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { SyncReviewViewModel(container.sync, container.library, container.timeFormatter, container.overlays) }
        }
    }
}

/** The `sync/review` route: full screen on a phone, a dialog over the screen below on larger windows. */
@Composable
fun SyncReviewDestination(container: AppContainer, onClose: () -> Unit) {
    val viewModel: SyncReviewViewModel = viewModel(factory = SyncReviewViewModel.factory(container))
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    CollectEffects(viewModel.closes) { onClose() }
    val review = state.review ?: return
    val problem = if (state.hasFailed) {
        ProblemUi(review.code, stringResource(R.string.review_failed_title), stringResource(R.string.review_failed_message))
    } else {
        null
    }
    FullScreenDialogHost(onDismissRequest = viewModel::onDismiss) { compact ->
        ReviewScreen(
            ui = ReviewUi(
                title = review.title.resolve(),
                heading = review.heading.resolve(),
                happened = review.happened.resolve(),
                explanation = review.explanation?.resolve(),
                onDevice = review.onDevice.resolve(),
                code = review.code,
                confirmTitle = review.confirm?.resolve(),
                isDestructive = review.isDestructive,
                isRunning = state.isRunning,
                problem = problem,
            ),
            onConfirm = viewModel::onConfirm,
            onDismiss = viewModel::onDismiss,
            onCopyCode = { container.clipboard.copyOrdinary(review.code) },
            compact = compact,
        )
    }
}
