package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.BodyBase
import com.khm.snippets.android.data.LibraryError
import com.khm.snippets.android.data.NewSnippet
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.SnippetEdit
import com.khm.snippets.android.data.VaultLockCause
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.android.testing.realLibraryTest
import com.khm.snippets.android.testing.value
import com.khm.snippets.core.store.ChangeOrigin
import com.khm.snippets.core.store.StoreResult
import com.khm.snippets.core.vault.VaultSession
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Typing for snippets that are secured underneath it, over the real store and vault, while everything else holds their locks. */
class KeepSecurelyReviewTest {
    @Test
    fun typingForSecuredSnippetsNeverWaitsForAnotherLockForEver() = realLibraryTest { h ->
        val pending = h.vault.prepareVaultSetup().value()!!
        h.vault.commitVaultSetup(pending).value()
        val typed = ConcurrentHashMap.newKeySet<String>()
        // A pre-lock hook saves a body, as an editor does.
        val token = h.library.create(NewSnippet(name = "Token", content = "s3cret")).value()
        h.vault.makeSecure(token).value()
        val base = h.library.snapshot.value.entry(token)!!.snippet
        var number = 0
        h.vault.addPreLockHook { h.vault.updateBody(token, "body ${number++}", BodyBase(h.vault.bodyVersion(token)!!, base)) }

        val typing = List(3) { writer ->
            launch(Dispatchers.Default) {
                repeat(ROUNDS) { round ->
                    val text = "typed $writer $round"
                    val id = h.library.create(NewSnippet(name = "Mail", content = "seen $writer $round")).value()
                    val seen = h.library.snapshot.value.entry(id)!!.snippet
                    // Another device's move, as a sync round applies it.
                    while (!h.securedElsewhere(id)) delay(2)
                    while (h.library.update(id, SnippetEdit(name = "Renamed", content = text), seen) !is Outcome.Success) delay(2)
                    typed += text
                }
            }
        }
        val session = launch(Dispatchers.Default) {
            val random = Random(7)
            while (typing.any { it.isActive }) {
                h.vault.unlock("Mail")
                delay(random.nextLong(6))
                h.vault.lock(if (random.nextBoolean()) VaultLockCause.LeftApp else VaultLockCause.Manual)
                delay(random.nextLong(12))
            }
        }
        val onScreen = launch(Dispatchers.Default) {
            while (typing.any { it.isActive }) {
                h.vault.updateBody(token, "direct ${System.nanoTime()}")
                h.store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { h.secure.reload() }
                delay(1)
            }
        }
        (typing + session + onScreen).joinAll()

        h.vault.unlock("Mail").value()
        val secure = h.secure.document!!.records.map { (h.vault.reveal(it.id) as VaultResult.Success).value }
        val ordinary = h.library.snapshot.value.entries.filterNot { it.isSecure }.map { it.snippet.content }
        assertEquals("lost", emptyList<String>(), typed.filter { it !in secure && it !in ordinary })
        assertEquals("twice", (secure + ordinary).size, (secure + ordinary).toSet().size)
        assertTrue("both ways were taken: ${typed.count { it in secure }} secure, ${typed.count { it in ordinary }} ordinary", typed.any { it in secure } && typed.any { it in ordinary })
    }

    /** The disk refuses the vault: the text must not go into the ordinary library instead. */
    @Test
    fun anOpenVaultThatCannotWriteRefusesTheTypingAndPutsNothingInTheClear() = realLibraryTest { h ->
        val pending = h.vault.prepareVaultSetup().value()!!
        h.vault.commitVaultSetup(pending).value()
        h.vault.unlock("Mail").value()
        val id = h.library.create(NewSnippet(name = "Mail", content = "seen")).value()
        val seen = h.library.snapshot.value.entry(id)!!.snippet
        assertTrue(h.securedElsewhere(id))
        val folder = h.locations.vaultFile.parentFile!!
        folder.setWritable(false)
        try {
            assertTrue((h.library.update(id, SnippetEdit(content = "typed"), seen) as Outcome.Failure).error is LibraryError.VaultRefused)
            assertTrue(h.store.state.value.ordinary.isEmpty())
        } finally {
            folder.setWritable(true)
        }
        h.library.update(id, SnippetEdit(content = "typed"), seen).value()
        assertTrue(h.store.state.value.ordinary.isEmpty())
        assertEquals(setOf("seen", "typed"), h.secure.document!!.records.map { h.vault.reveal(it.id).value() }.toSet())
    }

    /** Needs the key, which the lock may take away at any moment. */
    private suspend fun RealLibrary.securedElsewhere(id: UUID): Boolean = try {
        store.changeOnDisk(ChangeOrigin.REMOTE_SYNC) { if (!secure.isSecure(id)) secure.promote(id, notifyChange = false) } is StoreResult.Success
    } catch (_: VaultSession.Failure) {
        false
    }

    private companion object {
        const val ROUNDS = 25
    }
}
