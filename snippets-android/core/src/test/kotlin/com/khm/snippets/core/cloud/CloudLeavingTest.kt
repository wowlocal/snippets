package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import java.io.IOException
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.Dispatchers
import org.junit.Test

/** What this device asks for before it gives up an account or a library, and what it does not ask for. */
class CloudLeavingTest {
    private class Ready(val device: CloudDevice, val account: FakeCloudServer.Account, val library: UUID)

    private suspend fun ready(fake: FakeCloudServer): Ready {
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        assertNull(device.signIn(account).setupFailure)
        return Ready(device, account, library)
    }

    private suspend fun secondDevice(fake: FakeCloudServer, first: Ready): CloudDevice {
        val second = CloudDevice(fake)
        second.choice = { _, _ -> first.library }
        second.signIn(first.account)
        first.device.account.approve(first.device.account.prepareApproval(second.account.beginPairing().payload))
        assertTrue(second.account.checkPairing())
        return second
    }

    // A library that is gone

    /** Nothing here says that the library is gone, so nothing here may lead to giving up its key. */
    private val passing = listOf(
        "no connection" to Fault.LostRequest,
        "no answer" to Fault.LostAnswer,
        "half an answer" to Fault.BrokenBody,
        "in trouble" to Fault.Refuse(503, "dependency_unavailable"),
        "in trouble, with a word that would say so" to Fault.Refuse(500, "not_found"),
        "too often" to Fault.Refuse(429, "rate_limited", 30),
        "the page of a proxy" to Fault.Refuse(404, null),
        "the page of another proxy" to Fault.Refuse(403, null),
        "words nobody knows" to Fault.Refuse(404, "no_such_thing"),
        "another reason" to Fault.Refuse(409, "conflict"),
    )

    @Test fun whatMayPassNeverSaysThatTheLibraryIsGone() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.saveKit()
        for ((name, fault) in passing) {
            // A request without a body may be repeated once.
            fake.plan(fault, "GET recovery-envelope", 4)
            val failure = assertProblem(CloudProblem.KIT_UNCONFIRMED) { ready.device.account.checkSignOut() }
            assertFalse(failure.isLibraryGone, name)
            assertProblem(CloudProblem.KIT_UNCONFIRMED) { ready.device.account.signOut() }
            fake.forgetFaults()
        }
        assertEquals(CloudStage.READY, ready.device.state.stage)
        ready.device.account.checkSignOut()
    }

    @Test fun whatMayPassDuringTheSetupDoesNotEither() = cloudTest { fake ->
        val account = fake.account()
        fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        for ((name, fault) in passing) {
            // The last one says that the library has a key by now, and it is this device's: that ends the setup.
            if (name == "another reason") continue
            fake.plan(fault, "GET recovery-envelope", 4)
            val failure = kotlin.test.assertFailsWith<CloudAccountFailure>(name) { device.account.checkSignOut() }
            assertFalse(failure.isLibraryGone, name)
            assertNotEquals(CloudProblem.LIBRARY_UNFINISHED, failure.problem, name)
            assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
            fake.forgetFaults()
        }
    }

    @Test fun aLibraryThatIsGoneIsLeftOnlyWhenTheUserSaysSo() = cloudTest { fake ->
        val saved = ready(fake)
        saved.device.saveKit()
        fake.setRole(saved.library, saved.account, null)
        assertTrue(assertProblem(CloudProblem.KIT_CHANGED) { saved.device.account.checkSignOut() }.isLibraryGone)
        assertTrue(assertProblem(CloudProblem.KIT_CHANGED) { saved.device.account.signOut() }.isLibraryGone)
        assertEquals(CloudStage.READY, saved.device.state.stage)
        assertNotNull(saved.device.key(saved.library))
        saved.device.account.signOut(acceptsLoss = true)
        assertEquals(emptySet(), saved.device.storage.names)

        val unsaved = ready(fake)
        fake.setRole(unsaved.library, unsaved.account, null)
        assertTrue(assertProblem(CloudProblem.KIT_NOT_SAVED) { unsaved.device.account.checkSignOut() }.isLibraryGone)

        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        fake.setRole(library, account, null)
        assertTrue(assertProblem(CloudProblem.LIBRARY_UNFINISHED) { device.account.checkSignOut() }.isLibraryGone)
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
    }

    /** Taken out, let in again and taken out for good while the setup for the new membership was under way. */
    @Test fun aSavedKitOfALibraryThatIsGoneHoldsNobodyAfterAnUnfinishedSetup() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.saveKit()
        fake.rebind(ready.library, ready.account)
        fake.plan(Fault.Before { fake.setRole(ready.library, ready.account, null) }, "GET space")
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET recovery-envelope", 4)
        ready.device.choice = { _, _ -> ready.library }
        runCatching { ready.device.signIn(ready.account) }
        fake.forgetFaults()
        assertTrue(assertProblem(CloudProblem.KIT_CHANGED) { ready.device.account.checkSignOut() }.isLibraryGone)
        ready.device.account.signOut(acceptsLoss = true)
    }

    // A session that has ended, and a setup that has not

    /** Everything that could be lost can still be put right by signing in again, and each of it is a reason to say so. */
    @Test fun aSessionThatHasEndedIsSignedInToAgainBeforeAnythingIsLost() = cloudTest { fake ->
        val saved = ready(fake).also { it.device.saveKit() }
        val unsaved = ready(fake)
        val replacing = ready(fake).also {
            it.device.saveKit()
            fake.plan(Fault.LostRequest, "PUT recovery-envelope")
            assertProblem(CloudProblem.UNAVAILABLE) { it.device.account.replaceKit() }
        }
        for (ready in listOf(saved, unsaved, replacing)) {
            fake.endSessions(ready.account)
            ready.device.relaunch()
            runCatching { ready.device.account.refreshKitStatus() }
            runCatching { ready.device.account.replaceKit() }
            assertTrue(ready.device.state.isSignInEnded)
            assertFalse(assertProblem(CloudProblem.SIGN_IN_REQUIRED) { ready.device.account.checkSignOut() }.isLibraryGone)
        }
        // Another library has its only key here, and the one in use nothing to lose.
        val account = fake.account()
        fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        device.choice = { _, options -> options.single().id }
        device.signIn(saved.account)
        fake.endSessions(saved.account)
        runCatching { device.account.beginPairing() }
        assertTrue(device.state.isSignInEnded)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.checkSignOut() }

        val nothing = CloudDevice(fake)
        nothing.signIn(saved.account)
        fake.endSessions(saved.account)
        runCatching { nothing.account.beginPairing() }
        nothing.account.signOut()
        assertEquals(CloudStage.SIGNED_OUT, nothing.state.stage)
    }

    /** Asking whether one may leave finishes the setup: then there is a kit, and that is what is said. */
    @Test fun askingToLeaveFinishesTheSetup() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.checkSignOut() }
        assertEquals(CloudStage.READY, device.state.stage)
        device.assertHasKeyOf(library)
        device.saveKit()
        device.account.signOut()
    }

    // A device without any kit

    /** It cannot know whether it is the last one, so it asks for a kit, also when the sign-in has ended. */
    @Test fun anOwnerWithTheKeyAndWithoutAKitIsAskedForOne() = cloudTest { fake ->
        val first = ready(fake)
        val second = secondDevice(fake, first)
        first.device.account.signOut(acceptsLoss = true)
        assertEquals(CloudKitStatus.NOT_SAVED, second.state.kit)
        assertFalse(second.state.hasUnsavedKit)
        for (attempt in 1..2) {
            assertFalse(assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.checkSignOut() }.isLibraryGone)
            assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.signOut() }
            second.relaunch()
            second.account.refresh()
        }
        second.assertHasKeyOf(first.library)
        second.account.replaceKit()
        val kit = second.account.revealKit()
        second.saveKit()
        second.account.checkSignOut()

        val third = CloudDevice(fake)
        third.signIn(first.account)
        third.account.restore(kit.code)
        fake.endSessions(first.account)
        runCatching { third.account.replaceKit() }
        assertTrue(third.state.isSignInEnded)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { third.account.checkSignOut() }
        third.account.signOut(acceptsLoss = true)
        assertEquals(CloudStage.SIGNED_OUT, third.state.stage)
    }

    /** Somebody else owns the library, and only an owner can make a kit. */
    @Test fun aWriterIsNotAskedForAKit() = cloudTest { fake ->
        val first = ready(fake)
        val second = secondDevice(fake, first)
        fake.setRole(first.library, first.account, "writer")
        second.signIn(first.account)
        assertEquals(CloudLibraryRole.WRITER, second.state.library?.role)
        second.account.signOut()
        assertEquals(CloudStage.SIGNED_OUT, second.state.stage)
    }

    /** Disconnecting, another library and another account take the same key away, so they ask the same question. */
    @Test fun everyWayToAnotherLibraryAsksBeforeTheKeyGoes() = cloudTest { fake ->
        val ways = listOf<Pair<String, suspend (CloudDevice, Ready) -> Unit>>(
            "another library" to { device, _ -> device.account.changeLibrary(device.chooser) },
            "another account" to { device, theirs -> device.signIn(theirs.account) },
            "a new account" to { device, _ -> device.account.createAccount(device.chooser) },
            "another account by a device" to { device, theirs ->
                val request = device.account.beginDeviceSignIn()
                theirs.device.account.approve(theirs.device.account.prepareApproval(request.payload))
                device.account.awaitDeviceSignIn(device.chooser)
            },
        )
        for ((name, go) in ways) {
            val first = ready(fake)
            val second = secondDevice(fake, first)
            first.device.account.signOut(acceptsLoss = true)
            val other = ready(fake)
            if (name == "another library") fake.newLibrary(first.account)
            second.choice = { _, options -> options.first { it.id != first.library }.id }
            val accounts = fake.count("POST accounts")

            var asked = ArrayList<CloudAccountFailure>()
            second.acceptsLoss = { asked += it; false }
            assertProblem(CloudProblem.KIT_NOT_SAVED) { go(second, other) }
            assertEquals(listOf(CloudProblem.KIT_NOT_SAVED), asked.map { it.problem }, name)
            assertEquals(first.library, second.state.library?.id, name)
            assertEquals(CloudStage.READY, second.state.stage, name)
            second.assertHasKeyOf(first.library)
            assertEquals(accounts, fake.count("POST accounts"), name)

            asked = ArrayList()
            second.acceptsLoss = { asked += it; true }
            go(second, other)
            assertEquals(1, asked.size, name)
            assertNotEquals(first.library, second.state.library?.id, name)
            if (name.startsWith("another account")) assertEquals(other.library, second.state.library?.id, name)
        }
    }

    @Test fun nothingIsAskedWhereNoKeyIsLost() = cloudTest { fake ->
        val first = ready(fake)
        val second = secondDevice(fake, first)
        second.acceptsLoss = { throw AssertionError("${it.problem}") }
        // The same library, chosen again or by signing in again.
        second.choice = { _, _ -> first.library }
        second.account.changeLibrary(second.chooser)
        second.signIn(first.account)
        second.assertHasKeyOf(first.library)
        // One with a kit that was checked.
        val other = fake.newLibrary(first.account)
        second.account.replaceKit()
        second.saveKit()
        second.choice = { _, _ -> other }
        second.account.changeLibrary(second.chooser)
        assertEquals(other, second.state.library?.id)
    }

    /** The new kit may never have arrived, and then nothing but the key here opens the library. */
    @Test fun aFirstKitThatIsStillOnItsWayDoesNotCount() = cloudTest { fake ->
        val first = ready(fake)
        val second = secondDevice(fake, first)
        first.device.account.signOut(acceptsLoss = true)
        fake.plan(Fault.LostRequest, "PUT recovery-envelope")
        assertProblem(CloudProblem.UNAVAILABLE) { second.account.replaceKit() }
        val other = fake.newLibrary(first.account)
        second.choice = { _, _ -> other }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.changeLibrary(second.chooser) }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.checkSignOut() }
        second.assertHasKeyOf(first.library)
    }

    // An account that the server refuses

    /** Perhaps for good: the server does not say. So the user may go, and is never told that the library is gone. */
    @Test fun aRefusedAccountIsLeftWhenTheUserSaysSo() = cloudTest { fake ->
        val saved = ready(fake).also { it.device.saveKit() }
        val unsaved = ready(fake)
        val unfinished = fake.account().let { account ->
            val library = fake.newLibrary(account)
            val device = CloudDevice(fake)
            fake.plan(Fault.LostAnswer, "POST key-bootstrap")
            device.signIn(account)
            Ready(device, account, library)
        }
        val cases = listOf(saved to CloudProblem.KIT_UNCONFIRMED, unsaved to CloudProblem.KIT_NOT_SAVED, unfinished to CloudProblem.LIBRARY_UNFINISHED)
        for ((ready, problem) in cases) {
            ready.account.isRefused = true
            for (leave in listOf<suspend () -> Unit>({ ready.device.account.checkSignOut() }, { ready.device.account.signOut() })) {
                val failure = assertProblem(problem) { leave() }
                assertTrue(failure.isAccountRefused, "$problem")
                assertFalse(failure.isLibraryGone, "$problem")
            }
            assertEquals(1, fake.liveSessions(ready.account))
        }
        // It comes back, and everything is as it was.
        saved.account.isRefused = false
        saved.device.account.checkSignOut()
        saved.account.isRefused = true
        for ((ready, _) in cases) {
            ready.device.account.signOut(acceptsLoss = true)
            assertEquals(emptySet(), ready.device.storage.names)
            assertEquals(0, fake.liveSessions(ready.account))
        }
    }

    @Test fun aRefusedAccountIsLeftForAnotherOneToo() = cloudTest { fake ->
        val ready = ready(fake)
        val other = fake.account()
        val library = fake.newLibrary(other)
        ready.account.isRefused = true
        ready.device.choice = { _, options -> options.single().id }
        val asked = ArrayList<CloudAccountFailure>()
        ready.device.acceptsLoss = { asked += it; true }
        ready.device.signIn(other)
        assertTrue(asked.single().isAccountRefused)
        assertEquals(library, ready.device.state.library?.id)
    }

    // A kit that another device has replaced

    @Test fun aReplacedKitIsNotOneToSave() = cloudTest { fake ->
        val ready = ready(fake)
        secondDevice(fake, ready).also {
            it.account.replaceKit()
            it.saveKit()
        }
        assertTrue(ready.device.state.hasUnsavedKit)
        ready.device.account.refreshKitStatus()
        assertEquals(CloudKitStatus.REPLACED, ready.device.state.kit)
        assertFalse(ready.device.state.hasUnsavedKit)
        // Still said before leaving, as of a kit that was saved.
        assertFalse(assertProblem(CloudProblem.KIT_CHANGED) { ready.device.account.checkSignOut() }.isLibraryGone)
        ready.device.account.replaceKit()
        assertTrue(ready.device.state.hasUnsavedKit)
        ready.device.saveKit()
        assertEquals(CloudKitStatus.VERIFIED, ready.device.state.kit)
        ready.device.account.signOut()
    }

    /** Nobody has to try to save it first. The answer has to be there, though, and of now. */
    @Test fun aKitCountsUntilTheServerSaysThatItIsReplaced() = cloudTest { fake ->
        val ready = ready(fake)
        val other = fake.newLibrary(ready.account)
        ready.device.choice = { _, _ -> other }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { ready.device.account.changeLibrary(ready.device.chooser) }
        secondDevice(fake, ready).also {
            it.account.replaceKit()
            it.saveKit()
        }
        for (fault in listOf(Fault.LostRequest, Fault.Refuse(404, "not_found"), Fault.Refuse(503, null))) {
            fake.plan(fault, "GET recovery-envelope", 4)
            assertProblem(CloudProblem.KIT_NOT_SAVED) { ready.device.account.changeLibrary(ready.device.chooser) }
            fake.forgetFaults()
        }
        ready.device.account.changeLibrary(ready.device.chooser)
        assertEquals(other, ready.device.state.library?.id)
    }

    // A new account

    /** Refused before, or not at all: whatever happens after the server has made it. */
    @Test fun aNewAccountIsNotRefusedOnceItExists() = cloudTest { fake ->
        val ready = ready(fake)
        secondDevice(fake, ready).also {
            it.account.replaceKit()
            it.saveKit()
        }
        ready.device.choice = { _, options -> options.single().id }
        fake.plan(Fault.Before { fake.plan(Fault.LostRequest, "GET recovery-envelope", 4) }, "POST accounts")
        val signIn = ready.device.account.createAccount(ready.device.chooser)
        assertNotNull(signIn.newAccountKey)
        assertEquals(1, fake.count("POST accounts"))
        assertNotEquals(ready.library, ready.device.state.library?.id)
    }

    // The account key

    @Test fun anAccountKeyIsUnsavedUntilTheUserSaysOtherwise() = cloudTest { fake ->
        val device = CloudDevice(fake)
        device.choice = { _, options -> options.first().id }
        val key = device.account.createAccount(device.chooser).newAccountKey!!
        assertTrue(device.state.isAccountKeyUnsaved)
        // Neither time, nor a renewed session, nor showing it changes that.
        fake.skewSeconds += 1_000
        device.relaunch()
        device.account.refreshKitStatus()
        assertEquals(1, fake.count("POST refresh"))
        assertEquals(key.canonical, device.account.revealAccountKey()?.canonical)
        assertTrue(device.state.isAccountKeyUnsaved)
        device.account.confirmAccountKey()
        assertFalse(device.state.isAccountKeyUnsaved)
        device.relaunch()
        device.account.refresh()
        assertFalse(device.state.isAccountKeyUnsaved)
        assertTrue(device.state.hasAccountKey)

        val typed = CloudDevice(fake)
        typed.account.signIn(key.canonical, typed.chooser)
        assertFalse(typed.state.isAccountKeyUnsaved)
    }

    /** Another device lets this one in again. It does not send the key, and what this one knows stays. */
    @Test fun signingInByAnotherDeviceDoesNotCostAnUnsavedKey() = cloudTest { fake ->
        val first = CloudDevice(fake)
        val key = first.account.createAccount(first.chooser).newAccountKey!!
        val account = fake.accountOf(key.canonical)
        first.saveKit()
        val second = CloudDevice(fake)
        second.signIn(account)
        first.account.approve(first.account.prepareApproval(second.account.beginPairing().payload))
        assertTrue(second.account.checkPairing())

        val request = first.account.beginDeviceSignIn()
        second.account.approve(second.account.prepareApproval(request.payload))
        assertNull(first.account.awaitDeviceSignIn(first.chooser).setupFailure)
        assertEquals(key.canonical, first.account.revealAccountKey()?.canonical)
        assertTrue(first.state.isAccountKeyUnsaved)

        // To another account, though, neither the key nor the mark goes along.
        val other = ready(fake)
        val move = first.account.beginDeviceSignIn()
        other.device.account.approve(other.device.account.prepareApproval(move.payload))
        first.choice = { _, options -> options.single().id }
        first.account.awaitDeviceSignIn(first.chooser)
        assertNull(first.account.revealAccountKey())
        assertFalse(first.state.isAccountKeyUnsaved)
    }

    // A clock that is wrong

    @Test fun aWrongClockIsSaidAndNothingIsReplaced() = cloudTest { fake ->
        val ready = ready(fake)
        ready.device.saveKit()
        for (error in listOf(-31L, -4_000L, 301L, 40_000L)) {
            ready.device.clockError = error
            assertProblem(CloudProblem.CLOCK_WRONG) { ready.device.account.replaceKit() }
            assertEquals(1, fake.recoveryVersion(ready.library), "$error")
        }
        assertEquals(0, fake.count("PUT recovery-envelope"))
        ready.device.clockError = -29
        ready.device.account.replaceKit()
        ready.device.saveKit()
        assertEquals(2, fake.recoveryVersion(ready.library))
    }

    @Test fun aWrongClockIsSaidWhereDevicesAreLetIn() = cloudTest { fake ->
        val ready = ready(fake)
        val new = CloudDevice(fake)
        new.signIn(ready.account)
        val invitation = new.account.beginPairing()
        ready.device.clockError = -60
        val approval = ready.device.account.prepareApproval(invitation.payload)
        assertProblem(CloudProblem.CLOCK_WRONG) { ready.device.account.approve(approval) }
        assertEquals(0, fake.count("PUT approval"))
        // Fast or slow, the invitation looks out of date before anything is asked.
        for (error in listOf(-400L, 400L)) {
            ready.device.clockError = error
            assertProblem(CloudProblem.CLOCK_WRONG) { ready.device.account.prepareApproval(invitation.payload) }
        }
        val asking = CloudDevice(fake)
        val request = asking.account.beginDeviceSignIn()
        ready.device.clockError = -40
        assertProblem(CloudProblem.CLOCK_WRONG) { ready.device.account.prepareApproval(request.payload) }
        // The user has set the clock, and what was begun goes on.
        ready.device.clockError = 0
        ready.device.account.approve(ready.device.account.prepareApproval(invitation.payload))
        assertTrue(new.account.checkPairing())

        val slow = CloudDevice(fake)
        slow.clockError = -400
        assertProblem(CloudProblem.CLOCK_WRONG) { slow.account.beginDeviceSignIn() }
        slow.signIn(ready.account)
        assertProblem(CloudProblem.CLOCK_WRONG) { slow.account.beginPairing() }
        slow.clockError = 0
        assertEquals(CloudStage.KEY_REQUIRED, slow.state.stage)
        slow.account.beginPairing()
    }

    /** What is really over is over, by both clocks; and without an answer nobody blames the clock. */
    @Test fun anInvitationThatIsOverIsNotBlamedOnTheClock() = cloudTest { fake ->
        val ready = ready(fake)
        val new = CloudDevice(fake)
        new.signIn(ready.account)
        val invitation = new.account.beginPairing()
        ready.device.clockError = 400
        fake.plan(Fault.LostRequest, "GET snippets-sync", 4)
        assertProblem(CloudProblem.PAIRING_EXPIRED) { ready.device.account.prepareApproval(invitation.payload) }
        fake.forgetFaults()
        ready.device.clockError = 0
        fake.skewSeconds += 400
        assertProblem(CloudProblem.PAIRING_EXPIRED) { ready.device.account.prepareApproval(invitation.payload) }
        val asked = fake.calls.size
        assertProblem(CloudProblem.PAIRING_MISSING) { ready.device.account.prepareApproval("https://example.com") }
        assertEquals(asked, fake.calls.size)
    }

    // Memory

    @Test fun theEncodedStateIsWipedAfterEveryAttemptToSaveIt() = cloudTest { fake ->
        val seen = ArrayList<ByteArray>()
        val lengths = ArrayList<Int>()
        var isFull = false
        val secrets = object : CloudSecretStore {
            private val inner = CloudSecretStore.InMemory()
            override fun load(name: String) = inner.load(name)
            override fun delete(name: String) = inner.delete(name)
            override fun store(name: String, secret: ByteArray) {
                lengths += secret.count { it != 0.toByte() }
                seen += secret
                if (isFull) throw IOException("the disk is full")
                inner.store(name, secret)
            }
        }
        val store = CloudStateStore(secrets, fake.origin, Dispatchers.IO)
        val session = CloudSession(CloudTokens("a".repeat(40), "r".repeat(40)), UUID.randomUUID(), 1_000, null)
        store.update { it.copy(session = session) }
        isFull = true
        assertProblem(CloudProblem.STORAGE_UNAVAILABLE) { store.update { it.copy(session = null) } }
        assertEquals(2, seen.size)
        assertTrue(lengths.all { it > 100 })
        assertTrue(seen.all { data -> data.all { it == 0.toByte() } })
        assertEquals(session.accountId, CloudStateStore(secrets, fake.origin, Dispatchers.IO).current().session?.accountId)
    }
}
