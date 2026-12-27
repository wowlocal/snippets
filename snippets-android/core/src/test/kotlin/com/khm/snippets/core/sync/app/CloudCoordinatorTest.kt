package com.khm.snippets.core.sync.app

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudFeature
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudSecretStore
import com.khm.snippets.core.cloud.CloudStage
import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.eventually
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.sync.engine.SyncEngineState
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.SecureSnippetStore
import kotlin.coroutines.ContinuationInterceptor
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test

/** Snippets Cloud as a provider of the whole app: selected, started, changed and left through the coordinator. */
class CloudCoordinatorTest {

    private class Phones(val fake: FakeCloudServer, private val scope: CoroutineScope, private val dispatcher: CoroutineDispatcher) {
        val all = ArrayList<Phone>()

        inner class CloudApp(name: String, vault: TestVault? = TestVault.SHARED) {
            val device = CloudDevice(fake)
            val phone = Phone(name, scope, dispatcher, AppleTime::now, vault) { listOf(CloudBackend(device.account)) }.also(all::add)
            lateinit var app: Phone.App
            val account: CloudAccount get() = device.account

            suspend fun launch() {
                app = phone.launch()
                account.connectionChanged = { app.sync.connectionsChanged() }
            }

            suspend fun sync(step: String) = assertEquals(SyncActionResult.Done, app.sync.syncByHand(), "$step, ${phone.name}: ${app.state}")
        }
    }

    private fun phones(test: suspend Phones.() -> Unit) = FakeCloudServer().use { fake ->
        runBlocking {
            withTimeout(120_000) {
                val phones = Phones(fake, this, coroutineContext[ContinuationInterceptor] as CoroutineDispatcher)
                try {
                    phones.test()
                } finally {
                    phones.all.forEach(Phone::close)
                }
            }
        }
    }

    @Test fun twoPhonesFromNothingToTheSameLibrary() = phones {
        val first = CloudApp("aaaaaaa1")
        val second = CloudApp("bbbbbbb2")
        first.launch()
        second.launch()
        val plain = first.app.add("from the first")
        first.app.add("a secret", isSecure = true)
        second.app.add("from the second")
        // Nothing can be selected before somebody is signed in.
        assertEquals(SyncStartIssue.NOT_CONNECTED, assertIs<SyncActionResult.DestinationRefused>(first.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD)).issue)
        assertEquals(emptyList(), fake.operations())

        val key = first.account.createAccount(first.device.chooser).newAccountKey!!
        assertEquals(SyncActionResult.Done, first.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD), "${first.app.state}")
        second.account.signIn(key.displayForm, second.device.chooser)
        assertEquals(CloudStage.KEY_REQUIRED, second.device.state.stage)
        assertEquals(SyncStartIssue.KEY_REQUIRED, assertIs<SyncActionResult.DestinationRefused>(second.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD)).issue)

        val invitation = second.account.beginPairing()
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(second.account.checkPairing())
        assertEquals(SyncActionResult.Done, second.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD), "${second.app.state}")
        val everything = setOf("from the first", "a secret", "from the second")
        assertEquals(everything, second.app.bodies)
        first.sync("the other library arrives")
        assertEquals(everything, first.app.bodies)

        first.app.edit(plain, "typed on the first")
        second.app.edit(plain, "typed on the second")
        repeat(2) {
            first.sync("both edits meet")
            second.sync("both edits meet")
        }
        first.sync("both edits meet")
        assertEquals(setOf("typed on the first", "typed on the second", "a secret", "from the second"), first.app.bodies)
        assertEquals(first.app.bodies, second.app.bodies)

        // Restart both; nothing is sent twice and nothing comes back.
        first.launch()
        second.launch()
        val batches = fake.count("POST batch")
        first.sync("after a restart")
        second.sync("after a restart")
        assertEquals(batches, fake.count("POST batch"))
        assertEquals(first.app.bodies, second.app.bodies)
        // What the server has seen of it all.
        val seen = fake.calls.joinToString { it.body.toString() }
        for (body in first.app.bodies) assertFalse(body in seen)
    }

    @Test fun aSignInThatEndedWaitsForTheUserAndGoesOnByItself() = phones {
        val one = CloudApp("aaaaaaa1")
        one.launch()
        val key = one.account.createAccount(one.device.chooser).newAccountKey!!
        assertEquals(SyncActionResult.Done, one.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        fake.endSessions(fake.accountOf(key.canonical))
        one.app.add("written meanwhile")
        assertEquals(SyncActionResult.NotSynced, one.app.sync.syncByHand())
        assertIs<SyncEngineState.NeedsAuthentication>(one.app.engineState)
        eventually({ "nobody was told" }) { one.device.state.isSignInEnded }
        one.account.signIn(key.canonical, one.device.chooser)
        one.sync("signed in again")
        assertEquals(1, fake.recordCount(one.device.state.library!!.id))
    }

    @Test fun anotherLibraryStartsItsOwnMergeAndLeavesTheOneBeforeAlone() = phones {
        val one = CloudApp("aaaaaaa1")
        one.launch()
        one.app.add("a text")
        val key = one.account.createAccount(one.device.chooser).newAccountKey!!
        assertEquals(SyncActionResult.Done, one.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        val before = one.device.state.library!!.id
        val location = one.app.selection.current.location
        val other = fake.newLibrary(fake.accountOf(key.canonical))
        one.device.saveKit()
        one.device.choice = { current, _ -> assertEquals(before, current?.id); other }
        one.account.changeLibrary(one.device.chooser)
        one.sync("the other library")
        assertEquals(1, fake.recordCount(other))
        assertEquals(1, fake.recordCount(before))
        assertFalse(location == one.app.selection.current.location)
        one.app.add("only in the other")
        one.sync("goes on there")
        assertEquals(listOf(1, 2), listOf(fake.recordCount(before), fake.recordCount(other)))
    }

    @Test fun signingOutLeavesTheSnippetsAndNoProvider() = phones {
        val one = CloudApp("aaaaaaa1")
        one.launch()
        one.app.add("a text")
        one.app.add("a secret", isSecure = true)
        one.account.createAccount(one.device.chooser)
        assertEquals(SyncActionResult.Done, one.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        assertEquals(SyncActionResult.Done, one.app.sync.setEnabled(false))
        one.app.sync.awaitStopped()
        val library = one.device.state.library!!.id
        one.device.saveKit()
        one.account.signOut()
        assertEquals(emptySet(), one.device.storage.names)
        assertNull(one.app.selection.current.provider)
        assertEquals(setOf("a text", "a secret"), one.app.bodies)
        assertEquals(2, fake.recordCount(library))
        val asked = fake.calls.size
        one.launch()
        assertEquals(SyncActionResult.NotRunning, one.app.sync.syncByHand())
        assertEquals(asked, fake.calls.size)
    }

    @Test fun signingOutWhileSyncIsOnStopsItAtOnce() = phones {
        val one = CloudApp("aaaaaaa1")
        one.launch()
        one.account.createAccount(one.device.chooser)
        assertEquals(SyncActionResult.Done, one.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        one.device.saveKit()
        one.account.signOut()
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.NOT_CONNECTED), one.app.state)
    }

    /**
     * Which vault a library's secure snippets are in is not decided. Until it is, a device without
     * one waits with them and makes none, in sync or not; ordinary snippets go on.
     */
    @Test fun aDeviceWithoutAVaultMakesNoneForTheLibrary() = phones {
        val first = CloudApp("aaaaaaa1")
        val second = CloudApp("bbbbbbb2", vault = null)
        first.launch()
        second.launch()
        first.app.add("ordinary")
        first.app.add("a secret", isSecure = true)
        val key = first.account.createAccount(first.device.chooser).newAccountKey!!
        assertEquals(SyncActionResult.Done, first.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        assertNotNull(second.app.vault.prepareVaultCreationIfNeeded(), "without a library it may have its own")

        second.account.signIn(key.canonical, second.device.chooser)
        val invitation = second.account.beginPairing()
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(second.account.checkPairing())
        second.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD)
        assertIs<SyncEngineState.WaitingForVault>(second.app.engineState)
        assertEquals(setOf("ordinary"), second.app.bodies)
        assertFailsWith<SecureSnippetStore.Failure.LibraryVaultUndecided> { second.app.vault.prepareVaultCreationIfNeeded() }
        second.app.add("from the second")
        second.app.sync.syncByHand()
        first.sync("the second still sends")
        assertEquals(setOf("ordinary", "a secret", "from the second"), first.app.bodies)

        assertEquals(SyncActionResult.Done, second.app.sync.setEnabled(false))
        assertFailsWith<SecureSnippetStore.Failure.LibraryVaultUndecided> { second.app.vault.prepareVaultCreationIfNeeded() }
        // No kit was ever checked on it.
        second.account.signOut(acceptsLoss = true)
        assertNotNull(second.app.vault.prepareVaultCreationIfNeeded(), "no library, so it may have its own again")
    }

    /** Two devices that had their own vaults before: sync stops on both with a reason, and neither loses or changes a secret. */
    @Test fun aSecondVaultStopsSyncAndTouchesNothing() = phones {
        val first = CloudApp("aaaaaaa1")
        val second = CloudApp("bbbbbbb2", TestVault.RIVAL)
        first.launch()
        second.launch()
        first.app.add("the secret of the first", isSecure = true)
        val own = second.app.add("the secret of the second", isSecure = true)
        val key = first.account.createAccount(first.device.chooser).newAccountKey!!
        assertEquals(SyncActionResult.Done, first.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        second.account.signIn(key.canonical, second.device.chooser)
        val invitation = second.account.beginPairing()
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(second.account.checkPairing())
        second.app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD)
        assertEquals(HaltReason.VAULT_UNREADABLE, assertIs<SyncEngineState.Halted>(second.app.engineState).reason)
        assertEquals(TestVault.RIVAL.kid, second.app.vault.document?.kid)
        assertEquals("the secret of the second", second.app.texts[own]?.first)
        assertEquals(setOf("the secret of the second"), second.app.bodies)
        first.app.sync.syncByHand()
        assertEquals(setOf("the secret of the first"), first.app.bodies)
        // The first one stops as well: the library now has both, and nobody can say which vault is meant.
        assertEquals(HaltReason.VAULT_UNREADABLE, assertIs<SyncEngineState.Halted>(first.app.engineState).reason)
    }

    // The build switch

    @Test fun aBuildHasTheServiceOnlyWithTheFlagAndAnAddress() {
        val address = "https://cloud.example"
        assertNull(CloudFeature.of(isEnabled = false, pinnedOrigin = null))
        assertNull(CloudFeature.of(isEnabled = true, pinnedOrigin = null))
        assertNull(CloudFeature.of(isEnabled = false, pinnedOrigin = address))
        for (wrong in listOf("", "cloud.example", "http://cloud.example", "https://cloud.example/", "https://user@cloud.example", "https://cloud.example/v2")) {
            assertNull(CloudFeature.of(isEnabled = true, pinnedOrigin = wrong), wrong)
        }
        assertEquals(address, assertNotNull(CloudFeature.of(isEnabled = true, pinnedOrigin = address)).origin.text)
        // There is no other way to one, and no other way to an account.
        assertTrue(CloudFeature::class.java.constructors.all { it.isSynthetic })
        val mangled = CloudAccount::class.java.constructors.filter { constructor -> constructor.parameterTypes.none { it == CloudFeature::class.java } }
        assertTrue(mangled.all { constructor -> constructor.parameterTypes.any { it.simpleName == "CloudHttp" } }, "$mangled")
    }

    /** Also when the files say otherwise: those of a build that had the service. */
    @Test fun withoutTheServiceNothingSelectsStartsOrContactsIt() = phoneTest {
        val phone = phone { emptyList() }
        val selection = SelectionStore(phone.storage, phone.disk)
        val app = phone.launch()
        app.add("a text")
        val refused = assertIs<SyncActionResult.DestinationRefused>(app.sync.switchTo(SyncProviderId.SNIPPETS_CLOUD))
        assertEquals(SyncStartIssue.NOT_CONNECTED, refused.issue)
        assertNull(app.selection.current.provider)
        assertEquals(SyncActionResult.NotRunning, app.sync.setEnabled(true))
        phone.kill()

        selection.change { SyncSelection(SyncProviderId.SNIPPETS_CLOUD, isEnabled = true, location = "0".repeat(32)) }
        val again = phone.launch()
        wait(3_600.0)
        assertEquals(SyncRunState.CannotStart(SyncStartIssue.NOT_CONNECTED), again.state)
        assertEquals(SyncActionResult.NotRunning, again.sync.syncByHand())
        assertEquals(setOf("a text"), again.bodies)
        assertEquals(SyncActionResult.Done, again.sync.setEnabled(false))
        again.sync.connectionsChanged()
        assertNull(again.selection.current.provider)
    }

    @Test fun anAccountThatIsNotUsedContactsNobody() = FakeCloudServer().use { fake ->
        runBlocking {
            val account = CloudAccount(fake.http(), CloudSecretStore.InMemory(), FakeAuthenticator(), kotlinx.coroutines.Dispatchers.IO, fake::now) {}
            account.refresh()
            account.cleanUp()
            assertEquals(CloudStage.SIGNED_OUT, account.state.value.stage)
            val backend = CloudBackend(account)
            assertNull(backend.locationKey())
            for (action in listOf<suspend () -> Unit>({ account.resumeSetup() }, { account.beginPairing() }, { account.replaceKit() }, { account.checkPairing() })) {
                assertEquals(CloudProblem.SIGN_IN_REQUIRED, assertFailsWith<CloudAccountFailure> { action() }.problem)
            }
            assertEquals(emptyList(), fake.operations())
            account.close()
        }
    }
}
