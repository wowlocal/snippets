package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.Trouble
import com.khm.snippets.core.cloud.testing.cloudTest
import com.khm.snippets.core.cloud.testing.eventually
import org.junit.Test
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Every operation, with one thing going wrong at every step in turn: the process dies, the
 * connection breaks or the storage refuses, before and after each write and each request. The user
 * then does what the screens offer until it has worked, and everything has to be as if nothing had
 * happened: one library, one key, no envelope that nobody can open, no sign-in left behind.
 */
class CloudAccountCrashTest {

    private class Scene(val fake: FakeCloudServer, val trouble: Trouble, val label: String) {
        val device = CloudDevice(fake, trouble)

        fun start() {
            fake.breaksAt = trouble::onRequest
            trouble.isArmed = true
        }

        /** Everything has been tried once; what follows only looks at the result. */
        suspend fun rest() {
            trouble.disarm()
            fake.breaksAt = { _, _ -> false }
            // Old sign-ins are ended in the background: the process may have died of that after the user was through.
            if (trouble.isDead) {
                device.relaunch()
                device.account.refresh()
            }
        }

        /** The grant whose answer never arrived: nobody can revoke it, it ends by itself. */
        val lostGrants: Int get() = LOST_GRANTS.count(trouble::hasLostAnswerOf)
    }

    /** Runs [scene] once for every step there is, for each kind of trouble. */
    private fun atEveryStep(least: Int, scene: suspend Scene.() -> Unit) {
        for (kind in Trouble.Kind.entries) {
            var step = 0
            while (true) {
                step += 1
                val trouble = Trouble(kind, step)
                val label = "$kind at step $step"
                try {
                    cloudTest { fake -> Scene(fake, trouble, label).scene() }
                } catch (failure: Throwable) {
                    throw AssertionError("$label, ${trouble.struck}", failure)
                }
                if (!trouble.hasHappened) break
            }
            if (kind == Trouble.Kind.DEATH) assertTrue(step > least, "only $step steps")
        }
    }

    private suspend fun ready(fake: FakeCloudServer): Pair<CloudDevice, FakeCloudServer.Account> {
        val device = CloudDevice(fake)
        val key = device.account.createAccount(device.chooser).newAccountKey!!
        return device to fake.accountOf(key.canonical)
    }

    /** What the screens offer to a device that knows [account] and has or gets a key. */
    private suspend fun signedIn(scene: Scene, account: FakeCloudServer.Account, stages: Set<CloudStage>) = with(scene) {
        device.insisting({ device.state.stage in stages && !device.state.isSignInEnded }) {
            when (device.state.stage) {
                CloudStage.SIGNED_OUT -> it.signIn(account.key, device.chooser)
                CloudStage.SETUP_UNFINISHED -> if (device.state.isSignInEnded) it.signIn(account.key, device.chooser, resumesSetup = true) else it.resumeSetup()
                else -> it.signIn(account.key, device.chooser)
            }
        }
    }

    private suspend fun assertSessions(scene: Scene, account: FakeCloudServer.Account?, count: Int) {
        // By itself, or with the next thing the user does.
        scene.device.account.refresh()
        val expected = count + scene.lostGrants
        val fake = scene.fake
        try {
            eventually({ "" }) { fake.liveSessions(account) == expected }
        } catch (_: AssertionError) {
            scene.device.account.cleanUp()
            eventually({ "${fake.liveSessions(account)} sign-ins instead of $expected" }) { fake.liveSessions(account) == expected }
        }
    }

    @Test fun makingAnAccount() = atEveryStep(least = 30) {
        start()
        device.insisting({ device.state.stage == CloudStage.READY }) {
            if (device.state.stage == CloudStage.SIGNED_OUT) it.createAccount(device.chooser) else it.resumeSetup()
        }
        rest()
        val library = device.state.library!!.id
        device.assertHasKeyOf(library)
        assertEquals(1, fake.recoveryVersion(library))
        val kit = device.account.revealKit()
        assertEquals(library, CloudRecoveryKit.parse(kit.payload).spaceId)
        device.account.confirmKit(kit.code.takeLast(9))
        assertNotNull(device.account.revealAccountKey())
        assertSessions(this, null, 1)
    }

    @Test fun signingInToAnEmptyLibrary() = atEveryStep(least = 30) {
        val account = fake.account()
        val library = fake.newLibrary(account)
        start()
        signedIn(this, account, setOf(CloudStage.READY, CloudStage.KEY_REQUIRED))
        rest()
        assertEquals(CloudStage.READY, device.state.stage)
        device.assertHasKeyOf(library)
        assertEquals(1, fake.recoveryVersion(library))
        device.account.confirmKit(device.account.revealKit().code.takeLast(9))
        assertSessions(this, account, 1)
    }

    @Test fun gettingTheKeyFromAnotherDevice() = atEveryStep(least = 30) {
        val (first, account) = ready(fake)
        start()
        signedIn(this, account, setOf(CloudStage.READY, CloudStage.KEY_REQUIRED))
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        device.insisting({ device.state.stage == CloudStage.READY }) {
            val invitation = it.beginPairing()
            val breaks = fake.breaksAt
            fake.breaksAt = { _, _ -> false }
            // Perhaps the other device has answered it before.
            runCatching { first.account.approve(first.account.prepareApproval(invitation.payload)) }
            fake.breaksAt = breaks
            it.checkPairing()
        }
        rest()
        val library = fake.libraries(account).single()
        device.assertHasKeyOf(library)
        assertContentEquals(first.key(library), device.key(library))
        assertSessions(this, account, 2)
    }

    @Test fun approvingAnotherDevice() = atEveryStep(least = 15) {
        val account = fake.account()
        device.signIn(account).let { assertNull(it.setupFailure) }
        val second = CloudDevice(fake)
        second.signIn(account)
        val invitation = second.account.beginPairing()
        start()
        var isApproved = false
        device.insisting({ isApproved }) {
            // The invitation of a device that has what it asked for is over.
            val approval = device.state.approval ?: try {
                it.prepareApproval(invitation.payload)
            } catch (failure: CloudAccountFailure) {
                if (failure.problem != CloudProblem.PAIRING_MISSING) throw failure
                null
            }
            if (approval != null) it.approve(approval)
            isApproved = true
        }
        assertNull(device.state.approval)
        rest()
        assertTrue(second.account.checkPairing())
        second.assertHasKeyOf(fake.libraries(account).single())
    }

    @Test fun openingTheLibraryWithTheKit() = atEveryStep(least = 20) {
        val (first, account) = ready(fake)
        val kit = first.account.revealKit()
        start()
        signedIn(this, account, setOf(CloudStage.READY, CloudStage.KEY_REQUIRED))
        device.insisting({ device.state.stage == CloudStage.READY }) { it.restore(kit.code) }
        rest()
        device.assertHasKeyOf(fake.libraries(account).single())
        assertSessions(this, account, 2)
    }

    @Test fun beingSignedInByAnotherDevice() = atEveryStep(least = 25) {
        val (first, account) = ready(fake)
        start()
        val approved = HashSet<String>()
        device.insisting({ device.state.stage == CloudStage.READY }) {
            when (device.state.stage) {
                CloudStage.SIGNED_OUT -> {
                    val request = it.beginDeviceSignIn()
                    if (approved.add(request.payload)) {
                        val breaks = fake.breaksAt
                        fake.breaksAt = { _, _ -> false }
                        first.account.approve(first.account.prepareApproval(request.payload))
                        fake.breaksAt = breaks
                    }
                    it.awaitDeviceSignIn(device.chooser)
                }
                CloudStage.SETUP_UNFINISHED -> it.resumeSetup()
                CloudStage.WAITING_FOR_APPROVAL -> it.checkPairing()
                else -> throw AssertionError("${device.state}")
            }
        }
        rest()
        device.assertHasKeyOf(fake.libraries(account).single())
        // The lost answer of a claim is made good by the next one, which ends the grant before.
        assertSessions(this, account, 2)
    }

    @Test fun signingInAnotherDevice() = atEveryStep(least = 20) {
        val account = fake.account()
        device.signIn(account)
        val new = CloudDevice(fake)
        val request = new.account.beginDeviceSignIn()
        start()
        var isApproved = false
        device.insisting({ isApproved }) {
            val again = device.state.approval
            try {
                it.approve(again ?: it.prepareApproval(request.payload))
            } catch (failure: CloudAccountFailure) {
                // It was let in before the process died, and nobody was told.
                if (again != null || failure.problem != CloudProblem.DEVICE_SIGN_IN_REJECTED) throw failure
            }
            isApproved = true
        }
        assertNull(device.state.approval)
        rest()
        assertNull(new.account.awaitDeviceSignIn(new.chooser).setupFailure)
        new.assertHasKeyOf(fake.libraries(account).single())
        assertEquals(2, fake.liveSessions(account))
    }

    @Test fun replacingTheKit() = atEveryStep(least = 15) {
        val account = fake.account()
        device.signIn(account)
        val library = fake.libraries(account).single()
        val old = device.account.revealKit()
        device.account.confirmKit(old.code.takeLast(9))
        start()
        device.insisting({ device.state.kit == CloudKitStatus.VERIFIED && fake.recoveryVersion(library)!! > 1 }) {
            if (device.state.kit != CloudKitStatus.REPLACEMENT_NOT_SAVED && fake.recoveryVersion(library) == 1) it.replaceKit()
            val kit = try {
                it.revealKit()
            } catch (failure: CloudAccountFailure) {
                if (failure.problem != CloudProblem.KIT_UNCONFIRMED) {
                    if (failure.problem == CloudProblem.KIT_NOT_SAVED) it.refreshKitStatus()
                    throw failure
                }
                it.replaceKit()
                it.revealKit()
            }
            it.confirmKit(kit.code.takeLast(9))
        }
        rest()
        // Sent once, however often it was tried.
        assertEquals(2, fake.recoveryVersion(library))
        device.assertHasKeyOf(library)
        device.account.signOut()
    }

    @Test fun usingAnotherAccount() = atEveryStep(least = 30) {
        val old = fake.account()
        device.signIn(old)
        device.saveKit()
        val new = fake.account()
        val library: UUID = fake.newLibrary(new)
        device.choice = { _, options -> options.single().id }
        start()
        device.insisting({ device.state.accountId == CloudDisplayIds.account(new.id) && device.state.stage == CloudStage.READY }) {
            if (device.state.stage == CloudStage.SETUP_UNFINISHED) it.resumeSetup() else it.signIn(new.key, device.chooser)
        }
        rest()
        device.assertHasKeyOf(library)
        assertSessions(this, new, 1)
        // The one before is ended by the same cleaning up, or already is.
        device.account.cleanUp()
        assertEquals(0, fake.liveSessions(old))
    }

    /** The key slot has another library's key by now, and only what is left of the replacement opens this one. */
    @Test fun goingBackToALibraryWhoseKitWasBeingReplaced() = atEveryStep(least = 10) {
        val account = fake.account()
        device.signIn(account)
        device.saveKit()
        val library = fake.libraries(account).single()
        fake.plan(FakeCloudServer.Fault.LostAnswer, "PUT recovery-envelope")
        assertTrue(runCatching { device.account.replaceKit() }.isFailure)
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        device.account.changeLibrary(device.chooser)
        device.saveKit()
        assertNull(device.key(library))
        device.choice = { _, _ -> library }
        start()
        device.insisting({ device.state.library?.id == library && device.state.stage == CloudStage.READY }) {
            if (device.state.library?.id == library) it.resumeSetup() else it.changeLibrary(device.chooser)
        }
        rest()
        device.assertHasKeyOf(library)
        try {
            device.saveKit()
        } catch (failure: CloudAccountFailure) {
            // The process died before it knew that the replacement had arrived. The same button finds out.
            if (failure.problem != CloudProblem.KIT_UNCONFIRMED) throw failure
            device.account.replaceKit()
            device.saveKit()
        }
        assertEquals(2, fake.recoveryVersion(library))
        device.account.signOut()
    }

    /** The invitation stays the same one, whatever happens to the sign-in meanwhile. */
    @Test fun signingInAgainWhileWaitingForAnotherDevice() = atEveryStep(least = 15) {
        val (first, account) = ready(fake)
        device.signIn(account)
        val invitation = device.account.beginPairing()
        fake.endSessions(account)
        first.signIn(account)
        assertTrue(runCatching { device.account.checkPairing() }.isFailure)
        start()
        signedIn(this, account, setOf(CloudStage.WAITING_FOR_APPROVAL))
        rest()
        assertEquals(invitation.payload, device.account.beginPairing().payload)
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(device.account.checkPairing())
        device.assertHasKeyOf(fake.libraries(account).single())
    }

    @Test fun signingOut() = atEveryStep(least = 10) {
        val account = fake.account()
        device.signIn(account)
        device.saveKit()
        start()
        device.insisting({ device.state.stage == CloudStage.SIGNED_OUT }) { it.signOut() }
        rest()
        assertEquals(emptySet(), device.storage.names)
        assertEquals(0, fake.liveSessions(account))
        assertEquals(1, fake.recoveryVersion(fake.libraries(account).single()))
    }

    @Test fun renewingTheSignIn() = atEveryStep(least = 5) {
        val account = fake.account()
        device.signIn(account)
        val library = fake.libraries(account).single()
        device.account.confirmKit(device.account.revealKit().code.takeLast(9))
        fake.skewSeconds += 1_000
        device.relaunch()
        start()
        device.insisting({ device.state.kit == CloudKitStatus.VERIFIED }) {
            if (device.state.isSignInEnded) it.signIn(account.key, device.chooser)
            it.refreshKitStatus()
        }
        rest()
        device.assertHasKeyOf(library)
        // Only a renewal that was carried out and not saved costs the sign-in.
        if (!trouble.hasLostAnswerOf("POST refresh")) assertEquals(1, fake.count("POST sign-in"))
        assertEquals(1, fake.liveSessions(account))
    }

    private companion object {
        val LOST_GRANTS = listOf("POST accounts", "POST sign-in")
    }
}
