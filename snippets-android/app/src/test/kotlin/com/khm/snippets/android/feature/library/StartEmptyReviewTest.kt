package com.khm.snippets.android.feature.library

import androidx.lifecycle.SavedStateHandle
import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.core.CoreLibraryQueryEngine
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.shared.LibraryCommands
import com.khm.snippets.android.feature.shared.RecoveryKeyPresenter
import com.khm.snippets.android.feature.shared.SnippetOperations
import com.khm.snippets.android.feature.shared.TransferRequests
import com.khm.snippets.android.platform.ClipboardService
import com.khm.snippets.android.platform.PlatformInfo
import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.monotonicClock
import com.khm.snippets.android.testing.resolver
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/** Written for the review of the ways out of a missing library. */
class StartEmptyReviewTest {
    @get:Rule val main = MainDispatcherRule()

    /** The dialog promised to turn sync on and to fetch. */
    @Ignore("Start Empty says nothing when sync could not be turned on")
    @Test
    fun syncThatCouldNotBeTurnedOnIsTold() = runTest {
        val clock = testScheduler.monotonicClock()
        val fakes = FakeBackends(backgroundScope, clock)
        fakes.sync.connect(SyncProvider.Git("github.com/me/library", "main"), enabled = false)
        fakes.store.setAvailability(LibraryAvailability.Quarantined, isMissing = true)
        val sync = object : SyncController by fakes.sync {
            override suspend fun setEnabled(enabled: Boolean) = Outcome.Failure(SyncError.NotSaved)
        }
        val clipboard = ClipboardService(FakeClipboard(), clock, backgroundScope, RecordingScheduler(), PlatformInfo(35))
        val dispatcher = StandardTestDispatcher(testScheduler)
        val library = LibraryViewModel(
            savedState = SavedStateHandle(), library = fakes.library, queryEngine = CoreLibraryQueryEngine(dispatcher), sync = sync,
            settings = fakes.settings,
            operations = SnippetOperations(fakes.library, fakes.vault, resolver(), clipboard, RecoveryKeyPresenter(), backgroundScope),
            clipboard = clipboard, time = FakeTimeFormatter(), transfers = TransferRequests(), commands = LibraryCommands().flow,
            defaultDispatcher = dispatcher,
        )
        val effects = mutableListOf<LibraryEffect>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { library.effects.collect { effects += it } }
        library.onVisibilityChanged(true)
        runCurrent()
        library.onEmptyAction(1)
        library.onConfirmDialog(library.uiState.value.dialog!!)
        runCurrent()
        assertFalse(fakes.sync.status.value.isEnabled)
        assertTrue("an empty library, sync off, and not a word", effects.isNotEmpty() || library.uiState.value.dialog != null)
    }
}
