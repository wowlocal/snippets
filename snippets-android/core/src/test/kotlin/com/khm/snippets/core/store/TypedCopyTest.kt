package com.khm.snippets.core.store

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.Components
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Typing that meets a vault which changed underneath it. */
class TypedCopyTest {
    private fun vaultTest(label: String, block: suspend (Components) -> Unit) {
        val c = Components(label)
        try {
            c.createVault()
            runBlocking { c.session.unlock(c.reveal).fill(0); block(c) }
        } finally {
            c.destroy()
        }
    }

    /** A snippet that was secured after the user saw it, in a store over the same vault. */
    private fun securedTest(label: String, block: suspend (Components, LibraryStore, UUID, Snippet) -> Unit) = vaultTest(label) { c ->
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            withTimeout(60_000) {
                val store = LibraryStore(c.scratch.locations, scope, io = ProcessIo(), timing = StoreFixture.PATIENT, now = TestClock()::next)
                store.load { VaultRows(c.store) }
                val id = store.create(name = "Mail", content = "seen").value()
                val base = store.snippet(id)!!
                store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { c.store.promote(id, notifyChange = false) }.value()
                block(c, store, id, base)
            }
        } finally {
            scope.cancel()
        }
    }

    private fun Components.keep(): (UUID, Snippet) -> Boolean = { id, typed -> store.addTypedCopy(id, typed); true }
    private fun Components.bodies() = store.document!!.records.map { store.content(it.id) }
    private fun Components.token(): Pair<UUID, SecureSnippetStore.BodyBase> {
        val id = store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        return id to store.record(id)!!.let { SecureSnippetStore.BodyBase(it.contentHash, it.shell) }
    }

    @Test fun typingForASecuredSnippetGoesIntoAnOpenVaultOnce() = securedTest("typed-secure") { c, store, id, base ->
        repeat(3) { store.update(id, SnippetChanges(name = "Renamed", content = "typed"), base, keepSecurely = c.keep()).value() }
        assertTrue(store.ordinary.isEmpty(), "nothing in the clear")
        assertEquals(listOf("seen", "typed"), c.bodies())
        val copy = c.store.document!!.records.last()
        assertEquals(listOf<Any>("", false, false, true), listOf(copy.keyword, copy.isEnabled, copy.isPinned, "conflict" in copy.tags))
        assertEquals("Renamed", c.store.record(id)!!.name)
        assertEquals(2, store.state.value.secureShells.size, "the copy is on screen")
    }

    @Test fun aSecuredBodyThatIsTheTypedOneNeedsNoCopy() = securedTest("typed-same") { c, store, id, base ->
        store.update(id, SnippetChanges(content = "seen, typed"), base, keepSecurely = c.keep()).value()
        c.store.setContent("again", id)
        store.update(id, SnippetChanges(content = "again"), base, keepSecurely = c.keep()).value()
        assertEquals(listOf("again", "seen, typed"), c.bodies())
    }

    @Test fun aRefusingVaultRefusesTheEditAndPutsNothingInTheClear() = securedTest("typed-refused") { c, store, id, base ->
        c.io.beforeWrite = { file, _ -> if (file.name == "vault.json") throw IOException("full") }
        assertIs<StoreFailure.VaultRefused>(store.update(id, SnippetChanges(content = "typed"), base, keepSecurely = c.keep()).reason())
        assertTrue(store.ordinary.isEmpty())
    }

    @Test fun aLockedVaultLeavesOneOrdinaryCopy() = securedTest("typed-locked") { c, store, id, base ->
        // The base of a later offer has the time of the version that arrived meanwhile.
        repeat(3) { round -> store.update(id, SnippetChanges(content = "typed"), base.copy(updatedAt = base.updatedAt + round)) { _, _ -> false }.value() }
        assertEquals(listOf("typed"), store.ordinary.map { it.content })
        assertEquals(listOf("seen"), c.bodies())
    }

    /** The user moved the first copy into the other file: the next one must not have its id there as well. */
    @Test fun aCopyThatWasConvertedSharesItsIdWithNoOther() = securedTest("typed-moved") { c, store, id, base ->
        val changes = SnippetChanges(content = "typed")
        store.update(id, changes, base) { _, _ -> false }.value()
        val first = store.ordinary.single().id
        store.changeOnDisk(ChangeOrigin.LOCAL) { c.store.promote(first, notifyChange = false) }.value()
        store.update(id, changes, base) { _, _ -> false }.value()
        assertEquals(listOf("typed"), store.ordinary.map { it.content })
        assertTrue(store.ordinary.none { c.store.record(it.id) != null }, "one id in both files")

        c.store.addTypedCopy(id, base.copy(content = "again"))
        val second = c.store.document!!.records.last().id
        store.changeOnDisk(ChangeOrigin.LOCAL) { c.store.demote(second, notifyChange = false) }.value()
        c.store.addTypedCopy(id, base.copy(content = "again")) { copy -> store.ordinary.any { it.id == copy } }
        assertEquals("again", c.store.content(c.store.document!!.records.last().id))
        assertTrue(store.ordinary.none { c.store.record(it.id) != null }, "one id in both files")
    }

    @Test fun tagsThatCameToASecuredSnippetStay() = securedTest("typed-tags") { c, store, id, base ->
        store.toggleTag(id, "mac").value()
        store.update(id, SnippetChanges(tags = listOf("here")), base, comesBack = false).value()
        assertEquals(listOf("here", "mac"), c.store.record(id)!!.tags)
        store.delete(id).value()
        assertIs<StoreFailure.NotFound>(store.update(id, SnippetChanges(name = "Renamed"), base, comesBack = false).reason())
        assertTrue(store.ordinary.isEmpty())
    }

    /** The record arrives while the save, which found none, waits for the lock. */
    @Test fun aRecordThatComesBackWhileTheSaveWaitsIsKept() = vaultTest("back-while-waiting") { c ->
        val (id, base) = c.token()
        c.store.setContent("from the Mac", id)
        val theirs = c.store.document!!
        c.scratch.vaultFile().write(theirs.copy(records = emptyList()))
        c.store.reload()
        c.session.unlock(c.reveal).fill(0)
        c.scratch.vaultFile().write(theirs)
        c.store.setContent("typed", id, base)
        assertEquals(listOf("typed", "from the Mac"), c.bodies())
    }

    @Test fun typingThatWasTakenBackWritesNothing() = vaultTest("taken-back") { c ->
        val (id, base) = c.token()
        val before = c.vaultText()
        assertEquals(base.contentHash, c.store.setContent("seen", id, base))
        assertEquals(before, c.vaultText(), "a new clock would go over a change that is still to come")
        c.store.delete(id)
        c.store.setContent("seen", id, base)
        assertEquals(emptyList<VaultRecord>(), c.store.document!!.records)
    }
}
