package com.khm.snippets.android.feature.icloud

import com.khm.snippets.android.app.Overlays
import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudLinking
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SyncController
import com.khm.snippets.android.data.SyncError
import com.khm.snippets.android.data.SyncOffer
import com.khm.snippets.android.data.SyncProvider
import com.khm.snippets.android.data.fake.FakeBackends
import com.khm.snippets.android.data.fake.FakeICloudLinking
import com.khm.snippets.android.feature.shared.ProviderSwitcher
import com.khm.snippets.android.testing.MainDispatcherRule
import com.khm.snippets.android.testing.SourceStrings
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Rule
import org.junit.Test

/** Defects found when the iCloud screen was reviewed. Each case fails until its defect is fixed. */
class ICloudReviewTest {
    @get:Rule val main = MainDispatcherRule()

    private class Harness(
        private val scope: TestScope,
        syncOf: (SyncController) -> SyncController = { it },
        linkingOf: (FakeICloudLinking) -> ICloudLinking = { it },
    ) {
        private val app = scope.appScope()
        private val clock = scope.testScheduler.monotonicClock()
        val fakes = FakeBackends(app, clock, offer = SyncOffer(hasICloud = true, hasSnippetsCloud = false))
        private val sync = syncOf(fakes.sync)
        private val overlays = Overlays()
        val flow = ICloudFlow(linkingOf(fakes.iCloud), sync, ProviderSwitcher(sync, fakes.library, overlays, app), overlays, clock, app)

        /** Not `advanceUntilIdle`, which would let the ten minutes of a waiting sign-in pass. */
        fun settle() = scope.advanceTimeBy(2_000)

        /** The user is on Apple's page. */
        fun openPage() {
            flow.signIn()
            settle()
            flow.onPageOpened()
            assertTrue(flow.state.value.isBrowserOpen)
        }

        fun unlink() {
            flow.unlink()
            settle()
            flow.answer(ICloudAnswer.Confirm)
            settle()
        }
    }

    /**
     * Another app sends its own token to the callback and its own code to `icloud-link` while the
     * user is on Apple's page. The spec leans on the code as the proof of the account (§3.4), but
     * here both halves come from the same stranger and one tap is left.
     */
    @Test
    @Ignore("Review: a sign-in and a link code from outside are put together; one tap links a stranger's library")
    fun aCodeThatArrivesDuringTheSignInIsNotFilledIn() = runTest {
        val h = Harness(this)
        h.openPage()
        h.flow.offerCode(FakeICloudLinking.CODE)
        h.flow.onCallback(FakeICloudLinking.CALLBACK)
        h.settle()
        assertEquals(ICloudDecision.LinkCode(), h.flow.state.value.decision)
        assertNull(h.flow.readyCode())
    }

    @Test
    @Ignore("Review: any address ends the wait, so a web page can make the real sign-in go nowhere")
    fun anAddressWithoutASignInDoesNotEndTheWait() = runTest {
        val h = Harness(this)
        h.openPage()
        h.flow.onCallback("cloudkit-icloud.com.khm.snippets://signed-in-dev")
        h.settle()
        assertTrue("the sign-in that was really made", h.flow.onCallback(FakeICloudLinking.CALLBACK))
        h.settle()
        assertEquals(ICloudDecision.LinkCode(), h.flow.state.value.decision)
    }

    @Test
    @Ignore("Review: unlinking ignores that sync could not be stopped and takes the key and the sign-in from under it")
    fun nothingIsForgottenWhileSyncStillRuns() = runTest {
        val h = Harness(this, syncOf = { real ->
            object : SyncController by real {
                override suspend fun setEnabled(enabled: Boolean) = Outcome.Failure(SyncError.Busy)
            }
        })
        h.fakes.iCloud.setState(ICloudState.Linked())
        h.fakes.sync.connect(SyncProvider.ICloud)
        h.unlink()
        assertTrue("the key and the sign-in stay", h.fakes.iCloud.state.value is ICloudState.Linked)
        assertNull("nothing says that it is unlinked", h.flow.state.value.outcome)
    }

    @Test
    @Ignore("Review: every storage failure is told as a failed link: 'it is not linked. Create a new code'")
    fun aFailedUnlinkIsNotToldAsAFailedLink() = runTest {
        val h = Harness(this, linkingOf = { fake ->
            object : ICloudLinking by fake {
                override suspend fun unlink() = Outcome.Failure(ICloudError.SaveFailed)
            }
        })
        h.fakes.iCloud.setState(ICloudState.Linked())
        h.unlink()
        val message = SourceStrings.resolve(ICloudText.card(h.flow.state.value.problem!!, null).message)
        assertTrue(h.fakes.iCloud.state.value is ICloudState.Linked)
        assertFalse(message, "not linked" in message)
    }
}
