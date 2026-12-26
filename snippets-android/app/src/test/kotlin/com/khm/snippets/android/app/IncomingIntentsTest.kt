package com.khm.snippets.android.app

import android.content.Intent
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The rest of [IncomingIntents] needs a real `Intent`: `EntryPointsTest`. */
class IncomingIntentsTest {
    /** Recents starts the activity with the link it was once opened with. */
    @Test
    fun aRequestFromRecentsWasHandledBefore() {
        assertTrue(IncomingIntents.isReplay(Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertTrue(IncomingIntents.isReplay(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY))
        assertFalse(IncomingIntents.isReplay(Intent.FLAG_ACTIVITY_NEW_TASK))
        assertFalse(IncomingIntents.isReplay(0))
    }
}
