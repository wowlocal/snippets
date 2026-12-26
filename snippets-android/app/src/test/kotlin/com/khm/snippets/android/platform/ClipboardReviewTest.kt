package com.khm.snippets.android.platform

import com.khm.snippets.android.testing.FakeClipboard
import com.khm.snippets.android.testing.RecordingScheduler
import com.khm.snippets.android.testing.appScope
import com.khm.snippets.android.testing.monotonicClock
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Ignore
import org.junit.Test

/** Defects found when the copied recovery code was reviewed. Each case fails until its defect is fixed. */
class ClipboardReviewTest {
    @Test
    @Ignore("Review: the timer of a copied recovery code goes on after another copy and clears that one in the background")
    fun aLaterCopyIsNotClearedByTheTimerOfTheCode() = runTest {
        val clipboard = FakeClipboard()
        val service = ClipboardService(clipboard, testScheduler.monotonicClock(), appScope(), RecordingScheduler())
        service.copySecret("fictional-code", CODE_LIFETIME)
        advanceTimeBy(30_000)
        service.copyOrdinary("an ordinary snippet")
        clipboard.readable = false // The user goes to the app it is meant for.
        advanceTimeBy(CODE_LIFETIME)
        assertEquals("an ordinary snippet", clipboard.text)
    }

    @Test
    @Ignore("Review: the timer of a copied recovery code cancels the alarm that guards a secure copy made after it")
    fun theAlarmOfALaterSecureCopyStays() = runTest {
        val clipboard = FakeClipboard()
        val backstop = RecordingScheduler()
        val service = ClipboardService(clipboard, testScheduler.monotonicClock(), appScope(), backstop)
        service.copySecret("fictional-code", CODE_LIFETIME)
        advanceTimeBy(CODE_LIFETIME - 10_000)
        service.copySecure("Token", "fictional-body")
        advanceTimeBy(20_000)
        assertEquals("fictional-body", clipboard.text)
        assertTrue("the process may still end before the body is cleared", backstop.active)
    }

    private companion object {
        const val CODE_LIFETIME = 120_000L
    }
}
