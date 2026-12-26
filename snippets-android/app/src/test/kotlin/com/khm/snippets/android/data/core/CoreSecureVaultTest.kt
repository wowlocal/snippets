package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.BackupError
import com.khm.snippets.android.data.BackupResult
import com.khm.snippets.android.data.BodyPurpose
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultDetails
import com.khm.snippets.android.data.VaultError
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultOwner
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.data.VaultState
import com.khm.snippets.android.data.VaultUnavailableCause
import com.khm.snippets.android.platform.AuthReason
import com.khm.snippets.android.platform.AuthResult
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.realLibraryTest
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.merge.LocalMerge
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.vault.VaultAuthenticationReason
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.UUID
import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.Outcome

/** [CoreSecureVault] and [CoreLibraryBackup] over the real vault, real files and real cryptography. */
class CoreSecureVaultTest {
    private suspend fun RealLibrary.setUp(): String {
        val pending = vault.prepareVaultSetup().value()!!
        vault.commitVaultSetup(pending).value()
        return pending.symbols
    }

    private suspend fun RealLibrary.secureSnippet(body: String = "s3cret"): UUID {
        if (vault.state.value == VaultState.NoVault) setUp()
        val id = library.create(NewSnippet(name = "Token", content = body)).value()
        vault.makeSecure(id).value()
        return id
    }

    private fun RealLibrary.diskText() = root.walk().filter { it.isFile }.joinToString("\n") { it.readText(Charsets.ISO_8859_1) }

    @Test
    fun aSnippetGoesIntoTheVaultAndComesBack() = realLibraryTest { h ->
        assertEquals(VaultState.NoVault, h.vault.state.value)
        val id = h.secureSnippet("the hidden body")
        assertTrue(h.vault.state.value is VaultState.Unlocked)
        val entry = h.library.snapshot.value.entry(id)!!
        assertTrue(entry.isSecure)
        assertEquals("", entry.snippet.content)
        assertFalse("the body is on disk", "the hidden body" in h.diskText())
        // The session is open: no second prompt.
        assertEquals("the hidden body", h.vault.reveal(id).value())
        assertEquals(listOf<AuthReason>(AuthReason.MakeSecure), h.owner.requests)
        h.vault.updateBody(id, "edited").value()
        h.vault.lock(VaultLockCause.Manual)
        assertEquals(VaultState.Locked(VaultDetails(), VaultLockCause.Manual), h.vault.state.value)
        assertEquals(VaultError.Locked, (h.vault.updateBody(id, "late") as VaultResult.Failure).error)

        val next = h.relaunch()
        assertEquals(VaultState.Locked(VaultDetails(), null), next.vault.state.value)
        next.vault.makeOrdinary(id).value()
        assertEquals("edited", next.library.snapshot.value.entry(id)!!.snippet.content)
        assertFalse(next.library.snapshot.value.entry(id)!!.isSecure)
        assertTrue(next.vault.state.value is VaultState.Locked)
    }

    @Test
    fun undoNeverBringsBackThePlaintextOfASecuredSnippet() = realLibraryTest { h ->
        h.setUp()
        val id = h.library.create(NewSnippet(name = "Token", content = "typed")).value()
        h.library.update(id, SnippetEdit(content = "typed and edited")).value()
        h.vault.makeSecure(id).value()
        while ((h.store.undo() as StoreResult.Success).value) assertTrue(h.store.state.value.ordinary.none { it.id == id })
        while ((h.store.redo() as StoreResult.Success).value) assertTrue(h.store.state.value.ordinary.none { it.id == id })
        h.library.flush()
        assertFalse("typed" in h.locations.snippetsFile.readText())
        assertEquals("typed and edited", h.vault.reveal(id).value())
    }

    @Test
    fun aDeletionTokenOfASnippetThatBecameSecureIsSpent() = realLibraryTest { h ->
        h.setUp()
        val id = h.library.create(NewSnippet(name = "Token", content = "plain")).value()
        val first = h.library.delete(id).value().undo!!
        h.store.undo()
        h.library.show()
        h.vault.makeSecure(id).value()
        assertEquals(LibraryError.UndoUnavailable, (h.library.restore(first) as com.khm.snippets.android.data.Outcome.Failure).error)
        assertTrue(h.library.snapshot.value.entry(id)!!.isSecure)
    }

    @Test
    fun aOneUseBodyAsksEveryTimeAndLeavesTheVaultLocked() = realLibraryTest { h ->
        val id = h.secureSnippet()
        val seen = ArrayList<VaultState>()
        repeat(2) {
            assertEquals(6, h.vault.withBodyOnce(id, BodyPurpose.Copy) { body -> seen += h.vault.state.value; body.length }.value())
        }
        assertEquals(listOf<AuthReason>(AuthReason.MakeSecure, AuthReason.CopySnippet("Token"), AuthReason.CopySnippet("Token")), h.owner.requests)
        assertTrue(seen.all { it is VaultState.Locked })
        assertEquals(VaultLockCause.OneUseAuthentication, (h.vault.state.value as VaultState.Locked).lastLock)
        h.owner.answer = AuthResult.Cancelled
        assertEquals(VaultResult.Cancelled, h.vault.withBodyOnce(id, BodyPurpose.Insert) { error("not approved") })
        h.owner.answer = AuthResult.Blocked("Too many attempts.")
        assertEquals(VaultResult.Failure(VaultError.AuthenticationBlocked("Too many attempts.")), h.vault.reveal(id))
        h.owner.answer = AuthResult.NotApproved
        assertEquals(VaultResult.Failure(VaultError.AuthenticationNotApproved), h.vault.makeOrdinary(id))
        assertTrue(h.library.snapshot.value.entry(id)!!.isSecure)
    }

    @Test
    fun everyLockSavesWhatTheEditorStillHolds() = realLibraryTest { h ->
        val id = h.secureSnippet()
        var typed = 0
        h.vault.addPreLockHook {
            assertTrue(Thread.currentThread().name.startsWith("test-main"))
            typed += 1
            h.vault.updateBody(id, "typed $typed").value()
        }
        h.vault.lock(VaultLockCause.LeftApp)
        assertEquals(VaultLockCause.LeftApp, (h.vault.state.value as VaultState.Locked).lastLock)
        assertEquals("typed 1", h.vault.reveal(id).value())
        // A copy ends the session: the edit is in what is copied.
        assertEquals("typed 2", h.vault.withBodyOnce(id, BodyPurpose.Copy) { it }.value())
        assertEquals("typed 2", h.vault.reveal(id).value())
        // A save that has started is not overtaken by the lock.
        repeat(20) { n ->
            h.vault.reveal(id).value()
            val save = async { h.vault.updateBody(id, "racing $n") }
            kotlinx.coroutines.yield()
            h.vault.lock()
            save.await().value()
        }
    }

    /** The snippet became secure after the user had begun to type in it. */
    @Test
    fun textForASecuredSnippetGoesIntoTheVaultWhileThatIsOpen() = realLibraryTest { h ->
        h.setUp()
        val id = h.library.create(NewSnippet(name = "Mail", content = "seen")).value()
        val base = h.library.snapshot.value.entry(id)!!.snippet
        h.vault.makeSecure(id).value()
        h.library.update(id, SnippetEdit(name = "Renamed", content = "typed while open"), base).value()
        h.library.flush().value()
        assertFalse("nothing in the clear", "typed while open" in h.diskText())
        val copy = h.library.snapshot.value.entries.single { it.id != id }
        assertTrue(copy.isSecure)
        assertEquals("typed while open", h.vault.reveal(copy.id).value())
        assertEquals("Renamed", h.library.snapshot.value.entry(id)!!.snippet.name)

        // A copy to the clipboard opens the vault for itself alone.
        h.vault.withBodyOnce(id, BodyPurpose.Copy) { h.library.update(id, SnippetEdit(content = "typed meanwhile"), base).value() }.value()
        h.library.update(id, SnippetEdit(content = "typed while locked"), base).value()
        for (text in listOf("typed meanwhile", "typed while locked")) {
            assertEquals(false, h.library.snapshot.value.entry(LocalMerge.typedCopyId(id, text))?.isSecure)
        }
    }

    /** A copy or a backup opens the session for itself: text that comes then must not go through it, nor end it. */
    @Test
    fun aSessionOpenForOneOperationTakesNoTypedText() = realLibraryTest { h ->
        val id = h.secureSnippet()
        val typed = h.library.snapshot.value.entry(id)!!.snippet.copy(content = "typed meanwhile")
        val isKept = h.vault.withOwnerOnce {
            h.vault.session.withOneUseAuthentication(VaultAuthenticationReason.Copy("Token")) {
                assertTrue(h.vault.session.isUnlocked)
                h.vault.keepIfOpen(id, typed)
            }
        }
        assertFalse(isKept)
        assertEquals(listOf(id), h.library.snapshot.value.entries.map { it.id })
        h.vault.unlock("Token").value()
        assertTrue(h.vault.keepIfOpen(id, typed))
    }

    /** What the vault refused while it was open is offered again by its last lock, through the library. */
    @Test
    fun theLockWaitsForTextThatGoesThroughTheLibrary() = realLibraryTest { h ->
        h.setUp()
        val id = h.library.create(NewSnippet(name = "Mail", content = "seen")).value()
        val base = h.library.snapshot.value.entry(id)!!.snippet
        h.vault.makeSecure(id).value()
        h.vault.addPreLockHook { h.library.update(id, SnippetEdit(content = "typed"), base).value() }
        h.vault.lock(VaultLockCause.LeftApp)
        assertTrue(h.vault.state.value is VaultState.Locked)
        assertFalse("nothing in the clear", "typed" in h.library.exportableSnippets().value().map { it.content })
        assertEquals(2, h.library.snapshot.value.entries.count { it.isSecure })
    }

    @Test
    fun unsavedTextOpensTheVaultWithoutItsEntry() = realLibraryTest { h ->
        val id = h.secureSnippet()
        val base = BodyBase(h.vault.bodyVersion(id)!!, h.library.snapshot.value.entry(id)!!.snippet)
        h.library.delete(id).value()
        h.vault.lock()
        h.owner.answer = AuthResult.Cancelled
        assertEquals(VaultResult.Cancelled, h.vault.unlock("Token"))
        h.owner.answer = AuthResult.Success
        h.vault.unlock("Token").value()
        assertEquals(AuthReason.RevealSnippet("Token"), h.owner.requests.last())
        h.vault.updateBody(id, "typed", base).value()
        assertEquals("typed", h.vault.reveal(id).value())
    }

    @Test
    fun theSessionEndsAfterFiveIdleMinutesAndSaysWhy() = realLibraryTest { h ->
        val id = h.secureSnippet()
        h.vault.reveal(id).value()
        val deadline = (h.vault.state.value as VaultState.Unlocked).deadlineMillis
        h.now.set(deadline)
        // Whoever asks first after the deadline finds it locked, timer or not.
        assertEquals(VaultError.Locked, (h.vault.updateBody(id, "late") as VaultResult.Failure).error)
        val locked = h.vault.state.first { it is VaultState.Locked } as VaultState.Locked
        assertEquals(VaultLockCause.IdleTimeout, locked.lastLock)
    }

    @Test
    fun leavingWhileThePromptIsUpOpensNothing() = realLibraryTest { h ->
        val id = h.secureSnippet()
        h.vault.lock()
        val prompt = h.owner.holdNext()
        val reveal = async { h.vault.reveal(id) }
        while (h.owner.requests.size < 2) kotlinx.coroutines.delay(5)
        h.vault.lock(VaultLockCause.LeftApp)
        prompt.complete(AuthResult.Success)
        assertEquals(VaultResult.Cancelled, reveal.await())
        assertTrue(h.vault.state.value is VaultState.Locked)
    }

    @Test
    fun aLostKeyComesBackWithTheRecoveryKey() = realLibraryTest { h ->
        val recovery = h.setUp()
        val id = h.secureSnippet()
        h.vault.lock()
        // What removing the screen lock does to a Keystore key.
        h.owner.isDeviceSecure = false
        h.keys.delete(h.secure.document!!.kid)
        h.vault.refresh()
        assertEquals(VaultState.Unavailable(VaultUnavailableCause.NoScreenLock), h.vault.state.value)
        assertEquals(VaultResult.Failure(VaultError.ScreenLockRequired), h.vault.reveal(id))
        assertEquals(VaultResult.Failure(VaultError.ScreenLockRequired), h.vault.restoreKey(recovery))
        h.owner.isDeviceSecure = true
        h.vault.refresh()
        assertEquals(VaultState.KeyMissing(VaultOwner.Device), h.vault.state.value)
        assertEquals(VaultResult.Failure(VaultError.KeyNotOnDevice), h.vault.reveal(id))
        // Metadata needs no key.
        h.library.update(id, SnippetEdit(name = "Renamed")).value()
        assertEquals("Renamed", h.library.snapshot.value.entry(id)!!.displayName)

        assertEquals(VaultError.RecoveryKeyWrongLength(27, 4), (h.vault.restoreKey("ABCD") as VaultResult.Failure).error)
        val other = RecoveryKey.encode(ByteArray(RecoveryKey.BYTE_COUNT) { 7 })
        assertEquals(VaultResult.Failure(VaultError.RecoveryKeyMismatch), h.vault.restoreKey(other))
        h.vault.restoreKey(RecoveryKey.grouped(recovery).lowercase()).value()
        assertEquals("s3cret", h.vault.reveal(id).value())
    }

    @Test
    fun aKeyStoreThatDoesNotAnswerIsNotAMissingKey() = realLibraryTest { h ->
        val id = h.secureSnippet()
        h.vault.lock()
        h.keys.failEveryOperation(com.khm.snippets.core.vault.VaultKeyStoreException.Unavailable("busy"))
        h.vault.refresh()
        assertTrue(h.vault.state.value is VaultState.Locked)
        assertEquals(VaultResult.Failure(VaultError.Unknown), h.vault.reveal(id))
        assertEquals(VaultError.Unknown, (h.vault.prepareVaultSetup().let { if (it is VaultResult.Failure) it.error else VaultError.Unknown }))
        h.keys.failEveryOperation(null)
        assertEquals("s3cret", h.vault.reveal(id).value())
    }

    @Test
    fun aFailedMoveIsPutRightAtOnce() = realLibraryTest { h ->
        h.setUp()
        val id = h.library.create(NewSnippet(name = "Token", content = "body")).value()
        h.library.flush().value()
        // The vault takes the record, `snippets.json` cannot be written.
        h.disk.isFull = true
        assertEquals(VaultResult.Failure(VaultError.WriteFailed), h.vault.makeSecure(id))
        h.disk.isFull = false
        h.library.flush().value()
        val copies = h.library.snapshot.value.entries.filter { it.id == id }
        assertEquals("one copy, wherever it is", 1, copies.size)
        val isOrdinary = h.store.state.value.ordinary.any { it.id == id }
        assertEquals(isOrdinary, !h.secure.isSecure(id))
        h.library.update(id, SnippetEdit(name = "Still editable")).value()
        val next = h.relaunch()
        assertEquals("Still editable", next.library.snapshot.value.entry(id)!!.displayName)
        if (isOrdinary) next.vault.makeSecure(id).value()
        assertEquals("body", next.vault.reveal(id).value())
    }

    @Test
    fun removingTheVaultTakesItsSnippetsAndItsKey() = realLibraryTest { h ->
        val id = h.secureSnippet()
        val kept = h.library.create(NewSnippet(name = "Ordinary")).value()
        h.vault.removeVault().value()
        assertEquals(VaultState.NoVault, h.vault.state.value)
        assertNull(h.library.snapshot.value.entry(id))
        assertEquals(listOf(kept), h.library.snapshot.value.entries.map { it.id })
    }

    @Test
    fun aRestoredBackupWithSecureSnippetsAlwaysAsks() = realLibraryTest { h ->
        val id = h.secureSnippet("in the backup")
        h.library.create(NewSnippet(name = "Ordinary", content = "plain")).value()
        val password = "a good password".toCharArray()
        val file = (h.backup.create(password) as BackupResult.Success).value
        assertEquals(AuthReason.ExportBackup, h.owner.requests.last())

        RealLibrary().open().use { fresh ->
            fun open(data: ByteArray, text: CharArray = password) = kotlinx.coroutines.runBlocking { fresh.backup.open(data, text) }
            assertEquals(BackupResult.Failure(BackupError.WrongPassword), open(file.data, "wrong".toCharArray()))
            assertEquals(BackupResult.Failure(BackupError.NotABackup), open("{}".toByteArray()))
            (open(file.data) as BackupResult.Success).value.use { opened ->
                fresh.owner.isDeviceSecure = false
                assertEquals(BackupResult.Failure(BackupError.Vault(VaultError.ScreenLockRequired)), fresh.backup.restore(opened))
                fresh.owner.isDeviceSecure = true
                fresh.owner.answer = AuthResult.Cancelled
                assertEquals(BackupResult.Cancelled, fresh.backup.restore(opened))
                assertTrue(fresh.library.snapshot.value.entries.isEmpty())
                fresh.owner.answer = AuthResult.Success
                assertTrue(fresh.backup.restore(opened) is BackupResult.Success)
                assertEquals(listOf<AuthReason>(AuthReason.ImportBackup, AuthReason.ImportBackup), fresh.owner.requests)
                assertEquals(2, fresh.library.snapshot.value.entries.size)
                assertTrue(fresh.vault.state.value is VaultState.Locked)
                assertEquals("in the backup", fresh.vault.reveal(id).value())
                // Again, with the key here by now: one prompt, not two.
                val before = fresh.owner.requests.size
                assertTrue(fresh.backup.restore(opened) is BackupResult.Success)
                assertEquals(before + 1, fresh.owner.requests.size)
            }
        }
    }

    @Test
    fun aRivalVaultIsRefused() = realLibraryTest { h ->
        h.secureSnippet()
        val file = (h.backup.create("password one".toCharArray()) as BackupResult.Success).value
        RealLibrary().open().use { other ->
            other.secureSnippet()
            val opened = (other.backup.open(file.data, "password one".toCharArray()) as BackupResult.Success).value
            assertEquals(BackupResult.Failure(BackupError.DifferentVault), other.backup.restore(opened))
        }
    }

    /** Typed here and changed by sync at the same time, over real files and real cryptography. */
    @Test
    fun aBodySyncBroughtIsKeptBesideTheTyping() = realLibraryTest { h ->
        val id = h.secureSnippet("first")
        val base = BodyBase(h.vault.bodyVersion(id)!!, h.library.snapshot.value.entry(id)!!.snippet)
        h.vault.updateBody(id, "from the Mac").value()
        val version = h.vault.updateBody(id, "typed here", base).value()
        assertEquals(version, h.vault.bodyVersion(id))
        // The store follows the vault a moment later.
        val copy = h.library.snapshot.first { it.entries.size == 2 }.entries.single { it.id != id }
        assertTrue(copy.isSecure)
        assertEquals("from the Mac", h.vault.reveal(copy.id).value())
        assertEquals("typed here", h.vault.reveal(id).value())
        assertFalse("from the Mac" in h.diskText() || "typed here" in h.diskText())

        h.vault.updateBody(id, "typed here, more", BodyBase(version, base.shell)).value()
        assertEquals(2, h.library.snapshot.value.entries.size)
    }

    @Test
    fun aSecureEntryIsPinnedLikeAnyOtherAndNeverDuplicated() = realLibraryTest { h ->
        h.setUp()
        val id = h.secureSnippet()
        h.library.setPinned(id, true).value()
        assertTrue(h.library.snapshot.value.entry(id)!!.snippet.isPinned)
        assertTrue(h.library.snapshot.value.entry(id)!!.isSecure)
        assertTrue(h.library.duplicate(id) is Outcome.Failure)
        assertEquals(1, h.library.snapshot.value.entries.size)
        assertEquals("s3cret", h.vault.reveal(id).value())
        assertFalse(h.diskText().contains("s3cret"))
    }
}
