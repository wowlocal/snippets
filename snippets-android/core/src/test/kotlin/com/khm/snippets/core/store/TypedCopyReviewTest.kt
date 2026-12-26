package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.Components
import com.khm.snippets.core.vault.SecureSnippetStore
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Ignore
import org.junit.Test

/** What becomes of a typed copy the user has touched, when the same text comes again. */
class TypedCopyReviewTest {
    /** A snippet that was secured after the user saw it, in a store over the same vault. */
    private fun securedTest(label: String, block: suspend (Components, LibraryStore, UUID, Snippet) -> Unit) {
        val c = Components(label)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            c.createVault()
            runBlocking {
                withTimeout(60_000) {
                    c.session.unlock(c.reveal).fill(0)
                    val store = LibraryStore(c.scratch.locations, scope, io = ProcessIo(), timing = StoreFixture.PATIENT, now = TestClock()::next)
                    store.load { VaultRows(c.store) }
                    val id = store.create(name = "Mail", content = "seen").value()
                    val base = store.snippet(id)!!
                    store.secureElsewhere(c, id)
                    block(c, store, id, base)
                }
            }
        } finally {
            scope.cancel()
            c.destroy()
        }
    }

    private suspend fun LibraryStore.secureElsewhere(c: Components, id: UUID) =
        changeOnDisk(ChangeOrigin.REMOTE_SYNC) { c.store.promote(id, notifyChange = false) }.value()

    private suspend fun LibraryStore.ordinaryElsewhere(c: Components, id: UUID) =
        changeOnDisk(ChangeOrigin.REMOTE_SYNC) { c.store.demote(id, notifyChange = false) }.value()

    private fun Components.keep(): (UUID, Snippet) -> Boolean = { id, typed -> store.addTypedCopy(id, typed); true }
    private fun Components.bodies() = store.document!!.records.map { store.content(it.id) }
    private fun Components.copyOf(id: UUID) = store.document!!.records.first { it.id != id }.id

    private suspend fun LibraryStore.type(id: UUID, base: Snippet, keep: (UUID, Snippet) -> Boolean = { _, _ -> false }) =
        update(id, SnippetChanges(content = "typed"), base, keepSecurely = keep).value()

    @Ignore("Open: a typed copy is found by its id, whatever has become of its body since")
    @Test fun theSameTextAgainIsKeptAlthoughItsOrdinaryCopyWasEdited() = securedTest("again-ordinary") { c, store, id, base ->
        store.type(id, base)
        store.update(store.ordinary.single().id, SnippetChanges(content = "something else")).value()
        store.ordinaryElsewhere(c, id)
        val again = store.snippet(id)!!
        store.secureElsewhere(c, id)
        store.type(id, again)
        assertTrue(store.ordinary.any { it.content == "typed" }, "${store.ordinary.map { it.content }}")
    }

    @Ignore("Open: a typed copy is found by its id, whatever has become of its body since")
    @Test fun theSameTextAgainIsKeptAlthoughItsSecureCopyWasEdited() = securedTest("again-secure") { c, store, id, base ->
        store.type(id, base, c.keep())
        c.store.setContent("something else", c.copyOf(id))
        store.type(id, base, c.keep())
        assertTrue("typed" in c.bodies(), "${c.bodies()}")
    }

    @Test fun theSameTextAgainIsKeptAlthoughItsCopyWasDeleted() = securedTest("again-deleted") { c, store, id, base ->
        store.type(id, base)
        store.delete(store.ordinary.single().id).value()
        store.type(id, base)
        assertEquals(listOf("typed"), store.ordinary.map { it.content })
        store.type(id, base, c.keep())
        store.delete(c.copyOf(id)).value()
        store.type(id, base, c.keep())
        assertEquals(listOf("seen", "typed"), c.bodies())
    }

    /** Made ordinary elsewhere, typed the same text again after its copy was edited: [SecureSnippetStore.setContent]. */
    @Ignore("Open: a typed copy is found by its id, whatever has become of its body since")
    @Test fun typingForASnippetMadeOrdinaryIsKeptAlthoughItsCopyWasEdited() = securedTest("again-moved") { c, store, id, _ ->
        val seen = c.store.record(id)!!.let { SecureSnippetStore.BodyBase(it.contentHash, it.shell) }
        store.ordinaryElsewhere(c, id)
        c.store.setContent("typed", id, seen)
        c.store.setContent("something else", c.store.document!!.records.single().id)
        c.store.setContent("typed", id, seen)
        assertTrue("typed" in c.bodies(), "${c.bodies()}")
    }
}
