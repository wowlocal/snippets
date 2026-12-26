package com.khm.snippets.android.data.core

import com.khm.snippets.android.data.ICloudError
import com.khm.snippets.android.data.ICloudState
import com.khm.snippets.android.data.Outcome
import com.khm.snippets.android.data.VaultResult
import com.khm.snippets.android.platform.DeviceVaultAuthenticator
import com.khm.snippets.android.platform.security.SecretRead
import com.khm.snippets.android.platform.sync.AppICloudSessionStore
import com.khm.snippets.android.testing.AppleSide
import com.khm.snippets.android.testing.MemorySecretStore
import com.khm.snippets.android.testing.PowerCut
import com.khm.snippets.android.testing.ProcessDeath
import com.khm.snippets.android.testing.RealLibrary
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.CloudKitWebClient
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.vault.InMemoryVaultKeyStore
import com.khm.snippets.core.vault.SecureSnippetStore.LibraryVaultAvailability
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.wire.SyncKeyMaterial
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * The process ends before and after every durable step of linking, linking again, moving the secure
 * snippets and unlinking (`docs/spec/05-icloud.md` §7.6, K6): over real files, with the test's
 * secret and key stores. Then the app starts again. It has to say what is true, and the user has to
 * be able to go on in both directions.
 */
class ICloudLinkCrashTest {
    /** The phone: what outlives a process, and the process that runs on it now. */
    private class Phone(private val hasOwnSecret: Boolean) : AutoCloseable {
        val secrets = MemorySecretStore()
        val apple = AppleSide(secrets)
        val keys = InMemoryVaultKeyStore()
        var power = PowerCut()
            private set
        var library = RealLibrary(keys = keys, power = power).open()
            private set
        var linking = linking()
            private set
        val record get() = File(library.root, "ICloud/link.json")
        val state get() = linking.state.value
        val storedKey: ByteArray? get() = (secrets.read(linking.keyName) as? SecretRead.Found)?.value

        private fun linking() = CoreICloudLinking(
            CloudKitWebClient(CloudKitEnvironment.PRODUCTION, FakeCloudKit.API_TOKEN, AppICloudSessionStore(power.secrets(secrets)), power.engine(apple.engine)),
            power.secrets(secrets), File(library.root, "ICloud"), DeviceVaultAuthenticator(library.owner), { "Move" }, Dispatchers.IO, power.files(),
        ).also { it.open(library.secure) }

        /** As `CoreBackends` does it. The process may end in here too. */
        suspend fun start(power: PowerCut = PowerCut()) {
            this.power = power
            library = library.relaunch(power)
            linking = linking()
            linking.refresh()
        }

        suspend fun prepare() {
            apple.addRecord(apple.material)
            if (!hasOwnSecret) return
            val pending = library.vault.prepareVaultSetup() as VaultResult.Success
            library.vault.commitVaultSetup(pending.value!!)
            library.vault.session.unlock(VaultAuthenticationReason.MakeSecure).fill(0)
            library.secure.addSecure("Token", "token", BODY.toByteArray(), emptyList(), true, false)
            library.vault.session.lock()
        }

        suspend fun signIn() = linking.finishSignIn(apple.callback())

        suspend fun link(code: String = apple.leaveLink()) = linking.link(code, movesVault = true) {}

        /** What a user does who wants to be linked: the code again, and the sign-in when it is asked for. */
        suspend fun linkWhateverItTakes() {
            if (!((state as? ICloudState.NotLinked)?.isSignedIn ?: true)) assertSuccess(signIn())
            val first = link()
            if (first is Outcome.Success) return
            // A renewed token whose answer never arrived took the sign-in with it (§3.5).
            assertEquals(ICloudError.SignInRequired, (first as Outcome.Failure).error)
            assertSuccess(signIn())
            assertSuccess(link())
        }

        /** In every state in between nothing of the user's may be out of reach. */
        suspend fun assertOwnSecretOpens() {
            if (!hasOwnSecret) return
            val session = library.vault.session
            session.unlock(VaultAuthenticationReason.MakeSecure).fill(0)
            val body = library.secure.content(library.secure.document!!.records.single().id)
            assertEquals(BODY, body)
            session.lock()
        }

        fun assertLinkedAndWhole(material: ByteArray = apple.material) {
            assertEquals(ICloudState.Linked(needsSignIn = false, hasVault = true), state)
            assertArrayEquals(material, storedKey)
            assertVaultIsApples()
        }

        fun assertVaultIsApples() {
            assertEquals(AppleSide.VAULT_ID, library.secure.document!!.kid)
            assertEquals(LibraryVaultAvailability.READY, library.secure.libraryVaultAvailability)
            assertArrayEquals(apple.vaultKey, keys.load(AppleSide.VAULT_ID))
        }

        fun assertForgotten() {
            assertEquals(ICloudState.NotLinked(), state)
            assertEquals(emptySet<String>(), secrets.names)
            assertTrue(!record.exists())
        }

        override fun close() {
            library.close()
            apple.close()
        }
    }

    /**
     * Runs [action] once to count its steps, then once for each step with a death before it and one
     * after it, each time on a new phone that [before] has made ready; then starts the app again.
     */
    private fun everyDeath(
        hasOwnSecret: Boolean = false,
        expected: List<String>,
        before: suspend (Phone) -> Unit,
        action: suspend (Phone) -> Unit,
        next: suspend (Phone) -> Unit,
    ) = runBlocking {
        val steps = Phone(hasOwnSecret).use { phone ->
            phone.prepare()
            before(phone)
            phone.power.stepsOf { action(phone) }
        }
        assertEquals("what is stored, in this order", expected, steps.filterNot { it.startsWith("send") || SESSION in it })
        for (step in 1..steps.size) {
            for (after in listOf(false, true)) {
                for (goOn in listOf(true, false)) Phone(hasOwnSecret).use { phone ->
                    val where = "${if (after) "after" else "before"} $step of $steps, ${if (goOn) "link" else "unlink"}"
                    try {
                        phone.prepare()
                        before(phone)
                        phone.power.dieAt(step, after)
                        try {
                            action(phone)
                        } catch (_: ProcessDeath) {
                            // It has.
                        }
                        assertTrue("no death", phone.power.hasDied)
                        phone.start()
                        next(phone)
                        phone.assertOwnSecretOpens()
                        if (goOn) {
                            phone.linkWhateverItTakes()
                            phone.assertLinkedAndWhole()
                        } else {
                            assertSuccess(phone.linking.unlink())
                            phone.assertForgotten()
                        }
                        phone.assertOwnSecretOpens()
                    } catch (failure: Throwable) {
                        throw AssertionError("$where: ${failure.message}", failure)
                    }
                }
            }
        }
    }

    /** Linked only when everything is here. A key without a link is offered for removal. */
    private fun assertTruthful(phone: Phone) {
        when (val state = phone.state) {
            is ICloudState.Linked -> phone.assertLinkedAndWhole()
            is ICloudState.NotLinked -> {
                assertEquals("a key that is left is told", phone.storedKey != null, state.needsReset)
                assertTrue("a record that is none", !phone.record.exists())
            }
        }
    }

    @Test
    fun linking() = everyDeath(
        expected = listOf("write secret icloud-v1-production", "store vault key", "write vault.json", "write link.json"),
        before = { assertSuccess(it.signIn()) },
        action = { it.link() },
        next = ::assertTruthful,
    )

    @Test
    fun movingTheSecureSnippets() = everyDeath(
        hasOwnSecret = true,
        expected = listOf(
            "write secret icloud-v1-production", "store vault key", "write vault.json", "delete vault key", "write link.json",
        ),
        before = { assertSuccess(it.signIn()) },
        action = { it.link() },
        next = ::assertTruthful,
    )

    /** The library has a new key and, since the first link, secure snippets. */
    @Test
    fun linkingAgain() {
        var old = ByteArray(0)
        everyDeath(
            expected = listOf("write secret icloud-v1-production", "store vault key", "write vault.json", "write link.json"),
            before = {
                assertSuccess(it.signIn())
                assertSuccess(it.link(it.apple.leaveLink(withVault = false)))
                old = it.apple.material
                it.apple.material = Bytes.random(SyncKeyMaterial.MATERIAL_BYTE_COUNT)
                it.apple.cloud.deleteZone(CloudKitSchema.LIBRARY_ZONE)
                it.apple.cloud.createZone(CloudKitSchema.LIBRARY_ZONE)
                it.apple.addRecord(it.apple.material)
            },
            action = { it.link() },
            next = { phone ->
                val state = phone.state as ICloudState.Linked
                val key = phone.storedKey!!
                assertTrue("one of the two, and whole", key.contentEquals(old) || key.contentEquals(phone.apple.material))
                if (state.hasVault) phone.assertVaultIsApples()
            },
        )
    }

    @Test
    fun unlinking() = everyDeath(
        hasOwnSecret = true,
        expected = listOf("write link.json", "remove secret icloud-v1-production", "remove link.json"),
        before = {
            assertSuccess(it.signIn())
            assertSuccess(it.link())
        },
        action = { it.linking.unlink() },
        next = { phone -> if (phone.state is ICloudState.Linked) phone.assertLinkedAndWhole() else phone.assertForgotten() },
    )

    /** The start that finishes an unlink can end as well, at any of its steps. */
    @Test
    fun finishingAnUnlink() = runBlocking {
        suspend fun halfUnlinked() = Phone(hasOwnSecret = false).also {
            it.prepare()
            assertSuccess(it.signIn())
            assertSuccess(it.link())
            it.power.dieAt(1, after = true)
            runCatching { it.linking.unlink() }
            assertTrue(it.power.hasDied)
        }
        val steps = halfUnlinked().use { phone ->
            phone.start()
            phone.assertForgotten()
            phone.power.log.toList()
        }
        assertEquals(3, steps.size)
        for (step in 1..steps.size) for (after in listOf(false, true)) halfUnlinked().use { phone ->
            runCatching { phone.start(PowerCut().apply { dieAt(step, after) }) }
            assertTrue(phone.power.hasDied)
            phone.start()
            phone.assertForgotten()
            phone.linkWhateverItTakes()
            phone.assertLinkedAndWhole()
        }
    }

    /** The old unlink is finished first, or it would take the new sign-in with it at the next start. */
    @Test
    fun signingInOverAnUnfinishedUnlink() = everyDeath(
        expected = listOf("remove secret icloud-v1-production", "remove link.json"),
        before = {
            assertSuccess(it.signIn())
            assertSuccess(it.link())
            it.secrets.isAvailable = false
            assertTrue(it.linking.unlink() is Outcome.Failure)
            it.secrets.isAvailable = true
        },
        action = { it.signIn() },
        next = { phone ->
            assertTrue(phone.state is ICloudState.NotLinked)
            assertEquals(null, phone.storedKey)
            assertTrue(!phone.record.exists())
        },
    )

    private companion object {
        const val BODY = "fictional body"
        const val SESSION = "icloud.web-session"

        fun assertSuccess(outcome: Outcome<*, ICloudError>) = assertTrue("$outcome", outcome is Outcome.Success)
    }
}
