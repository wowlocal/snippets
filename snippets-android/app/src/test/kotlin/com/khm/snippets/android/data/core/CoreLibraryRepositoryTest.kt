package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.LibraryAvailability
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SaveProblem
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.SyncHaltReason
import com.khm.snippets.android.data.SyncRecoveryAction
import com.khm.snippets.android.data.SyncState
import com.khm.snippets.android.data.errorOrNull
import com.khm.snippets.android.testing.realLibraryTest
import com.khm.snippets.android.testing.snippet
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.codec.SnippetLibraryCodec
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** [CoreLibraryRepository] over the real store and real files. */
class CoreLibraryRepositoryTest {
    @Test
    fun aChangeIsShownWhenTheCallReturnsAndSavedWhenFlushReturns() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "First", content = "one", tags = listOf("b", "B"))).value()
        assertEquals("First", h.library.snapshot.value.entry(id)!!.displayName)
        assertEquals(listOf("b"), h.library.snapshot.value.tags.map { it.name })
        h.library.update(id, SnippetEdit(content = "two")).value()
        assertEquals("two", h.library.snapshot.value.entry(id)!!.snippet.content)
        h.library.flush().value()
        assertEquals("two", SnippetLibraryCodec.decode(h.locations.snippetsFile.readBytes()).single().content)
        val next = h.relaunch()
        assertEquals("two", next.library.snapshot.value.entry(id)!!.snippet.content)
    }

    @Test
    fun aFlushCoversTheEditsStartedBeforeIt() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "n")).value()
        for (n in 1..50) {
            launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) { h.library.update(id, SnippetEdit(content = "edit $n")) }
            h.library.flush().value()
            assertEquals("edit $n", SnippetLibraryCodec.decode(h.locations.snippetsFile.readBytes()).single().content)
        }
    }

    @Test
    fun anUndoneDeletionComesBackOnceAndAnEntryThatIsBackAlreadyIsFine() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "n", content = "c")).value()
        val token = h.library.delete(id).value().undo!!
        assertNull(h.library.snapshot.value.entry(id))
        // The store says `false` here; the user sees the entry, so it counts as restored.
        assertTrue(h.store.undo() is com.khm.snippets.core.store.StoreResult.Success)
        assertEquals(Outcome.Success(Unit), h.library.restore(token))
        assertEquals("c", h.library.snapshot.value.entry(id)!!.snippet.content)
        assertEquals(LibraryError.UndoUnavailable, h.library.restore(token).errorOrNull())
    }

    @Test
    fun onlyADraftWithNothingInItIsBlank() = realLibraryTest { h ->
        val draft = h.library.create().value()
        assertEquals(draft, h.library.create().value())
        h.library.update(draft, SnippetEdit(content = " "))
        assertFalse(h.library.discardBlankDraft(draft))
        assertNotNull(h.library.snapshot.value.entry(draft))
        val other = h.library.create().value()
        assertTrue(h.library.discardBlankDraft(other))
        assertNull(h.library.snapshot.value.entry(other))
    }

    @Test
    fun aFullDiskIsReportedUntilItIsOverAndTheCopyIsOfferedToTheNextLaunch() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "kept")).value()
        h.library.flush().value()
        h.disk.isFull = true
        assertEquals(Outcome.Success(Unit), h.library.update(id, SnippetEdit(content = "not on disk")))
        assertEquals(LibraryError.WriteFailed, h.library.flush().errorOrNull())
        assertEquals(SaveProblem.Storage, h.library.saveProblem.first { it != null })
        assertEquals("not on disk", h.library.snapshot.value.entry(id)!!.snippet.content)
        assertTrue(h.diagnostics.events.any { it.name == "storage_failure" })

        val next = h.relaunch()
        assertEquals("", next.library.snapshot.value.entry(id)!!.snippet.content)
        val copy = next.library.unsavedLibraries().single()
        assertEquals(1, copy.count)
        next.library.restoreUnsaved(copy).value()
        assertEquals("not on disk", next.library.snapshot.value.entry(id)!!.snippet.content)
        assertTrue(next.library.unsavedLibraries().isEmpty())
        assertTrue(next.relaunch().library.unsavedLibraries().isEmpty())
    }

    @Test
    fun theReportEndsWithTheProblem() = realLibraryTest { h ->
        h.disk.isFull = true
        h.library.create(NewSnippet(name = "a")).value()
        h.library.flush()
        h.library.saveProblem.first { it == SaveProblem.Storage }
        h.disk.isFull = false
        h.library.saveProblem.first { it == null }
        assertEquals("a", SnippetLibraryCodec.decode(h.locations.snippetsFile.readBytes()).single().name)
    }

    @Test
    fun anUnreadableLibraryIsRecoveredByACompleteExportAndCheckAgain() = realLibraryTest { first ->
        first.library.create(NewSnippet(name = "lost")).value()
        first.library.flush().value()
        first.locations.snippetsFile.writeText("{damaged")
        val h = first.relaunch()
        assertEquals(LibraryAvailability.Quarantined, h.library.snapshot.value.availability)
        assertEquals(SyncState.Halted(SyncHaltReason.LocalLibraryQuarantined), h.sync.status.value.state)
        assertEquals(LibraryError.RecoveryRequired, h.library.create().errorOrNull())
        assertTrue(h.sync.performRecovery(SyncRecoveryAction.CheckAgain) is Outcome.Failure)

        assertEquals(2, h.library.checkRecovery(listOf(snippet(1), snippet(2))).value())
        assertEquals(2, h.library.recoverWith(listOf(snippet(1), snippet(2))).value())
        assertEquals("only Check Again ends it", LibraryAvailability.Quarantined, h.library.snapshot.value.availability)
        // Also when the process ends in between.
        val next = h.relaunch()
        assertEquals(Outcome.Success(Unit), next.sync.performRecovery(SyncRecoveryAction.CheckAgain))
        next.library.snapshot.first { it.availability == LibraryAvailability.Ready }
        assertNull(next.sync.status.value.recoveryAction)
        assertEquals(2, next.library.snapshot.value.entries.size)
        next.library.create(NewSnippet(name = "after")).value()
    }

    @Test
    fun aCopyOfAnEarlierRunCanRecoverAnUnreadableLibrary() = realLibraryTest { first ->
        val id = first.library.create(NewSnippet(name = "n")).value()
        first.library.flush().value()
        first.disk.isFull = true
        first.library.update(id, SnippetEdit(content = "only in the copy"))
        first.library.flush()
        first.locations.snippetsFile.writeText("{damaged")
        val h = first.relaunch()
        h.library.restoreUnsaved(h.library.unsavedLibraries().single()).value()
        h.sync.performRecovery(SyncRecoveryAction.CheckAgain)
        h.library.snapshot.first { it.availability == LibraryAvailability.Ready }
        assertEquals("only in the copy", h.library.snapshot.value.entry(id)!!.snippet.content)
        assertTrue(h.library.unsavedLibraries().isEmpty())
    }

    @Test
    fun aLinkIsStoredDisabledAndOnlyOverWhatWasReviewed() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "Mine", content = "old")).value()
        val reviewed = h.library.snapshot.value.entry(id)!!.snippet
        val incoming = reviewed.copy(content = "new")
        h.library.update(id, SnippetEdit(content = "changed meanwhile"))
        assertEquals(LibraryError.ChangedSinceReview, h.library.importShared(incoming, reviewed).errorOrNull())
        val current = h.library.snapshot.value.entry(id)!!.snippet
        assertEquals(id, h.library.importShared(incoming, current).value())
        assertFalse(h.library.snapshot.value.entry(id)!!.snippet.isEnabled)
        val created = h.library.create(NewSnippet("Linked", "x", keyword = "\\link", isEnabled = false)).value()
        assertEquals("link", h.library.snapshot.value.entry(created)!!.keyword)
        assertFalse(h.library.snapshot.value.entry(created)!!.snippet.isEnabled)
    }

    @Test
    fun aDamagedFileNamesBothSnippetsWithOneId() = realLibraryTest { h ->
        val conflicts = h.library.importSnippets(listOf(snippet(1, name = "A"), snippet(1, name = "B"))).errorOrNull()
        assertEquals(LibraryError.ImportConflicts(listOf(com.khm.snippets.android.data.ImportConflict.DuplicateId("A", "B"))), conflicts)
    }

    /** What the user typed over reaches the store: without it the typing would go over the newer body. */
    @Test
    fun anEditOverAnOlderVersionKeepsTheNewerBody() = realLibraryTest { h ->
        val id = h.library.create(NewSnippet(name = "Mail", content = "seen")).value()
        val base = h.library.snapshot.value.entry(id)!!.snippet
        h.library.update(id, SnippetEdit(content = "from the Mac")).value()
        h.library.update(id, SnippetEdit(content = "typed"), base).value()
        assertEquals("typed", h.library.snapshot.value.entry(id)!!.snippet.content)
        assertEquals(setOf("typed", "from the Mac"), h.library.snapshot.value.entries.map { it.snippet.content }.toSet())
        h.library.update(id, SnippetEdit(content = "over it")).value()
        assertEquals(2, h.library.snapshot.value.entries.size)
    }
}
