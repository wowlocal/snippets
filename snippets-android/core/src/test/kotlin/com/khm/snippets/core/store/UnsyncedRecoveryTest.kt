package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateFile
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** `Check Again` on a device that has never synced ([UnsyncedRecovery]). */
class UnsyncedRecoveryTest {
    private fun StoreFixture.recovery(store: LibraryStore, io: ProcessIo = ProcessIo()) = UnsyncedRecovery(store, sandbox.locations, io)
    private fun StoreFixture.halt(): Halt? = SyncStateFile(sandbox.locations).load().loadedState?.halt
    private fun StoreFixture.marker() = LibraryQuarantineMarker(sandbox.locations)

    @Test fun checkAgainOpensAReplacedLibraryAndTakesTheStopDown() = storeTest("check-again") { f ->
        f.damage()
        val store = f.opened()
        assertEquals(UnsyncedRecovery.Result.STILL_UNREADABLE, f.recovery(store).checkAgain())
        assertNotNull(f.halt())
        assertTrue(f.marker().exists())

        store.replaceQuarantinedLibrary(listOf(plain(1))).value()
        assertEquals(UnsyncedRecovery.Result.FINISHED, f.recovery(store).checkAgain())
        assertNull(f.halt())
        assertFalse(f.marker().exists())
        store.create(name = "after").value()
        store.saved()
        val next = f.opened()
        assertEquals(LibraryPhase.READY, next.state.value.phase)
        assertEquals(2, next.ordinary.size)
        // Asked again with nothing to do.
        assertEquals(UnsyncedRecovery.Result.FINISHED, f.recovery(next).checkAgain())
    }

    @Test fun aKillAtAnyMomentOfTheCheckCanBeFinishedByTheNext() {
        for (kill in 1..3) {
            storeTest("check-again-kill-$kill") { f ->
                f.damage()
                val store = f.opened()
                store.replaceQuarantinedLibrary(listOf(plain(1))).value()
                val result = f.recovery(store, ProcessIo().apply { killBefore = kill }).checkAgain()
                val next = f.opened()
                assertEquals(listOf(plain(1)), next.ordinary, "kill $kill, $result")
                if (result != UnsyncedRecovery.Result.FINISHED) assertEquals(LibraryPhase.QUARANTINED, next.state.value.phase)
                assertEquals(UnsyncedRecovery.Result.FINISHED, f.recovery(next).checkAgain())
                assertEquals(LibraryPhase.READY, f.opened().state.value.phase)
            }
        }
    }

    @Test fun aDeviceThatHasSyncedLeavesTheCheckToTheEngine() = storeTest("check-again-synced") { f ->
        f.damage()
        val store = f.opened()
        store.replaceQuarantinedLibrary(listOf(plain(1))).value()
        val provider = File(f.sandbox.locations.syncProvidersFolder, "0".repeat(32)).apply { mkdirs() }
        // An empty folder is no history.
        val base = File(provider, "base.json")
        Files.write(base.toPath(), "{}".toByteArray())
        assertEquals(UnsyncedRecovery.Result.NEEDS_SYNC, f.recovery(store).checkAgain())
        assertNotNull(f.halt())
        assertTrue(f.marker().exists())
        Files.delete(base.toPath())
        assertEquals(UnsyncedRecovery.Result.FINISHED, f.recovery(store).checkAgain())
    }

    @Test fun anotherStopIsLeftAlone() = storeTest("check-again-other") { f ->
        f.seed(plain(1))
        f.marker().write()
        val store = f.opened()
        val other = Halt(HaltReason.BACKEND_REFUSED, HaltDetail.of("other"), 0.0)
        val file = SyncStateFile(f.sandbox.locations)
        file.updateHalt(1_000, other, expecting = null) { SyncState.fresh(store.deviceId) }
        assertEquals(UnsyncedRecovery.Result.FINISHED, f.recovery(store).checkAgain())
        assertEquals(other, f.halt())
    }

    // The parts of the store the app's links use directly.

    @Test fun aReviewKeptByTheAppIsAcceptedLikeOneOfTheStore() = storeTest("app-review") { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val incoming: Snippet = plain(1).copy(content = "newer", isEnabled = false)
        val review = LinkReview(com.khm.snippets.core.interchange.SnippetDeepLink.Kind.SHARE, incoming, plain(2))
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason())
        val current = LinkReview(review.kind, incoming, plain(1))
        assertEquals(plain(1).id, store.acceptLink(current).value())
        assertEquals("newer", store.snippet(plain(1).id)?.content)
        assertFalse(store.snippet(plain(1).id)!!.isEnabled)
    }

    @Test fun aCreationWithAKeywordIsOneDisabledStep() = storeTest("create-keyword") { f ->
        val store = f.opened()
        val id = store.create(name = "Linked", content = "x", keyword = "\\my key", isEnabled = false).value()
        val created = store.snippet(id)!!
        assertEquals("my-key", created.keyword)
        assertFalse(created.isEnabled)
        assertTrue(store.undo().value())
        assertTrue(store.ordinary.isEmpty())
        // A keyword alone is not a blank draft.
        val first = store.create(keyword = "only").value()
        assertFalse(store.discardBlankDraft(first))
    }
}
