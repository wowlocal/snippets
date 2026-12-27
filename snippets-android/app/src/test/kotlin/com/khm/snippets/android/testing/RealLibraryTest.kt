package com.khm.snippets.android.testing

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.atomic.AtomicBoolean

class RealLibraryTest {
    @Test
    fun nothingOfAClosedLibraryRunsIntoTheNextTest() {
        val hasEnded = AtomicBoolean()
        RealLibrary().open().use { library ->
            library.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    withContext(NonCancellable) { delay(200) }
                    hasEnded.set(true)
                }
            }
        }
        assertTrue(hasEnded.get())
    }
}
