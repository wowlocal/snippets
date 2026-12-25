package com.khm.snippets.core.vault

import com.khm.snippets.core.crypto.KeyWrap
import com.khm.snippets.core.crypto.RecoveryKey
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.icloud.ICloudLinkFile
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultAvailability
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultFailure
import com.khm.snippets.core.vault.SecureSnippetStore.LinkedVaultPlan
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.io.IOException
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Linking a phone to an iCloud library, by what is on the phone already: the table of
 * `docs/spec/05-icloud.md` §7.7. What a crash leaves is in [SecureStoreCrashTest].
 */
class LinkedVaultTest {

    private val reason = VaultAuthenticationReason.Other("Move secure snippets to iCloud")
    private val library = RealVault("k-library")

    /** The recovery key the user wrote down on the Mac. */
    private val recoveryKey = RecoveryKey.generate()

    private fun linked(vault: RealVault = library, withRecovery: Boolean = true) = LinkedVault(
        VaultScope(
            vault.document.kid, vault.document.vaultSalt, vault.document.kdf,
            if (withRecovery) KeyWrap.wrap(vault.key, recoveryKey, KeyWrap.Purpose.RECOVERY, vault.document.kid, vault.keyring.salt()) else null,
        ),
        vault.key,
    )

    /** The body as any other device of the library reads it. */
    private fun reveal(record: VaultRecord): String = String(
        SnippetCrypto.open(record.sealed, SnippetCrypto.RecordContext("k-library", record.id), library.keyring), Charsets.UTF_8,
    )

    private fun withPhone(label: String, block: suspend (Components) -> Unit) = runTest {
        val phone = Components(label)
        try {
            block(phone)
        } finally {
            phone.destroy()
        }
    }

    private suspend fun Components.addSecure(body: String): java.util.UUID {
        if (!store.hasVault) createVault()
        session.unlock(reveal).fill(0)
        return store.addSecure("Name", "kw${store.count}", Utf8.encode(body), emptyList(), isEnabled = true, isPinned = false)
    }

    /** Everything a refused or failed link must leave as it was. */
    private class Before(private val phone: Components) {
        private val vault = phone.scratch.bytes()
        private val keys = phone.keys.inner.storedKeyIds

        fun assertUnchanged(what: String = "") {
            assertContentEquals(vault, phone.scratch.bytes(), what)
            assertEquals(keys, phone.keys.inner.storedKeyIds, what)
        }
    }

    // No vault here

    @Test fun aPhoneWithoutAVaultTakesTheLibrarysKeyFirst() = withPhone("link-none") { c ->
        c.policy.libraryOwnsVault = true
        val order = ArrayList<String>()
        c.keys.onStore = { order.add("key") }
        c.io.afterWrite = { order.add("file:${it.name}") }
        val vault = linked()
        assertEquals(LinkedVaultPlan.ADOPT, c.store.planLinkedVault(vault.scope))
        assertEquals(LibraryVaultAvailability.READY, c.store.adoptLinkedVault(vault))
        assertEquals(listOf("key", "file:vault.json"), order)

        val joined = assertNotNull(c.vaultOnDisk())
        assertEquals(listOf(vault.scope.kid, vault.scope.vaultSalt, vault.scope.wrapRecovery), listOf(joined.kid, joined.vaultSalt, joined.wrapRecovery))
        assertNull(joined.wrapPass)
        assertContentEquals(library.key, c.keys.inner.load(joined.kid))
        // The user's own recovery key opens it, on this phone too.
        c.keys.inner.delete(joined.kid)
        c.store.restoreKey(RecoveryKey.formatted(recoveryKey))
        assertContentEquals(library.key, c.keys.inner.load(joined.kid))

        // Linking again changes nothing and announces nothing.
        val revision = c.store.revision.value
        assertEquals(LinkedVaultPlan.KEEP, c.store.planLinkedVault(vault.scope))
        c.store.adoptLinkedVault(vault)
        assertEquals(revision, c.store.revision.value)
        // And a snippet can be made secure, under the library's scope.
        val id = c.addSecure("BODY")
        assertEquals("BODY", reveal(c.store.record(id)!!))
    }

    @Test fun aVaultWithoutARecoveryKeyGetsNoneFromTheOneTimeCode() = withPhone("link-no-recovery") { c ->
        c.store.adoptLinkedVault(linked(withRecovery = false))
        assertFalse(c.store.hasRecoveryKey)
        // Linked again after the user made one on the Mac.
        c.store.adoptLinkedVault(linked())
        assertTrue(c.store.hasRecoveryKey)
    }

    /** The one-time code opened the file. It must never open the phone's vault afterwards. */
    @Test fun theVaultOfASwiftLinkFileIsAdopted() = withPhone("link-swift") { c ->
        val case = SwiftVectors.cases("I01-icloud-link").first { it.name == "link-with-vault" }
        ICloudLinkFile.open(Utf8.encode(case.string("file")), case.string("code"), SyncAccountIdentity(case.bytes("identityHex"))).use {
            c.store.adoptLinkedVault(it.vault)
        }
        val kid = c.store.document!!.kid
        assertContentEquals(case.bytes("libraryKeyHex"), c.keys.inner.load(kid))
        c.keys.inner.delete(kid)
        assertFailsWith<KeyWrap.Failure.WrongKey> { c.store.restoreKey(case.string("code")) }
        c.store.restoreKey(RecoveryKey.formatted(case.bytes("userRecoveryKeyHex")))
        assertContentEquals(case.bytes("libraryKeyHex"), c.keys.inner.load(kid))
    }

    @Test fun anUnusedVaultIsReplaced() = withPhone("link-unused") { c ->
        c.createVault()
        c.store.adoptLinkedVault(linked())
        assertEquals("k-library", c.vaultOnDisk()!!.kid)
        assertEquals(VaultSession.State.LOCKED, c.session.state.value)
    }

    // The same vault

    @Test fun theSameVaultKeepsItsRecordsAndGetsAKeyItLacks() = withPhone("link-same") { c ->
        c.store.adoptLinkedVault(linked())
        val id = c.addSecure("BODY")
        val before = c.scratch.bytes()
        c.sync.secureHistory = true   // Synced with this very library.
        c.keys.inner.delete("k-library")
        c.store.reload()
        assertEquals(LibraryVaultAvailability.KEY_MISSING, c.store.libraryVaultAvailability)
        assertEquals(LinkedVaultPlan.KEEP, c.store.planLinkedVault(linked().scope))
        assertEquals(LibraryVaultAvailability.READY, c.store.adoptLinkedVault(linked()))
        assertContentEquals(before, c.scratch.bytes())
        c.session.unlock(c.reveal).fill(0)
        assertEquals("BODY", c.store.content(id))

        // A key store that cannot say what it holds is given the key: it is in hand only now.
        c.keys.inner.delete("k-library")
        c.keys.presenceOverride = KeyPresence.UNKNOWN
        c.store.adoptLinkedVault(linked())
        assertContentEquals(library.key, c.keys.inner.load("k-library"))
        // Its own recovery wrap stays.
        val own = c.vaultOnDisk()!!.wrapRecovery
        c.store.adoptLinkedVault(linked())
        assertEquals(own, c.vaultOnDisk()!!.wrapRecovery)
    }

    // Another vault

    @Test fun snippetsNoOtherDeviceKnowsMoveUnderTheLibrarysKeyAfterAsking() = withPhone("link-move") { c ->
        val first = c.addSecure("FIRST")
        val second = c.addSecure("SECOND")
        val oldKid = c.store.document!!.kid
        val metadata = c.store.document!!.records.map { listOf(it.id, it.name, it.keyword, it.createdAt, it.updatedAt, it.hlc) }
        val before = Before(c)
        assertEquals(LinkedVaultPlan.MOVE, c.store.planLinkedVault(linked().scope))
        assertEquals(2, assertFailsWith<LibraryVaultFailure.DifferentVault> { c.store.adoptLinkedVault(linked()) }.secureCount)
        before.assertUnchanged("not without asking")

        c.owner.result = VaultAuthenticationResult.CANCELLED
        assertFailsWith<LibraryVaultFailure.Authentication> { c.store.moveIntoLinkedVault(linked(), reason) }
        before.assertUnchanged("cancelled")

        c.owner.result = VaultAuthenticationResult.SUCCESS
        c.store.moveIntoLinkedVault(linked(), reason)
        val moved = c.vaultOnDisk()!!
        assertEquals("k-library", moved.kid)
        assertEquals(linked().scope.wrapRecovery != null, moved.wrapRecovery != null)
        assertEquals(mapOf(first to "FIRST", second to "SECOND"), moved.records.associate { it.id to reveal(it) })
        assertEquals(metadata, moved.records.map { listOf(it.id, it.name, it.keyword, it.createdAt, it.updatedAt, it.hlc) })
        assertEquals(KeyPresence.ABSENT, c.keys.presence(oldKid))
        // Again, as after an interruption: the library's vault is here now.
        c.store.moveIntoLinkedVault(linked(), reason)
        assertEquals(moved, c.vaultOnDisk())
    }

    @Test fun aVaultOtherDevicesMayUseIsNeverTouched() = withPhone("link-different") { c ->
        c.addSecure("BODY")
        c.sync.secureHistory = true
        val before = Before(c)
        for (attempt in listOf<suspend () -> Unit>(
            { c.store.planLinkedVault(linked().scope) }, { c.store.adoptLinkedVault(linked()) }, { c.store.moveIntoLinkedVault(linked(), reason) },
        )) assertEquals(1, assertFailsWith<LibraryVaultFailure.DifferentVault> { attempt() }.secureCount)
        before.assertUnchanged()

        // The same when its records are gone: tombstones carry its id. And when its key is not here.
        c.store.delete(c.store.shells.single().id)
        assertEquals(0, assertFailsWith<LibraryVaultFailure.DifferentVault> { c.store.adoptLinkedVault(linked()) }.secureCount)
        c.sync.secureHistory = false
        c.addSecure("BODY")
        c.keys.inner.delete(c.store.document!!.kid)
        assertFailsWith<LibraryVaultFailure.DifferentVault> { c.store.planLinkedVault(linked().scope) }
    }

    /** A round that ran while the owner was asked may have sent records under the old scope. */
    @Test fun aSyncThatBeganWhileAskingStopsTheMove() = withPhone("link-race") { c ->
        c.addSecure("BODY")
        c.session.lock()
        val before = Before(c)
        val gate = kotlinx.coroutines.CompletableDeferred<VaultAuthenticationResult>()
        c.owner.gate = gate
        c.owner.started = kotlinx.coroutines.CompletableDeferred<Unit>().also { started ->
            started.invokeOnCompletion {
                c.sync.secureHistory = true
                gate.complete(VaultAuthenticationResult.SUCCESS)
            }
        }
        assertFailsWith<LibraryVaultFailure.DifferentVault> { c.store.moveIntoLinkedVault(linked(), reason) }
        before.assertUnchanged()
    }

    @Test fun aRecordThatDoesNotOpenStopsTheMove() = withPhone("link-damaged") { c ->
        c.addSecure("BODY")
        val vault = c.vaultOnDisk()!!
        c.scratch.vaultFile().write(vault.copy(records = vault.records.map { it.copy(sealed = SnippetCrypto.seal(Utf8.encode("x"), SnippetCrypto.RecordContext("k-library", it.id), library.keyring)) }))
        c.store.reload()
        val bytes = c.scratch.bytes()
        assertFailsWith<LibraryVaultFailure.Unreadable> { c.store.moveIntoLinkedVault(linked(), reason) }
        assertContentEquals(bytes, c.scratch.bytes())
        c.sync.pendingConflicts = true
        assertFailsWith<LibraryVaultFailure.PendingConflicts> { c.store.moveIntoLinkedVault(linked(), reason) }
    }

    // A library without a vault

    @Test fun aLibraryWithoutAVaultLeavesNoneThatCouldMintAnotherScope() = withPhone("link-without") { c ->
        c.policy.libraryOwnsVault = true
        assertEquals(LinkedVaultPlan.ADOPT, c.store.planLinkedVault(null))
        assertEquals(LibraryVaultAvailability.NONE, c.store.adoptLinkedVault(null))
        assertFailsWith<SecureSnippetStore.Failure.LibraryVaultSetupRequired> { c.store.prepareVaultCreationIfNeeded() }

        // An unused vault from before the link would seal snippets no other device can read.
        c.policy.libraryOwnsVault = false
        c.createVault()
        c.policy.libraryOwnsVault = true
        assertEquals(LibraryVaultAvailability.NONE, c.store.adoptLinkedVault(null))
        assertFalse(c.scratch.vault.exists())
        assertEquals(VaultSession.State.NO_KEY, c.session.state.value)
        assertFailsWith<SecureSnippetStore.Failure.LibraryVaultSetupRequired> { c.store.prepareVaultCreationIfNeeded() }

        // Set up on the Mac afterwards, and linked again.
        c.store.adoptLinkedVault(linked())
        assertNull(c.store.prepareVaultCreationIfNeeded())
    }

    @Test fun aLibraryWithoutAVaultRefusesAPhoneThatHasSecureSnippets() = withPhone("link-only-here") { c ->
        c.addSecure("BODY")
        val before = Before(c)
        assertEquals(1, assertFailsWith<LibraryVaultFailure.LibraryHasNoVault> { c.store.planLinkedVault(null) }.secureCount)
        assertFailsWith<LibraryVaultFailure.LibraryHasNoVault> { c.store.adoptLinkedVault(null) }
        before.assertUnchanged()
    }

    // Failures

    @Test fun aFailureAtAnyStepLeavesThePhoneAsItWasOrReadyToTryAgain() = withPhone("link-failures") { c ->
        val before = Before(c)
        c.keys.failStore = VaultKeyStoreException.AuthenticationRequired()
        assertFailsWith<VaultKeyStoreException.AuthenticationRequired> { c.store.adoptLinkedVault(linked()) }
        before.assertUnchanged("the key was refused")
        c.keys.failStore = null

        c.io.beforeWrite = { _, _ -> throw IOException("disk full") }
        assertFailsWith<LibraryVaultFailure.Unreadable> { c.store.adoptLinkedVault(linked()) }
        assertNull(c.vaultOnDisk())
        assertFalse(c.store.hasVault)
        c.io.beforeWrite = { _, _ -> }
        assertEquals(LibraryVaultAvailability.READY, c.store.adoptLinkedVault(linked()))

        c.scratch.put("not a vault")
        c.store.reload()
        for (scope in listOf(null, linked().scope)) assertFailsWith<LibraryVaultFailure.Unreadable> { c.store.planLinkedVault(scope) }
    }

    @Test fun aMalformedScopeNeverReachesTheFile() = withPhone("link-malformed") { c ->
        val scope = linked().scope
        for (bad in listOf(scope.copy(kid = "k \""), scope.copy(vaultSalt = "AAAA"), scope.copy(wrapRecovery = ""), scope.copy(kid = "k".repeat(129)))) {
            assertFalse(bad.isWellFormed)
            assertFailsWith<LibraryVaultFailure.Unreadable> { c.store.adoptLinkedVault(LinkedVault(bad, library.key)) }
        }
        assertEquals(emptyList(), c.keys.inner.storedKeyIds)
        assertFailsWith<IllegalArgumentException> { LinkedVault(scope, ByteArray(16)) }
        val vault = linked()
        assertFalse(vault.scope.kid in vault.toString() + vault.scope)
        vault.close()
        assertContentEquals(ByteArray(32), vault.libraryKey())
    }
}
