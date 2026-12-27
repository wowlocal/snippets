package com.khm.snippets.core.store

import com.khm.snippets.core.backup.BackupImportFailure
import com.khm.snippets.core.backup.EncryptedBackup
import com.khm.snippets.core.backup.EncryptedBackupService
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.vault.Components
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.util.UUID
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue

/**
 * The store over a real vault: secure rows, moves between the two files, and encrypted
 * backups. Ports the store half of `SecureRemediationTests.swift` and
 * `SnippetDisplayOrderTests.swift`.
 */
class StoreVaultTest {

    /** @param isTold whether the store hears of changes made in the vault itself. */
    private class App(val c: Components, private val isTold: Boolean = true) {
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val io = ProcessIo()
        val clock = TestClock()
        val store = LibraryStore(c.scratch.locations, scope, io = io, timing = StoreFixture.PATIENT, now = clock::next)
        val vault: SecureSnippetStore get() = c.store
        val backups = EncryptedBackupService(c.store, store, EmptyCoroutineContext, EmptyCoroutineContext)

        suspend fun open(): App = also {
            val rows = VaultRows(c.store)
            store.load { if (isTold) rows else object : SecureRows by rows { override val revision = MutableStateFlow(0L) } }
        }

        suspend fun unlock() = c.session.unlock(c.reveal).fill(0)
        suspend fun promote(id: UUID) = store.changeOnDisk(ChangeOrigin.LOCAL) { vault.promote(id, notifyChange = false) }
        suspend fun demote(id: UUID) = store.changeOnDisk(ChangeOrigin.LOCAL) { vault.demote(id, notifyChange = false) }

        val rows get() = store.state.value.secureShells

        fun close() = scope.cancel()
    }

    private fun appTest(label: String, block: suspend (App) -> Unit) {
        val c = Components(label)
        c.createVault()
        val app = App(c)
        try {
            runBlocking { withTimeout(60_000) { block(app.open()) } }
        } finally {
            app.close()
            c.destroy()
        }
    }

    private suspend fun App.secureSnippet(name: String, keyword: String, body: String): UUID {
        val id = store.create(name = name, content = body).value()
        store.update(id, SnippetChanges(keyword = keyword)).value()
        unlock()
        promote(id).value()
        return id
    }

    // Secure rows

    @Test fun secureMetadataChangesThroughTheStoreAndIsVisibleAtOnce() = appTest("rows") { app ->
        val id = app.secureSnippet("Token", "token", "secret body")
        app.c.session.lock()
        val delegate = RecordingDelegate(app.store)
        app.store.syncDelegate = delegate
        val body = app.vault.record(id)?.sealed

        app.store.update(id, SnippetChanges(name = "Renamed", keyword = "\\new token", tags = listOf("a", "A"))).value()
        val row = app.rows.single()
        assertEquals(listOf("Renamed", "new-token", "a", ""), listOf(row.name, row.keyword, row.tags.single(), row.content))
        app.store.setPinned(id, true).value()
        app.store.setEnabled(id, false).value()
        app.store.toggleTag(id, "A").value()
        app.store.toggleTag(id, "b").value()
        assertEquals(listOf(true, false, listOf("b")), app.rows.single().let { listOf(it.isPinned, it.isEnabled, it.tags) })
        assertEquals(body, app.vault.record(id)?.sealed)
        assertEquals(List(5) { "changed:LOCAL" }, delegate.events.toList())

        val before = app.store.state.value
        app.store.update(id, SnippetChanges(name = "Renamed")).value()
        assertSame(before, app.store.state.value)
        assertEquals(StoreFailure.NotAvailableForSecure, app.store.update(id, SnippetChanges(name = "x", content = "body")).reason())
        assertEquals("Renamed", app.rows.single().name)

        val deletion = app.store.delete(id).value()
        assertTrue(deletion.wasSecure)
        assertNull(deletion.undo)
        assertEquals("Renamed", deletion.name)
        assertTrue(app.rows.isEmpty())
        assertEquals(setOf(id), delegate.deleted.toSet())
        assertNull(app.c.vaultOnDisk()?.record(id))
    }

    @Test fun aRefusedVaultChangeIsReportedAndChangesNothing() = appTest("rows-refused") { app ->
        val id = app.secureSnippet("Token", "token", "secret body")
        app.c.io.beforeWrite = { file, _ -> if (file.name == "vault.json") throw IOException("full") }
        assertIs<StoreFailure.VaultRefused>(app.store.update(id, SnippetChanges(name = "x")).reason())
        assertIs<StoreFailure.VaultRefused>(app.store.delete(id).reason())
        assertEquals("Token", app.rows.single().name)
    }

    /** A body saved by the editor goes through the vault store, not through this one. */
    @Test fun aChangeMadeInTheVaultItselfIsFollowed() = appTest("follow") { app ->
        val id = app.secureSnippet("Token", "token", "secret body")
        val delegate = RecordingDelegate()
        app.store.syncDelegate = delegate
        val before = app.store.state.value.revision
        app.c.now += 10
        app.vault.setContent("new secret", id)
        eventually("the row shows the new date") { app.store.state.value.revision > before }
        eventually("sync hears of it") { delegate.events.isNotEmpty() }
        assertEquals(listOf("changed:LOCAL"), delegate.events.toList())
        assertEquals("", app.rows.single().content)
    }

    // Moves

    /** `testPromoteAndDemoteReloadBothStoresWithoutPlaintextResurrection` */
    @Test fun aMoveCarriesTheNewestEditAndLeavesNoPlaintext() = appTest("move") { app ->
        val id = app.store.create(name = "Transition Test", content = "stale body").value()
        app.store.saved()
        app.store.update(id, SnippetChanges(keyword = "transition-test", content = "LATEST-PENDING-PLAINTEXT")).value()
        assertTrue(app.store.hasUnsavedChanges)
        app.unlock()
        app.promote(id).value()

        assertNull(app.store.snippet(id))
        assertEquals(id, app.rows.single().id)
        assertFalse("LATEST-PENDING-PLAINTEXT" in app.c.libraryText() || id.toString().uppercase() in app.c.libraryText())
        assertTrue(app.store.exportableSnippets().value().isEmpty())
        app.unlock()
        assertEquals("LATEST-PENDING-PLAINTEXT", app.vault.content(id))
        app.vault.setContent("LATEST-SECURE-EDIT", id)
        app.demote(id).value()
        assertEquals("LATEST-SECURE-EDIT", app.store.snippet(id)?.content)
        assertTrue(app.rows.isEmpty())
    }

    /** `testCoordinatedMovesPublishOnceOnlyAfterBothCachesAgreeOnOwnership` */
    @Test fun aMoveIsPublishedOnceWithBothHalves() = appTest("move-once") { app ->
        val id = app.store.create(name = "Atomic transition", content = "body").value()
        app.store.saved()
        val delegate = RecordingDelegate(app.store)
        app.store.syncDelegate = delegate
        app.unlock()
        val before = app.store.state.value.revision
        app.promote(id).value()
        assertEquals(before + 1, app.store.state.value.revision)
        app.demote(id).value()
        assertEquals(before + 2, app.store.state.value.revision)
        assertEquals(listOf("changed:LOCAL", "changed:LOCAL"), delegate.events.toList(), "a move is no deletion")
        assertEquals(listOf(0 to 1, 1 to 0), delegate.seen.map { it.ordinary.size to it.secureShells.size })
    }

    @Test fun aRefusedMoveThrowsAndTheStoreGoesOn() = appTest("move-refused") { app ->
        val id = app.store.create(name = "x", content = "body").value()
        assertFailsWith<Exception> { app.promote(id) }
        assertEquals("body", app.store.snippet(id)?.content)
        app.store.setPinned(id, true).value()
        app.store.saved()
        assertTrue(app.c.library().single().isPinned)
    }

    /**
     * Not in Swift: there an undo of an edit from before the move puts the plaintext back
     * beside the secure record.
     */
    @Test fun undoNeverBringsBackThePlaintextOfASecuredSnippet() = appTest("move-undo") { app ->
        val id = app.store.create(name = "Secret to be", content = "first").value()
        val other = app.store.create(name = "Other").value()
        app.store.update(id, SnippetChanges(content = "second")).value()
        app.store.setPinned(other, true).value()
        val token = assertNotNull(app.store.delete(id).value().undo)
        app.store.undo().value()
        app.unlock()
        app.promote(id).value()

        while (app.store.undo().value()) assertNull(app.store.snippet(id))
        while (app.store.redo().value()) assertNull(app.store.snippet(id))
        assertEquals(StoreFailure.UndoUnavailable, app.store.restore(token).reason())
        app.store.saved()
        assertFalse(id.toString().uppercase() in app.c.libraryText())
        assertEquals(id, app.rows.single().id)
    }

    /** A crash between the two files of a move: the next launch finishes it before it reads the library. */
    @Test fun anInterruptedMoveIsFinishedBeforeTheLibraryIsShown() = appTest("move-crash") { app ->
        val id = app.store.create(name = "Interrupted", content = "body").value()
        app.store.saved()
        app.unlock()
        var writes = 0
        app.c.io.beforeWrite = { file, _ -> if (file.name == "snippets.json" && ++writes == 2) throw IOException("killed") }
        assertFailsWith<SecureSnippetStore.Failure.Transaction> { app.promote(id) }
        assertEquals(1, app.c.library().size, "the record is in both files")

        val restarted = App(app.c.restarted())
        try {
            restarted.open()
            assertTrue(restarted.store.ordinary.isEmpty())
            assertEquals(id, restarted.rows.single().id)
            assertTrue(restarted.c.library().isEmpty())
        } finally {
            restarted.close()
        }
    }

    // Encrypted backups

    /** `testImportingTheSameEncryptedBackupTwiceDoesNotCreateDuplicates` */
    @Test fun theSameBackupTwiceAddsNothing() = appTest("backup-twice") { app ->
        val snippet = plain(1, keyword = "encrypted-once")
        val password = "correct horse battery staple".toCharArray()
        val data = EncryptedBackup.seal(listOf(snippet), null, null, password, 1)
        repeat(2) { assertEquals(1, app.backups.importEncryptedBackup(data, password).ordinaryCount) }
        assertEquals(listOf(snippet), app.store.ordinary)
    }

    @Test fun aBackupHoldsTheLastEditOrIsRefused() = appTest("backup-pending") { app ->
        val id = app.store.create(name = "x", content = "old").value()
        app.store.saved()
        app.store.update(id, SnippetChanges(content = "just typed")).value()
        val password = "test passphrase".toCharArray()
        app.io.beforeWrite = { if (it.name == "snippets.json") throw IOException("full") }
        assertFailsWith<SecureSnippetStore.Failure.Transaction> { app.backups.makeEncryptedBackup(password, 1) }
        app.io.beforeWrite = {}
        val export = app.backups.makeEncryptedBackup(password, 1)
        app.store.update(id, SnippetChanges(content = "ruined")).value()
        app.backups.importEncryptedBackup(export.data, password)
        assertEquals("just typed", app.store.ordinary.single().content)
        assertTrue(app.store.undo().value())
        assertEquals("just typed", app.store.ordinary.single().content, "undo restates the user's edits only")
    }

    /** `testEncryptedBackupExportStaysBlockedButExplicitImportRecoversQuarantine` */
    @Test fun aBackupRecoversAQuarantinedLibrary() = appTest("backup-recovery") { app ->
        val password = "test passphrase".toCharArray()
        val ordinary = app.store.create(name = "Recovery candidate", content = "ordinary backup body").value()
        val secure = app.secureSnippet("Secure recovery", "secure-recovery", "secure backup body")
        val backup = app.backups.makeEncryptedBackup(password, 1)
        assertEquals(2, backup.totalCount)
        Files.write(app.c.scratch.library.toPath(), "unreadable ordinary library".toByteArray())

        val recovered = App(app.c.restarted())
        try {
            recovered.open()
            assertTrue(recovered.store.isLibraryQuarantined)
            assertFailsWith<BackupImportFailure.LibraryRecoveryRequired> { recovered.backups.makeEncryptedBackup(password, 1) }
            recovered.backups.prepareImport(backup.data, password).use { prepared ->
                assertFailsWith<BackupImportFailure.LibraryRecoveryRequired> { recovered.backups.importPrepared(prepared) }
                recovered.backups.importPrepared(prepared, authoritativeRecovery = true)
            }
            assertEquals("ordinary backup body", recovered.store.snippet(ordinary)?.content)
            assertEquals(secure, recovered.rows.single().id)
            assertTrue(recovered.store.isLibraryQuarantined, "Check Again owns the end of the quarantine")
            assertTrue(LibraryQuarantineMarker(app.c.scratch.locations).exists())
        } finally {
            recovered.close()
        }
    }

    @Test fun aBackupWithSecureSnippetsShowsThemWithoutBeingTold() = appTest("backup-follow") { app ->
        val id = app.secureSnippet("Token", "token", "secret body")
        val password = "test passphrase".toCharArray()
        val backup = app.backups.makeEncryptedBackup(password, 1)
        app.store.delete(id).value()
        assertTrue(app.rows.isEmpty())
        app.backups.importEncryptedBackup(backup.data, password)
        eventually("the restored row is shown") { app.rows.singleOrNull()?.id == id }
    }

    /** Both kinds arrive in one step: never the ordinary ones first and the secure ones a moment later. */
    @Test fun aRestoredBackupIsCompleteWhenTheRestoreReturns() = appTest("backup-at-once") { app ->
        val secure = app.secureSnippet("Token", "token", "secret body")
        val ordinary = app.store.create(name = "Plain", content = "body").value()
        val password = "test passphrase".toCharArray()
        val backup = app.backups.makeEncryptedBackup(password, 1)
        app.store.delete(secure).value()
        app.store.delete(ordinary).value()
        app.store.flush().value()

        val restarted = App(app.c.restarted(), isTold = false)
        try {
            restarted.open()
            assertTrue(restarted.rows.isEmpty())
            val told = restarted.vault.revision.value
            restarted.backups.importEncryptedBackup(backup.data, password)
            assertEquals(ordinary, restarted.store.state.value.ordinary.single().id)
            assertEquals(secure, restarted.rows.singleOrNull()?.id)
            assertTrue(restarted.vault.revision.value > told, "others who follow the vault are told")
        } finally {
            restarted.close()
        }
    }

    /** Typed into the open editor while another device made the snippet secure. */
    @Test fun typingForASnippetThatWentIntoTheVaultIsKeptAsACopy() = appTest("typed-secure") { app ->
        val id = app.store.create(name = "Mail", content = "seen").value()
        val base = app.store.snippet(id)!!
        app.unlock()
        app.promote(id).value()
        app.store.update(id, SnippetChanges(name = "Renamed", content = "typed"), base).value()
        assertEquals("Renamed", app.rows.single().name)
        assertEquals("seen", app.vault.content(id))
        val copy = app.store.ordinary.single()
        assertEquals(listOf("typed", "", false, listOf("conflict")), listOf(copy.content, copy.keyword, copy.isEnabled, copy.tags))

        app.store.update(id, SnippetChanges(name = "Again"), base).value()
        assertEquals(1, app.store.ordinary.size, "without a body there is nothing to keep")
    }
}
