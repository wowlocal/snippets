package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitSecretStore
import com.khm.snippets.core.git.GitSettingsStore
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSyncSetup
import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.assertStrictlyValid
import com.khm.snippets.core.git.testing.history
import com.khm.snippets.core.icloud.CloudKitEnvironment
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.testing.LIBRARY_KEY
import com.khm.snippets.core.icloud.testing.live
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.vault.FakeAuthenticator
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.io.File
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Two phones with everything the app has, over each backend. */
class TwoPhonesTest {

    // What the user does while a round runs

    /**
     * The user types, creates and deletes at one point of a round that brings changes of the same
     * records, for every call of the backend and every durable step. What was typed is only in
     * memory at first, as in the editor.
     */
    @Test fun theUserMayWriteDuringEveryPhaseOfARound() {
        var point = 0
        var isDone = false
        while (!isDone) {
            point += 1
            phoneTest {
                val cloud = Cloud()
                fun phone(name: String) = phone(name, TestVault.SHARED) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
                val here = phone("aaaaaaa1")
                val there = phone("bbbbbbb2")
                val mine = here.launch()
                val theirs = there.launch()
                val edited = mine.add("text")
                val secret = mine.add("secret", isSecure = true)
                val doomed = mine.add("doomed")
                val removed = mine.add("removed there")
                for (app in listOf(mine, theirs)) assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.GIT))
                theirs.edit(edited, "text, there")
                theirs.edit(secret, "secret, there")
                theirs.edit(doomed, "doomed, there")
                theirs.delete(removed)
                theirs.add("new there")
                theirs.sync.syncByHand()
                mine.add("unsent")

                var steps = 0
                var hadTheirs: Set<String>? = null
                fun write() {
                    steps += 1
                    if (steps != point) return
                    mine.scope.launch {
                        hadTheirs = mine.bodies
                        mine.type(edited, "text, typed")
                        mine.add("typed new")
                        if (mine.store.state.value.ordinary.any { it.id == doomed }) mine.delete(doomed)
                    }
                }
                (here.backends.single() as TestBackend).beforeCall = { write() }
                here.disk.afterStep = { write() }
                mine.sync.syncByHand()
                settle()
                (here.backends.single() as TestBackend).beforeCall = {}
                here.disk.afterStep = {}
                if (steps < point) isDone = true
                repeat(3) {
                    wait(70.0)
                    for (app in listOf(mine, theirs)) assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "point $point: ${app.state}")
                }

                val label = "point $point"
                assertEquals(mine.bodies, theirs.bodies, label)
                assertEquals(theirs.bodies, cloud.bodies() + mine.vault.document!!.records.map(TestVault.SHARED::reveal), label)
                val seen = hadTheirs ?: return@phoneTest
                assertTrue(mine.bodies.containsAll(setOf("text, typed", "typed new", "secret, there", "new there", "unsent")), "$label: ${mine.bodies}")
                // Their version is gone only if it was on the screen when the user typed over it.
                if ("text, there" !in seen) assertTrue("text, there" in mine.bodies, "$label: ${mine.bodies}")
                // An edit beats a deletion, and so theirs does unless the user had seen it.
                assertEquals("doomed, there" !in seen, "doomed, there" in mine.bodies, label)
                assertFalse("doomed" in mine.bodies, label)
            }
        }
        assertTrue(point > 15, "only $point points")
    }

    @Test fun aLockedVaultCatchesUpAsSoonAsItIsOpened() = phoneTest {
        val cloud = Cloud()
        fun phone(name: String) = phone(name, TestVault.SHARED) { listOf(TestBackend(SyncProviderId.GIT, cloud, it)) }
        val mine = phone("aaaaaaa1").launch()
        val theirs = phone("bbbbbbb2").launch()
        val secret = mine.add("secret", isSecure = true)
        for (app in listOf(mine, theirs)) app.sync.switchTo(SyncProviderId.GIT)
        theirs.edit(secret, "secret, there")
        mine.edit(secret, "secret, here")
        mine.session.lock()
        assertEquals(SyncActionResult.Done, theirs.sync.syncByHand())
        assertEquals(SyncActionResult.NotSynced, mine.sync.syncByHand())
        assertIs<SyncEngineState.WaitingForVault>(mine.engineState)
        assertEquals(SyncVaultWait.LOCKED, mine.sync.status.value.vaultWait)
        assertTrue(mine.sync.isWaitingForVault)
        mine.unlock()
        settle()
        mine.assertSynced()
        repeat(2) { for (app in listOf(theirs, mine)) assertEquals(SyncActionResult.Done, app.sync.syncByHand()) }
        for (app in listOf(mine, theirs)) assertEquals(setOf("secret, there", "secret, here"), app.bodies)
    }

    // Real backends, in real time

    private fun realPhones(test: suspend RealPhones.() -> Unit) = runBlocking {
        withTimeout(300_000) {
            val phones = RealPhones(this, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
            try {
                phones.test()
            } finally {
                phones.all.forEach(Phone::close)
            }
        }
    }

    private class RealPhones(val scope: CoroutineScope, val dispatcher: CoroutineDispatcher) {
        val all = ArrayList<Phone>()
        fun phone(name: String, vault: TestVault? = null, backend: SyncBackend) =
            Phone(name, scope, dispatcher, AppleTime::now, vault) { listOf(backend) }.also(all::add)
    }

    /** A phone with the setup the Git screens use. */
    private class GitPhone(phones: RealPhones, private val fixture: GitFixture, name: String) {
        private val engine = fixture.engine()
        val connection = GitLibraryConnection(GitSettingsStore.InMemory(), GitSecretStore.InMemory(), allowsInsecureLoopback = true)
        val phone = phones.phone(name, backend = GitBackend(connection, httpEngine = engine))
        lateinit var app: Phone.App
        lateinit var setup: GitSyncSetup
        private val form = GitSetupForm(fixture.url, "main", fixture.username, fixture.password)

        suspend fun launch() {
            app = phone.launch()
            setup = GitSyncSetup(connection, app.sync, app.vault, FakeAuthenticator(), null, File(fixture.root, "setup-${phone.name}"), engine)
        }

        suspend fun create(mode: GitLibraryMode): String {
            assertEquals(GitInspection.Empty, setup.inspect(form))
            return setup.createLibrary(form, mode, confirmedPrivate = true).recoveryCode.text
        }

        suspend fun join(code: String) {
            val library = assertIs<GitInspection.Library>(setup.inspect(form))
            setup.connect(form, library.datasetId, library.mode, code)
        }

        suspend fun sync(step: String) {
            val isUnlocked = app.session.isUnlocked
            assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "$step, ${phone.name}, unlocked $isUnlocked: ${app.state}")
        }
    }

    @Test fun overAnEncryptedGitLibrary() = overGit(GitLibraryMode.ENCRYPTED)

    @Test fun overAPlainTextGitLibrary() = overGit(GitLibraryMode.PLAIN_TEXT)

    private fun overGit(mode: GitLibraryMode) = GitFixture().use { fixture ->
        realPhones {
            val first = GitPhone(this, fixture, "aaaaaaa1")
            val second = GitPhone(this, fixture, "bbbbbbb2")
            first.launch()
            second.launch()
            first.app.add("from the first")
            second.app.add("from the second")
            val code = first.create(mode)
            assertEquals(SyncActionResult.Done, first.app.sync.switchTo(SyncProviderId.GIT))
            first.app.unlock()
            val secret = first.app.add("a secret", name = "Door", isSecure = true)
            first.sync("the secret goes out")

            second.join(code)
            assertEquals(SyncActionResult.Done, second.app.sync.switchTo(SyncProviderId.GIT), "${second.app.state}")
            second.app.unlock()
            val everything = setOf("from the first", "from the second", "a secret")
            assertEquals(everything, second.app.texts())
            first.sync("the other library arrives")
            assertEquals(everything, first.app.texts())

            // The secret changes on both, and one of them cannot open its vault.
            first.app.edit(secret, "a secret, first")
            second.app.edit(secret, "a secret, second")
            second.app.session.lock()
            first.sync("its edit goes out")
            assertEquals(SyncActionResult.NotSynced, second.app.sync.syncByHand())
            assertEquals(SyncVaultWait.LOCKED, second.app.sync.status.value.vaultWait)
            second.app.unlock()
            second.app.sync.status.first { it.state.let { state -> state is SyncRunState.Engine && state.state is SyncEngineState.Idle } }
            repeat(2) {
                second.sync("both edits meet")
                first.sync("both edits meet")
            }
            val changed = setOf("from the first", "from the second", "a secret, first", "a secret, second")
            for (each in listOf(first, second)) assertEquals(changed, each.app.texts(), each.phone.name)
            assertFalse("a secret" in fixture.history())

            // New keys, while the other phone has something it never sent.
            second.app.add("written before it knew")
            val next = first.setup.rotateKeys().text
            // Replacing the keys locks the vault. The copy of the secret was sealed again under its
            // old clock, so its echo is checked like a new body, which takes the key (as in Swift).
            assertEquals(SyncActionResult.NotSynced, first.app.sync.syncByHand())
            assertEquals(SyncVaultWait.LOCKED, first.app.sync.status.value.vaultWait)
            first.app.unlock()
            first.sync("the new keys")
            assertEquals(SyncActionResult.NotSynced, second.app.sync.syncByHand())
            assertEquals("git_library_replaced", second.app.sync.attentionDetail)
            second.join(next)
            assertEquals(null, second.app.sync.attentionDetail)
            second.app.unlock()
            second.sync("reconnected")
            first.sync("after the reconnect")
            for (each in listOf(first, second)) {
                each.app.unlock()
                assertEquals(changed + "written before it knew", each.app.texts(), each.phone.name)
            }

            // A deletion, a restart, and nothing comes back.
            first.app.delete(first.app.store.state.value.ordinary.single { it.content == "from the second" }.id)
            first.sync("the deletion goes out")
            second.launch()
            second.sync("after a restart")
            second.app.unlock()
            assertEquals(changed + "written before it knew" - "from the second", second.app.texts())
            fixture.assertStrictlyValid()
        }
    }

    @Test fun overCloudKit() = live {
        val fixture = this
        realPhones {
            fun phone(name: String): Phone {
                val account = fixture.phone()
                val backend = ICloudBackend(
                    CloudKitSchema.CONTAINER, CloudKitEnvironment.PRODUCTION.rawValue, isLinked = { true },
                    connect = { SyncConnection(account.transport(), LIBRARY_KEY, "test") },
                )
                return phone(name, TestVault.SHARED, backend)
            }
            val first = phone("aaaaaaa1").launch()
            val second = phone("bbbbbbb2").launch()
            val plain = first.add("text")
            val secret = first.add("a secret", isSecure = true)
            second.add("from the second")
            for (app in listOf(first, second)) {
                assertEquals(SyncActionResult.Done, app.sync.switchTo(SyncProviderId.ICLOUD), "${app.state}")
            }
            first.sync.syncByHand()
            assertEquals(setOf("text", "a secret", "from the second"), first.bodies)
            assertEquals(first.bodies, second.bodies)

            first.edit(plain, "text, first")
            second.edit(plain, "text, second")
            first.edit(secret, "a secret, first")
            second.edit(secret, "a secret, second")
            second.session.lock()
            assertEquals(SyncActionResult.Done, first.sync.syncByHand())
            assertEquals(SyncActionResult.NotSynced, second.sync.syncByHand())
            assertIs<SyncEngineState.WaitingForVault>(second.engineState)
            second.unlock()
            repeat(3) { for (app in listOf(second, first)) assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "${app.state}") }
            val everything = setOf("text, first", "text, second", "a secret, first", "a secret, second", "from the second")
            for (app in listOf(first, second)) assertEquals(everything, app.bodies)

            first.delete(first.store.state.value.ordinary.single { it.content == "from the second" }.id)
            for (app in listOf(first, second)) assertEquals(SyncActionResult.Done, app.sync.syncByHand())
            assertEquals(everything - "from the second", second.bodies)
        }
    }
}
