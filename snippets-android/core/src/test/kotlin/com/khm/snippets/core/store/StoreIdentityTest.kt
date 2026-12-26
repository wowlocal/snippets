package com.khm.snippets.core.store

import com.khm.snippets.core.codec.SnippetLibraryCodec
import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.state.LibraryQuarantineMarker
import org.junit.Test
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One review is stored once, and no id is ever in the library twice, whatever brought it there. */
class StoreIdentityTest {

    @Test fun acceptingAReviewAgainGivesTheFirstAnswerAndChangesNothing() = storeTest("accept-twice") { f ->
        val target = plain(1, name = "Mine", keyword = "sig")
        f.seed(target)
        val store = f.opened()
        val shared = SnippetDeepLink.url(plain(50, keyword = "SIG", content = "shared"), isSecure = false)
        val unrelated = SnippetDeepLink.url(plain(51, keyword = "new", content = "shared"), isSecure = false)
        for (link in listOf("snippets://new?name=n&content=body", unrelated, shared)) {
            val review = store.reviewLink(link).value()
            val id = store.acceptLink(review).value()
            val after = store.state.value
            assertEquals(id, store.acceptLink(review).value(), link)
            assertEquals(after.revision, store.state.value.revision, "nothing was published")

            // The user has moved on. The old review may neither overwrite nor resurrect anything.
            store.update(id, SnippetChanges(content = "edited since")).value()
            assertEquals(id, store.acceptLink(review).value())
            assertEquals("edited since", store.snippet(id)?.content)
            if (id != target.id) {
                store.delete(id).value()
                assertEquals(id, store.acceptLink(review).value())
                assertNull(store.snippet(id))
            }
        }
        store.saved()
        assertEquals(store.ordinary, f.disk())
    }

    @Test fun aRefusedReviewIsNotRemembered() = storeTest("accept-refused") { f ->
        f.seed(plain(1, keyword = "sig"))
        val store = f.opened()
        val link = SnippetDeepLink.url(plain(50, keyword = "sig", content = "shared"), isSecure = false)
        val review = store.reviewLink(link).value()
        store.setPinned(plain(1).id, true).value()
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason())
        store.setPinned(plain(1).id, false).value()
        assertEquals(StoreFailure.LinkReviewOutdated, store.acceptLink(review).reason(), "the date moved as well")
    }

    private val doubled = listOf(plain(1), plain(2), plain(1, content = "another record"), plain(2))

    private fun assertRepaired(store: LibraryStore) {
        assertEquals(store.ordinary.map { it.id }.distinct(), store.ordinary.map { it.id })
        assertEquals(listOf("body 1", "body 2", "another record"), store.ordinary.map { it.content }, "only the exact repeat goes")
    }

    @Test fun aFileThatRepeatsAnIdIsRepairedWhereverItIsReadFrom() = storeTest("repair") { f ->
        f.seed(doubled)
        val launched = f.opened()
        assertRepaired(launched)
        launched.saved()
        assertEquals(launched.ordinary, f.disk())

        f.seed(plain(1))
        val store = f.opened()
        store.changeOnDisk(ChangeOrigin.EXTERNAL) { f.seed(doubled) }.value()
        assertRepaired(store)
        store.saved()
        assertEquals(store.ordinary, f.disk())

        // The same while an edit waits to be saved, so that the two are merged.
        store.update(plain(2).id, SnippetChanges(name = "Renamed")).value()
        f.seed(doubled)
        store.saved()
        assertEquals(store.ordinary.map { it.id }.distinct(), store.ordinary.map { it.id })
        assertEquals(store.ordinary, f.disk())
    }

    /** Nothing may be written while the library is quarantined, so it is shown as it is until then. */
    @Test fun aRestoredLibraryIsRepairedOnceItsReviewIsOver() = storeTest("repair-recovered") { f ->
        f.seed(plain(9))
        val marker = LibraryQuarantineMarker(f.sandbox.locations)
        marker.write()
        val store = f.opened()
        f.seed(doubled)
        val bytes = Files.readAllBytes(f.sandbox.library.toPath())
        assertTrue(store.adoptRecoveredLibrary())
        assertEquals(doubled, store.ordinary)
        assertEquals(doubled, store.readForSync(inReview = true) { it.snippets }.value())
        assertTrue(bytes.contentEquals(Files.readAllBytes(f.sandbox.library.toPath())))

        marker.removeDurably()
        assertTrue(store.finishRecovery())
        assertRepaired(store)
        store.saved()
        assertEquals(store.ordinary, SnippetLibraryCodec.decode(Files.readAllBytes(f.sandbox.library.toPath())))
    }

    /** A link of megabytes must not hold up an edit, a save or the main thread. */
    @Test fun aLinkIsReadWithoutTheStoresLock() = storeTest("link-lock") { f ->
        f.seed(plain(1))
        var isReading = false
        var answered: Boolean? = null
        lateinit var store: LibraryStore
        store = f.process(now = {
            if (isReading) {
                // Needs the lock, from another thread.
                answered = CompletableFuture.supplyAsync { store.hasUnsavedChanges }.get(20, TimeUnit.SECONDS)
            }
            800_000_000.0
        })
        store.load()
        isReading = true
        assertNotNull(store.reviewLink("snippets://new?content=x").value())
        isReading = false
        assertEquals(false, answered)
        assertFalse(store.hasUnsavedChanges)
    }
}
