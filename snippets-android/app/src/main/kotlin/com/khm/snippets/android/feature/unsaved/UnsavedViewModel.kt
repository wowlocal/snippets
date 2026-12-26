package com.khm.snippets.android.feature.unsaved

import androidx.compose.runtime.Immutable
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import com.khm.snippets.android.R
import com.khm.snippets.android.app.AppContainer
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryRepository
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.UnsavedLibrary
import com.khm.snippets.android.feature.shared.EffectChannel
import com.khm.snippets.android.feature.shared.SnackbarRequest
import com.khm.snippets.android.feature.shared.UiText
import com.khm.snippets.android.feature.shared.libraryErrorText
import com.khm.snippets.android.feature.shared.uiText
import com.khm.snippets.android.platform.TimeFormatter
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

@Immutable
sealed interface UnsavedDialog {
    /**
     * `dialog/unsaved-changes`.
     *
     * @param replacesLibrary The library cannot be read: the copy would take its place.
     */
    @Immutable
    data class Offer(val date: String, val time: String, val count: Int, val replacesLibrary: Boolean) : UnsavedDialog

    /** `dialog/error`. The copy is kept. */
    @Immutable
    data class Error(val message: UiText) : UnsavedDialog
}

/**
 * Offers back what an earlier run of the app could not save (screens-system.md §6): once per
 * launch, oldest copy first. Putting the question off keeps the copy for the next launch.
 */
class UnsavedViewModel(
    private val library: LibraryRepository,
    private val overlays: Overlays,
    private val time: TimeFormatter,
) : ViewModel() {
    private val state = MutableStateFlow<UnsavedDialog?>(null)
    private val effectChannel = EffectChannel<SnackbarRequest>()
    private var waiting: List<UnsavedLibrary> = emptyList()

    val dialog: StateFlow<UnsavedDialog?> = state.asStateFlow()
    val snackbars: Flow<SnackbarRequest> = effectChannel.flow

    init {
        viewModelScope.launch {
            library.snapshot.first { it.availability != LibraryAvailability.Loading }
            waiting = library.unsavedLibraries()
            offerNext()
        }
        viewModelScope.launch { overlays.dismissals.collect { onNotNow() } }
    }

    private fun offerNext() {
        state.value = waiting.firstOrNull()?.let { copy ->
            UnsavedDialog.Offer(
                date = time.mediumDate(copy.savedAt),
                time = time.shortTime(copy.savedAt),
                count = copy.count,
                replacesLibrary = library.snapshot.value.availability == LibraryAvailability.Quarantined,
            )
        }
    }

    fun onRestore() = answer { copy ->
        when (val result = overlays.whileWorking { library.restoreUnsaved(copy) }) {
            is Outcome.Success -> {
                effectChannel.send(SnackbarRequest(uiText(R.string.unsaved_restored)))
                offerNext()
            }
            is Outcome.Failure -> state.value = UnsavedDialog.Error(libraryErrorText(result.error))
        }
    }

    fun onDelete() = answer { copy ->
        library.discardUnsaved(copy)
        offerNext()
    }

    /** `Not Now`, back, or something from outside that takes precedence. */
    fun onNotNow() {
        waiting = emptyList()
        state.value = null
    }

    private fun answer(action: suspend (UnsavedLibrary) -> Unit) {
        val copy = waiting.firstOrNull() ?: return onNotNow()
        waiting = waiting.drop(1)
        state.value = null
        viewModelScope.launch { action(copy) }
    }

    companion object {
        fun factory(container: AppContainer): ViewModelProvider.Factory = viewModelFactory {
            initializer { UnsavedViewModel(container.library, container.overlays, container.timeFormatter) }
        }
    }
}
