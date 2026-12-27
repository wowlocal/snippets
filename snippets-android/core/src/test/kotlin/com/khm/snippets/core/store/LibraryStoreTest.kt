package com.khm.snippets.core.store

import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.io.FileRead
import com.khm.snippets.core.state.DurableFileIo
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.junit.Test
import java.io.File
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The mutations of the store and what they show: `SnippetStore`'s rules, the store tests
 * of `SnippetsIOSTests.swift`, `DeletionUndoTests.swift`, and the rules of blank drafts,
 * undo and edit transactions, which no Swift test covers.
 */
class LibraryStoreTest {

    /** `testFreshIOSLibraryStartsEmptyAndPersistsCRUD` */
    @Test fun aFreshLibraryStartsEmptyAndPersistsChanges() = storeTest("crud") { f ->
        val store = f.process()
        assertEquals(LibraryPhase.LOADING, store.state.value.phase)
        assertEquals(LibraryPhase.READY, store.load().phase)
        assertTrue(store.ordinary.isEmpty())
        assertFalse(f.sandbox.library.exists(), "an empty library is not written")

        val id = store.create(name = "Greeting", content = "Hello", tags = listOf(" Work ", "work")).value()
        store.update(id, SnippetChanges(keyword = "\\hello there", content = "Hello from Android")).value()
        store.saved()

        val reloaded = f.opened()
        val snippet = reloaded.ordinary.single()
        assertEquals("Greeting", snippet.name)
        assertEquals("Hello from Android", snippet.content)
        assertEquals("hello-there", snippet.keyword)
        assertEquals(listOf("Work"), snippet.tags)
        assertEquals(store.ordinary, reloaded.ordinary, "memory and disk say the same, dates included")
        assertEquals(store.deviceId, reloaded.deviceId)
    }

    @Test fun nothingChangesBeforeTheLibraryIsLoaded() = storeTest("loading") { f ->
        val store = f.process()
        assertEquals(StoreFailure.NotLoaded, store.create().reason())
        assertEquals(StoreFailure.NotLoaded, store.delete(UUID.randomUUID()).reason())
        assertEquals(StoreFailure.NotLoaded, store.changeOnDisk(ChangeOrigin.LOCAL) { error("must not run") }.reason())
        assertEquals(StoreFailure.NotLoaded, store.checkRecoveryCandidate(emptyList()).reason())
        assertTrue(store.isLibraryQuarantined, "a backup must not take an unread library for an empty one")
        store.saved()
        assertTrue(f.disk().isEmpty())
    }

    /** `testDebouncedWriteLeavesHeavyOperationOffMainActor`: nothing but suspension happens on the caller's thread. */
    @Test fun noFileIsTouchedOnTheCallersThread() = storeTest("main-safe") { f ->
        f.seed(plain(1))
        val main = Executors.newSingleThreadExecutor { Thread(it, "caller") }.asCoroutineDispatcher()
        val threads = java.util.Collections.synchronizedSet(HashSet<String>())
        val io = object : DurableFileIo by ProcessIo() {
            private val inner = ProcessIo()
            override fun read(file: File): FileRead = inner.read(file).also { threads.add(Thread.currentThread().name) }
            override fun writeAtomically(data: ByteArray, destination: File, temporaryDirectory: File) {
                threads.add(Thread.currentThread().name)
                inner.writeAtomically(data, destination, temporaryDirectory)
            }
        }
        withContext(main) {
            val store = f.opened(io)
            store.update(plain(1).id, SnippetChanges(name = "x"))
            store.setPinned(plain(1).id, true)
            store.saved()
            store.readForSync { }
        }
        main.close()
        assertTrue(threads.isNotEmpty())
        assertTrue(threads.none { it.startsWith("caller") }, "$threads")
    }

    @Test fun anEditThatChangesNothingLeavesTheDateAlone() = storeTest("no-op") { f ->
        f.seed(plain(1, keyword = "kw"))
        val io = ProcessIo()
        val store = f.opened(io)
        val before = store.state.value
        store.update(plain(1).id, SnippetChanges(name = "Snippet 1", keyword = "\\kw ", content = "body 1")).value()
        store.setEnabled(plain(1).id, true).value()
        store.update(plain(1).id, SnippetChanges()).value()
        assertSame(before, store.state.value, "nothing was published")
        store.saved()
        assertEquals(0, io.libraryWrites.get())

        store.update(plain(1).id, SnippetChanges(name = "New")).value()
        val edited = store.ordinary.single()
        assertEquals(plain(1).createdAt, edited.createdAt)
        assertTrue(edited.updatedAt > plain(1).updatedAt)
    }

    /** A Swift string cannot hold half a surrogate pair; one here would look edited after every read. */
    @Test fun brokenTextIsRepairedOnTheWayIn() = storeTest("surrogates") { f ->
        val store = f.opened()
        val id = store.create(name = "a\uD83D", content = "\uDE00b", tags = listOf("t\uD83D")).value()
        store.toggleTag(id, "u\uD83D").value()
        assertEquals("a\uFFFD", store.snippet(id)?.name)
        assertEquals(listOf("t\uFFFD", "u\uFFFD"), store.snippet(id)?.tags)
        store.toggleTag(id, "u\uD83D").value()
        assertEquals(listOf("t\uFFFD"), store.snippet(id)?.tags)
        store.saved()
        assertEquals(store.ordinary, f.disk())
    }

    @Test fun missingSnippetsAreReported() = storeTest("missing") { f ->
        val store = f.opened()
        val id = UUID.randomUUID()
        val answers = listOf(
            store.update(id, SnippetChanges(name = "x")), store.delete(id), store.duplicate(id), store.setPinned(id, true),
            store.setEnabled(id, false), store.toggleTag(id, "t"), store.shareLink(id),
        )
        assertTrue(answers.all { it == StoreResult.Failure(StoreFailure.NotFound) }, "$answers")
    }

    @Test fun togglingATagUsesItsIdentityAndKeepsTheOthers() = storeTest("tags") { f ->
        f.seed(plain(1).copy(tags = listOf("Café", "work")))
        val store = f.opened()
        store.toggleTag(plain(1).id, "CAFE").value()
        assertEquals(listOf("work"), store.ordinary.single().tags)
        store.toggleTag(plain(1).id, "  New   tag ").value()
        assertEquals(listOf("work", "New tag"), store.ordinary.single().tags)
    }

    // Duplicate

    @Test fun aCopyFollowsItsSourceAndNeverCompetesForTheKeyword() = storeTest("duplicate") { f ->
        val source = plain(2, name = "  Greeting ", keyword = "hi").copy(tags = listOf("a"), isPinned = true)
        f.seed(plain(1), source, plain(3, name = "", content = "first line"), plain(4, keyword = "off").copy(isEnabled = false))
        val store = f.opened()

        val copy = assertNotNull(store.snippet(store.duplicate(source.id).value()))
        assertEquals("Greeting Copy", copy.name)
        assertEquals(source.copy(id = copy.id, name = copy.name, isEnabled = false, createdAt = copy.createdAt, updatedAt = copy.updatedAt), copy)
        assertEquals(2, store.ordinary.indexOf(copy), "right after its source")
        assertTrue(assertNotNull(store.snippet(source.id)).isEnabled)

        val unnamed = assertNotNull(store.snippet(store.duplicate(plain(3).id).value()))
        assertEquals("", unnamed.name, "a name taken from the content would stop following it")
        assertTrue(unnamed.isEnabled, "without a keyword there is nothing to compete for")
        assertFalse(assertNotNull(store.snippet(store.duplicate(plain(4).id).value())).isEnabled)
    }

    // Blank drafts

    @Test fun aBlankDraftIsReusedAndDiscardedWithoutATrace() = storeTest("draft") { f ->
        f.seed(plain(1))
        val store = f.opened()
        val draft = store.create().value()
        assertEquals(draft, store.create().value(), "asking again gives the same draft")
        assertEquals(2, store.ordinary.size)

        // Typed into and cleared again, enabled off and on: it is blank once more.
        store.beginEditTransaction()
        store.update(draft, SnippetChanges(name = "x")).value()
        store.commitEditTransaction()
        store.update(draft, SnippetChanges(name = "")).value()
        store.setEnabled(draft, false).value()
        assertTrue(store.discardBlankDraft(draft))
        assertFalse(store.discardBlankDraft(draft))
        assertEquals(listOf(plain(1)), store.ordinary)
        assertEquals(false, store.undo().value(), "no level is left that only the draft was in")
        store.saved()
        assertEquals(listOf(plain(1)), f.disk())
    }

    @Test fun aDraftThatHoldsTextIsNeverDiscarded() = storeTest("draft-text") { f ->
        val store = f.opened()
        val draft = store.create().value()
        store.update(draft, SnippetChanges(content = " ")).value()
        assertFalse(store.discardBlankDraft(draft), "a single space is somebody's text")
        assertNotNull(store.snippet(draft))

        val seeded = store.create(tags = listOf("work")).value()
        assertFalse(store.discardBlankDraft(seeded), "it was created with something in it")
        assertNotEquals(seeded, store.create().value())
    }

    @Test fun discardingADraftKeepsTheOtherStepsOfTheHistory() = storeTest("draft-history") { f ->
        f.seed(plain(1))
        val store = f.opened()
        store.setPinned(plain(1).id, true).value()
        val draft = store.create().value()
        store.update(plain(1).id, SnippetChanges(name = "renamed")).value()
        assertTrue(store.discardBlankDraft(draft))
        assertTrue(store.undo().value())
        assertEquals("Snippet 1", store.ordinary.single().name)
        assertTrue(store.ordinary.single().isPinned)
        assertTrue(store.undo().value())
        assertEquals(listOf(plain(1)), store.ordinary)
        assertFalse(store.undo().value())
    }

    // Deletions with a token: `DeletionUndoTests.swift`

    /** `testScopedRestorePreservesInterveningMutationAndOriginalOrder` */
    @Test fun restoringKeepsWhatHappenedSinceAndTheOriginalOrder() = storeTest("restore") { f ->
        val store = f.opened()
        val deleted = store.create(name = "Delete me", content = "Original").value()
        val survivor = store.create(name = "Keep me", content = "Before").value()
        val original = store.snippet(deleted)

        val deletion = store.delete(deleted).value()
        assertEquals("Delete me", deletion.name)
        assertFalse(deletion.wasSecure)
        store.update(survivor, SnippetChanges(content = "After")).value()
        store.setPinned(survivor, true).value()

        assertTrue(store.restore(assertNotNull(deletion.undo)).value())
        assertEquals(listOf(survivor, deleted), store.ordinary.map { it.id })
        assertEquals("After", store.snippet(survivor)?.content)
        assertEquals(original, store.snippet(deleted), "exactly the snippet that was deleted")

        store.saved()
        assertEquals(store.ordinary, f.opened().ordinary)
    }

    /** `testScopedRestoreIsOneShotAndCannotUndoAnotherAction` */
    @Test fun aTokenWorksOnce() = storeTest("one-shot") { f ->
        val store = f.opened()
        val deleted = store.create(name = "Delete me").value()
        val survivor = store.create(name = "Keep me").value()
        val token = assertNotNull(store.delete(deleted).value().undo)
        assertTrue(store.restore(token).value())
        store.setPinned(survivor, true).value()
        assertEquals(StoreFailure.UndoUnavailable, store.restore(token).reason())
        assertTrue(assertNotNull(store.snippet(survivor)).isPinned)
        assertNotNull(store.snippet(deleted))
    }

    /** `testScopedRestoreDoesNotReplaceARecordRestoredByGlobalUndo` */
    @Test fun restoringNeverReplacesASnippetThatIsBackAlready() = storeTest("restored-already") { f ->
        val store = f.opened()
        val id = store.create(name = "Current").value()
        val token = assertNotNull(store.delete(id).value().undo)
        assertTrue(store.undo().value())
        store.update(id, SnippetChanges(name = "Newer")).value()
        assertFalse(store.restore(token).value())
        assertEquals("Newer", store.ordinary.single().name)
    }

    @Test fun aNewerDeletionReplacesTheTokenAndOnlyFiftyAreKept() = storeTest("tokens") { f ->
        f.seed((1..60).map { plain(it) })
        val store = f.opened()
        val first = assertNotNull(store.delete(plain(1).id).value().undo)
        store.undo().value()
        val second = assertNotNull(store.delete(plain(1).id).value().undo)
        assertEquals(StoreFailure.UndoUnavailable, store.restore(first).reason())
        assertTrue(store.restore(second).value())

        val tokens = (1..60).map { assertNotNull(store.delete(plain(it).id).value().undo) }
        assertEquals(10, tokens.count { store.restore(it) is StoreResult.Failure }, "the oldest are dropped")
    }

    /** `testScopedDeleteAndRestoreReportUserIntentToSync` */
    @Test fun syncHearsOfDeletionsAndRestorationsBeforeTheChange() = storeTest("intents") { f ->
        val store = f.opened()
        val id = store.create(name = "Delete me").value()
        val delegate = RecordingDelegate(store)
        store.syncDelegate = delegate
        val token = assertNotNull(store.delete(id).value().undo)
        store.restore(token).value()
        store.undo().value()
        store.undo().value()
        store.redo().value()
        store.update(id, SnippetChanges(name = "x"))
        assertEquals(
            listOf(
                "deleted:1", "changed:LOCAL", "restored:1", "changed:LOCAL", "deleted:1", "changed:LOCAL",
                "restored:1", "changed:LOCAL", "deleted:1", "changed:LOCAL",
            ),
            delegate.events.toList(),
        )
        assertEquals(listOf(0, 1, 0, 1, 0), delegate.seen.map { it.ordinary.size }, "each change was already visible")
    }

    // Undo and redo

    @Test fun undoAndRedoWalkTheWholeLibrary() = storeTest("undo") { f ->
        f.seed(plain(1))
        val store = f.opened()
        val states = ArrayList(listOf(store.ordinary))
        store.update(plain(1).id, SnippetChanges(name = "renamed")).value()
        states.add(store.ordinary)
        store.create(name = "second").value()
        states.add(store.ordinary)
        store.importSnippets(listOf(plain(5), plain(6))).value()
        states.add(store.ordinary)
        store.delete(plain(1).id).value()
        states.add(store.ordinary)

        for (expected in states.reversed().drop(1)) {
            assertTrue(store.undo().value())
            assertEquals(expected, store.ordinary)
        }
        assertFalse(store.undo().value())
        for (expected in states.drop(1)) {
            assertTrue(store.redo().value())
            assertEquals(expected, store.ordinary)
        }
        assertFalse(store.redo().value())
        store.undo().value()
        store.setPinned(plain(1).id, true).value()
        assertFalse(store.redo().value(), "a new change ends the redo history")
        store.saved()
        assertEquals(store.ordinary, f.disk())
    }

    @Test fun onlyFiftyLevelsAreKept() = storeTest("levels") { f ->
        f.seed(plain(1))
        val store = f.opened()
        repeat(60) { store.update(plain(1).id, SnippetChanges(name = "name $it")).value() }
        repeat(50) { assertTrue(store.undo().value()) }
        assertFalse(store.undo().value())
        assertEquals("name 9", store.ordinary.single().name)
    }

    @Test fun theEditsOfOneFocusAreOneStep() = storeTest("transaction") { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val id = plain(1).id
        store.beginEditTransaction()
        for (text in listOf("H", "He", "Hello")) store.update(id, SnippetChanges(name = text)).value()
        store.beginEditTransaction()
        store.commitEditTransaction()
        assertTrue(store.undo().value())
        assertEquals("Snippet 1", store.snippet(id)?.name)
        assertTrue(store.redo().value())

        store.beginEditTransaction()
        store.commitEditTransaction()
        assertTrue(store.undo().value(), "a focus without an edit is no step")
        assertEquals("Snippet 1", store.snippet(id)?.name)
        assertFalse(store.undo().value())
    }

    @Test fun anActionInsideAFocusSplitsItsEdits() = storeTest("split") { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val id = plain(1).id
        store.beginEditTransaction()
        store.update(id, SnippetChanges(name = "before")).value()
        store.setPinned(plain(2).id, true).value()
        store.update(id, SnippetChanges(name = "aft")).value()
        store.update(id, SnippetChanges(name = "after")).value()
        store.commitEditTransaction()

        fun picture() = store.snippet(id)?.name to store.snippet(plain(2).id)?.isPinned
        assertEquals("after" to true, picture())
        store.undo().value()
        assertEquals("before" to true, picture())
        store.undo().value()
        assertEquals("before" to false, picture())
        store.undo().value()
        assertEquals("Snippet 1" to false, picture())
        assertFalse(store.undo().value())
    }

    // Order of calls, damaged files, the first-run copy

    @Test fun callsStartedOneAfterTheOtherTakeEffectInThatOrder() = storeTest("order") { f ->
        f.seed(plain(1))
        val store = f.opened()
        val main = Executors.newSingleThreadExecutor { Thread(it, "caller") }.asCoroutineDispatcher()
        withContext(main) {
            repeat(500) { index -> launch { store.update(plain(1).id, SnippetChanges(content = "text $index")) } }
            launch { store.saved() }.join()
        }
        main.close()
        assertEquals("text 499", store.ordinary.single().content)
        assertEquals("text 499", f.disk().single().content, "the flush covers everything called before it")
    }

    @Test fun aRepeatedIdNeverHidesASnippet() = storeTest("repeated-ids") { f ->
        f.seed(plain(1), plain(2), plain(1), plain(1, content = "other body"))
        val store = f.opened()
        assertEquals(listOf("body 1", "body 2", "other body"), store.ordinary.map { it.content })
        assertEquals(3, store.ordinary.map { it.id }.toSet().size)
        store.saved()
        assertEquals(store.ordinary, f.opened().ordinary, "repaired once")
    }

    @Test fun theLibraryIsCopiedOnceBeforeTheFirstWrite() = storeTest("first-run") { f ->
        f.seed(plain(1))
        f.opened().setPinned(plain(1).id, true).value()
        f.opened()
        val copy = f.backups("pre-sync-").single()
        assertEquals(listOf(plain(1)), com.khm.snippets.core.codec.SnippetLibraryCodec.decode(copy.readBytes()))
    }

    @Test fun aSharedLinkRoundTripsAndDiagnosticTextNamesNothing() = storeTest("share") { f ->
        val store = f.opened()
        val id = store.create(name = "Private name", content = "private body").value()
        store.update(id, SnippetChanges(keyword = "private-kw")).value()
        val link = store.shareLink(id).value()
        assertEquals("private body", SnippetDeepLink.snippet(link).content)
        val deletion = store.delete(id).value()
        val texts = listOf(
            store.state.value, deletion, SnippetChanges(name = "Private name"), store.reviewLink(link).value(),
            store.importSnippets(listOf(plain(1, "Private name", "private-kw"), plain(2, "Private name", "private-kw"))),
        ).map { it.toString() }
        assertTrue(texts.none { it.contains("rivate") }, "$texts")
        assertNull(store.snippet(id))
    }
}
