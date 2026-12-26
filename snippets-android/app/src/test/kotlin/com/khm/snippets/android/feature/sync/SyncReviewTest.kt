package com.khm.snippets.android.feature.sync

import androidx.lifecycle.ViewModelStore
import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.SyncStatus
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.testing.FakeTimeFormatter
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Defects found when the Sync pane was reviewed. Each case fails until its defect is fixed. */
class SyncReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(scope: TestScope, provider: SyncProvider = GIT, syncOf: (SyncController) -> SyncController = { it }) {
        private val app = scope.appScope()
        private val offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false)
        val fakes = FakeBackends(app, scope.testScheduler.monotonicClock(), offer = offer).apply { sync.connect(provider) }
        private val sync = syncOf(fakes.sync)
        private val overlays = Overlays()
        val switcher = ProviderSwitcher(sync, fakes.library, overlays, app)
        val viewModel = SyncSettingsViewModel(
            sync, offer, fakes.iCloud.state, fakes.library, switcher, FakeTimeFormatter(), overlays,
        )
        val effects = mutableListOf<SyncSettingsEffect>()

        init {
            app.launch(UnconfinedTestDispatcher(scope.testScheduler)) { viewModel.effects.collect { effects += it } }
            scope.advanceUntilIdle()
        }
    }

    @Test
    fun aSwitchThatCouldNotBeTurnedOffSaysSo() = runTest {
        val h = Harness(this) { real ->
            object : SyncController by real {
                override suspend fun setEnabled(enabled: Boolean) = Outcome.Failure(SyncError.Busy)
            }
        }
        h.viewModel.onEnabledChange(false)
        advanceUntilIdle()
        assertTrue(h.viewModel.uiState.value.isEnabled)
        assertTrue(h.effects.toString(), h.effects.any { it is SyncSettingsEffect.ShowSnackbar })
    }

    /** The coordinator waits for a running change before it turns sync off, and that wait can be cancelled. */
    @Test
    fun turningSyncOffSurvivesLeavingThePane() = runTest {
        val otherChange = CompletableDeferred<Unit>()
        val h = Harness(this) { real ->
            object : SyncController by real {
                override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> {
                    otherChange.await()
                    return real.setEnabled(enabled)
                }
            }
        }
        val store = ViewModelStore().apply { put("sync", h.viewModel) }
        h.viewModel.onEnabledChange(false)
        advanceUntilIdle()
        store.clear()
        otherChange.complete(Unit)
        advanceUntilIdle()
        assertFalse(h.fakes.sync.status.value.isEnabled)
    }

    /** The pane has gone, so its snackbar is not there to say it. */
    @Test
    fun aRefusalAfterLeavingThePaneIsStillTold() = runTest {
        val otherChange = CompletableDeferred<Unit>()
        val h = Harness(this) { real ->
            object : SyncController by real {
                override suspend fun setEnabled(enabled: Boolean): Outcome<Unit, SyncError> {
                    otherChange.await()
                    return Outcome.Failure(SyncError.Busy)
                }
            }
        }
        var refusals = 0
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { h.switcher.turnOffRefused.collect { refusals++ } }
        val store = ViewModelStore().apply { put("sync", h.viewModel) }
        h.viewModel.onEnabledChange(false)
        advanceUntilIdle()
        store.clear()
        otherChange.complete(Unit)
        advanceUntilIdle()
        assertEquals(1, refusals)
    }

    /** The Review screen has the right words (screens-icloud.md §8); the row in front of it does not get the reason. */
    @Test
    fun theRowExplainsALibraryThatHasGoneFromICloud() = runTest {
        val h = Harness(this, SyncProvider.ICloud)
        h.fakes.sync.setStatus(
            SyncStatus(
                isEnabled = true, provider = SyncProvider.ICloud, state = SyncState.Halted(SyncHaltReason.RemoteDataReset),
                recoveryAction = SyncRecoveryAction.CheckAgain,
            ),
        )
        advanceUntilIdle()
        assertEquals(
            "Restore it from the Apple device with the most complete library. Then choose Check Again here.",
            SourceStrings.resolve((h.viewModel.uiState.value.action as SyncActionRow.Recovery).explanation),
        )
    }

    private companion object {
        val GIT = SyncProvider.Git("github.com/me/library", "main")
    }
}
