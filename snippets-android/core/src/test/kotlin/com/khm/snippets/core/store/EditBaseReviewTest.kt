package com.khm.snippets.core.store

import com.khm.snippets.core.library.LibraryTransaction
import com.khm.snippets.core.merge.FieldMerge
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.model.SnippetTagging
import com.khm.snippets.core.vault.Components
import com.khm.snippets.core.vault.RealVault
import com.khm.snippets.core.vault.SecureSnippetStore
import com.khm.snippets.core.vault.VaultRecord
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Ignore
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Review of edits that are saved together with what they were typed over. */
class EditBaseReviewTest {

    private class App(val c: Components) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = LibraryStore(c.scratch.locations, scope, io = ProcessIo(), timing = StoreFixture.PATIENT, now = TestClock()::next)
        suspend fun secured(content: String): Pair<UUID, Snippet> {
            val id = store.create(name = "Mail", content = content).value()
            val base = store.snippet(id)!!
            c.session.unlock(c.reveal).fill(0)
            store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { c.store.promote(id, notifyChange = false) }.value()
            return id to base
        }
        fun close() = scope.cancel()
    }

    private fun appTest(label: String, block: suspend (App) -> Unit) {
        val c = Components(label)
        c.createVault()
        val app = App(c)
        try {
            runBlocking { withTimeout(60_000) { app.store.load { VaultRows(c.store) }; block(app) } }
        } finally {
            app.close()
            c.destroy()
        }
    }

    private fun vaultTest(label: String, block: suspend (Components) -> Unit) {
        val c = Components(label)
        try {
            c.createVault()
            runBlocking { c.session.unlock(c.reveal).fill(0); block(c) }
        } finally {
            c.destroy()
        }
    }

    private suspend fun LibraryStore.applyRemote(f: StoreFixture, change: (List<Snippet>) -> List<Snippet>) =
        changeOnDisk(ChangeOrigin.REMOTE_SYNC) {
            LibraryTransaction(f.sandbox.locations, ProcessIo()).perform(2_000) { it.change(snippets = change(it.snippets)) }.snippets
        }.value()

    // The merge itself

    private fun MergeRandom.edited(from: Snippet, tag: String, time: Double): Snippet = from.copy(
        name = if (oneIn(3)) pick(listOf("A", "B", "")) else from.name,
        keyword = if (oneIn(3)) pick(listOf("a", "b", "")) else from.keyword,
        content = if (bool()) pick(listOf("$tag ${int(3)}", "same", "seen", "")) else from.content,
        tags = if (oneIn(3)) SnippetTagging.normalizedTags(List(int(3)) { pick(listOf("x", "y", "Z")) }) else from.tags,
        isEnabled = if (oneIn(4)) !from.isEnabled else from.isEnabled,
        isPinned = if (oneIn(4)) !from.isPinned else from.isPinned,
        updatedAt = time,
    )

    /** No changed body is lost, a copy is made only for one, and what was not typed is the library's. */
    @Test fun anEditOverAnyVersionLosesNoBodyAndMakesNoNeedlessCopy() {
        val random = MergeRandom(0x5EED)
        var copies = 0
        repeat(20_000) { round ->
            val base = random.edited(plain(1, name = "Seen", keyword = "seen", content = "seen"), "base", 700_000_100.0)
            val edit = random.edited(base, "typed", base.updatedAt)
            // The clock of the other device may be anywhere.
            val current = random.edited(base, "theirs", 700_000_000.0 + random.int(300))
            val (merged, copy) = LocalMerge.mergeEdit(base, edit, current)
            val label = "round $round\nbase $base\nedit $edit\ncurrent $current"
            merged!!
            val isTyped = edit.content != base.content
            val isTheirs = current.content != base.content
            assertEquals(if (isTyped) edit.content else current.content, merged.content, label)
            assertEquals(isTyped && isTheirs && edit.content != current.content, copy != null, label)
            fun <T> check(field: (Snippet) -> T) =
                assertEquals(if (field(edit) != field(base)) field(edit) else field(current), field(merged), label)
            check { it.name }
            check { it.keyword }
            check { it.isEnabled }
            check { it.isPinned }
            if (!LocalMerge.payloadEquals(edit, current)) {
                assertEquals(FieldMerge.mergeTags(base.tags, edit.tags, current.tags, true), merged.tags, label)
            }
            assertEquals(Pair(merged, copy), LocalMerge.mergeEdit(base, edit, current), "the same answer again")
            if (copy != null) {
                copies += 1
                assertEquals(listOf(current.content, "", false, false), listOf(copy.content, copy.keyword, copy.isEnabled, copy.isPinned), label)
                assertNotEquals(base.id, copy.id)
                assertTrue("conflict" in copy.tags)
            }
        }
        assertTrue(copies > 1_000, "$copies")
    }

    /** Two phones with different unsaved typing over the same incoming version keep one copy of it, not two. */
    @Test fun twoDevicesKeepTheSameVersionUnderOneId() {
        val base = plain(1, content = "seen")
        val theirs = base.copy(content = "theirs", updatedAt = 900_000_000.123)
        val first = LocalMerge.mergeEdit(base, base.copy(content = "phone"), theirs).second!!
        val second = LocalMerge.mergeEdit(base, base.copy(content = "tablet", name = "Renamed"), theirs).second!!
        assertEquals(first, second)
        val others = listOf(
            LocalMerge.mergeEdit(base, base.copy(content = "phone"), theirs.copy(content = "theirs 2")).second!!,
            LocalMerge.mergeEdit(base, base.copy(content = "phone"), theirs.copy(updatedAt = theirs.updatedAt + 0.01)).second!!,
            LocalMerge.mergeEdit(plain(2, content = "seen"), plain(2, content = "phone"), theirs.copy(id = plain(2).id)).second!!,
        )
        assertEquals(4, (others + first).map { it.id }.toSet().size)
    }

    /** The same for a secure body: both devices have the vault and its key. */
    @Test fun twoDevicesKeepTheSameSecureVersionUnderOneId() = vaultTest("ids-1") { phone ->
        val id = phone.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(phone.store.record(id)!!.contentHash, phone.store.record(id)!!.shell)
        phone.now += 5.4321
        phone.store.setContent("theirs", id)
        val tablet = Components("ids-2", keys = phone.keys)
        try {
            Files.write(tablet.scratch.vault.toPath(), Files.readAllBytes(phone.scratch.vault.toPath()))
            tablet.store.reload()
            tablet.session.unlock(tablet.reveal).fill(0)
            tablet.now += 60
            fun Components.copyAfter(text: String): VaultRecord {
                store.setContent(text, id, base)
                return store.document!!.records.single { it.id != id }
            }
            val (first, second) = phone.copyAfter("phone") to tablet.copyAfter("tablet")
            assertEquals(listOf(first.id, first.name, first.contentHash, first.updatedAt), listOf(second.id, second.name, second.contentHash, second.updatedAt))
            assertEquals("theirs", tablet.store.content(second.id))
        } finally {
            tablet.destroy()
        }
    }

    // Undo

    @Test fun undoOfAnEditThatMadeACopyLeavesTheOtherDevicesVersion() = storeTest("undo-copy", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val base = store.ordinary.first()
        val theirs = base.copy(content = "theirs", updatedAt = 900_000_000.0)
        store.applyRemote(f) { all -> all.map { if (it.id == base.id) theirs else it } }
        val before = store.ordinary
        val delegate = RecordingDelegate(store)
        store.syncDelegate = delegate
        store.update(base.id, SnippetChanges(content = "typed"), base).value()
        val after = store.ordinary
        assertTrue(store.undo().value())
        assertEquals(before, store.ordinary, "one step: the copy goes with the typing")
        assertEquals(setOf(after.single { it.content == "theirs" }.id), delegate.deleted.toSet())
        assertTrue(store.redo().value())
        assertEquals(after, store.ordinary)
    }

    @Test fun undoOfAnEditThatBroughtASnippetBackDeletesItAgain() = storeTest("undo-back", StoreFixture.PATIENT) { f ->
        f.seed(plain(1), plain(2))
        val store = f.opened()
        val base = store.ordinary.first()
        store.applyRemote(f) { all -> all.filter { it.id != base.id } }
        val delegate = RecordingDelegate(store)
        store.syncDelegate = delegate
        store.update(base.id, SnippetChanges(content = "typed"), base).value()
        assertEquals(setOf(base.id), delegate.restored.toSet())
        assertTrue(store.undo().value())
        assertNull(store.snippet(base.id))
        assertEquals(setOf(base.id), delegate.deleted.toSet(), "sync hears that the user deleted it")
        assertTrue(store.redo().value())
        assertEquals("typed", store.snippet(base.id)?.content)
    }

    /** The editor offers a refused edit again every two seconds. */
    @Ignore("Open: LibraryStore.update adds the copy before the vault accepts the rest, under a new id each time")
    @Test fun aRefusedEditOfASecuredSnippetLeavesOneCopyHoweverOftenItIsOffered() = appTest("refused-copies") { app ->
        val (id, base) = app.secured("seen")
        app.c.io.beforeWrite = { file, _ -> if (file.name == "vault.json") throw IOException("full") }
        repeat(5) {
            assertIs<StoreFailure.VaultRefused>(app.store.update(id, SnippetChanges(name = "Renamed", content = "typed"), base).reason())
        }
        assertTrue(app.store.ordinary.size <= 1, "${app.store.ordinary.size} copies")
    }

    // The vault

    /** The save waits for the lock that the sync round holds while it takes the record away. */
    @Ignore("Open: setContent looks for the record before it has the lock and refuses when it is gone after")
    @Test fun aBodyWhoseRecordGoesAwayWhileTheSaveWaitsIsKept() = vaultTest("gone-while-waiting") { c ->
        val id = c.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(c.store.record(id)!!.contentHash, c.store.record(id)!!.shell)
        // What the round has written before it tells the store.
        c.scratch.vaultFile().write(c.store.document!!.copy(records = emptyList()))
        c.store.setContent("typed", id, base)
        assertEquals("typed", c.store.content(id))
    }

    @Ignore("Open: a newer body that does not open makes setContent refuse the typing")
    @Test fun typingOverABodyThatDoesNotOpenIsKept() = vaultTest("damaged-loser") { c ->
        val id = c.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val other = c.store.addSecure("Other", "other", "other".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(c.store.record(id)!!.contentHash, c.store.record(id)!!.shell)
        // Sealed for another record: it opens on no device.
        val foreign = c.store.record(other)!!
        val damaged = c.store.document!!.let { all ->
            all.copy(records = all.records.map { if (it.id == id) it.copy(sealed = foreign.sealed, contentHash = foreign.contentHash) else it })
        }
        c.scratch.vaultFile().write(damaged)
        c.store.reload()
        c.session.unlock(c.reveal).fill(0)
        c.store.setContent("typed", id, base)
        assertTrue(c.store.document!!.records.any { runCatching { c.store.content(it.id) }.getOrNull() == "typed" })
    }

    // The same version again, and what others have to hear

    @Test fun theSameVersionIsKeptOnce() = storeTest("copy-once", StoreFixture.PATIENT) { f ->
        f.seed(plain(1))
        val store = f.opened()
        val base = store.ordinary.first()
        repeat(2) { round ->
            store.applyRemote(f) { all -> all.map { if (it.id == base.id) base.copy(content = "theirs", updatedAt = 900_000_000.0) else it } }
            store.update(base.id, SnippetChanges(content = "typed $round"), base).value()
            assertEquals(listOf("typed $round", "theirs"), store.ordinary.map { it.content })
        }
    }

    @Test fun theSameSecureVersionIsKeptOnce() = vaultTest("secure-copy-once") { c ->
        val id = c.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(c.store.record(id)!!.contentHash, c.store.record(id)!!.shell)
        repeat(2) { round ->
            c.store.setContent("theirs", id)
            c.store.setContent("typed $round", id, base)
            assertEquals(listOf("typed $round", "theirs"), c.store.document!!.records.map { c.store.content(it.id) })
        }
    }

    @Test fun undoTakesTheCopyBesideASecuredSnippetAway() = appTest("undo-secured") { app ->
        val (id, base) = app.secured("seen")
        app.store.update(id, SnippetChanges(content = "typed"), base).value()
        assertEquals("typed", app.store.ordinary.single().content)
        assertTrue(app.store.undo().value())
        assertTrue(app.store.ordinary.isEmpty())
        assertEquals("seen", app.c.store.content(id))
        assertEquals(false, app.store.undo().value() && app.store.ordinary.any { it.id == id }, "never the secured one in the clear")
    }

    @Test fun aBodyThatComesBackIsAnnounced() = vaultTest("back-announced") { c ->
        val id = c.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(c.store.record(id)!!.contentHash, c.store.record(id)!!.shell)
        c.store.delete(id)
        val told = c.store.revision.value
        c.store.setContent("typed", id, base)
        assertTrue(c.store.revision.value > told)
        assertEquals(listOf(id), c.store.secureShellsForDisplay().map { it.id })
    }

    /** As `aBodySealedForOneVaultNeverLandsInAVaultThatReplacedIt`, for typing with a base. */
    @Test fun typingSealedForOneVaultNeverLandsInAnother() = vaultTest("base-replaced") { c ->
        val id = c.store.addSecure("Token", "tok", "seen".toByteArray(), emptyList(), true, false)
        val base = SecureSnippetStore.BodyBase(c.store.record(id)!!.contentHash, c.store.record(id)!!.shell)
        // The body is the one that was seen, so nothing but the vault itself says no.
        val rival = RealVault("k-rival-vault", id to "seen")
        c.scratch.vaultFile().write(rival.document.copy(records = rival.document.records.map { it.copy(contentHash = base.contentHash) }))
        val before = c.vaultText()
        assertFailsWith<SecureSnippetStore.Failure.SetupChanged> { c.store.setContent("typed", id, base) }
        assertEquals(before, c.vaultText())
    }
}
