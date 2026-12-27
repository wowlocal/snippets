package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Second review: whether a rule that protects the only key can also be satisfied, or else be overruled. */
class CloudLeavingReviewTest {

    private suspend fun ready(fake: FakeCloudServer): Pair<CloudDevice, FakeCloudServer.Account> {
        val account = fake.account()
        fake.newLibrary(account)
        val device = CloudDevice(fake)
        assertNull(device.signIn(account).setupFailure)
        return device to account
    }

    /** Whether the user can leave: the problems for which the screens offer to disconnect all the same. */
    private suspend fun leave(device: CloudDevice) {
        val offered = setOf(CloudProblem.KIT_NOT_SAVED, CloudProblem.KIT_CHANGED, CloudProblem.LIBRARY_UNFINISHED, CloudProblem.SIGN_IN_REQUIRED)
        try {
            device.account.checkSignOut()
            device.account.signOut()
        } catch (failure: CloudAccountFailure) {
            assertTrue(failure.problem in offered, "refused with ${failure.problem} and no way out")
            device.account.signOut(acceptsLoss = true)
        }
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
    }

    /** Somebody took the membership away, or the library was deleted: the server will never confirm the kit again. */
    @Test fun aDeviceWhoseMembershipIsOverCanDisconnect() = cloudTest { fake ->
        val (device, account) = ready(fake)
        device.saveKit()
        fake.setRole(fake.libraries(account).single(), account, null)
        leave(device)
    }

    @Test fun aDeviceWhoseMembershipEndedDuringTheSetupCanDisconnect() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
        fake.setRole(library, account, null)
        leave(device)
    }

    /** Another device has made and saved a kit since, so nothing depends on this one's. */
    @Test fun aKitThatWasReplacedElsewhereDoesNotHoldTheDevice() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        first.account.approve(first.account.prepareApproval(second.account.beginPairing().payload))
        assertTrue(second.account.checkPairing())
        second.account.replaceKit()
        second.saveKit()

        assertProblem(CloudProblem.KIT_CHANGED) { first.saveKit() }
        val other = fake.newLibrary(account)
        first.choice = { _, _ -> other }
        // Without making a third kit, which would end the good one of the second device.
        first.account.changeLibrary(first.chooser)
        assertEquals(other, first.state.library?.id)
    }

    /** The rule is known before the server is asked for an account nobody will ever get the key of. */
    @Test fun noAccountIsMadeForADeviceThatMayNotChangeItsLibrary() = cloudTest { fake ->
        val (device, _) = ready(fake)
        device.choice = { _, options -> options.single().id }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.createAccount(device.chooser) }
        assertEquals(0, fake.count("POST accounts"), fake.operations().toString())
    }

    /**
     * The request for the replacement may still arrive when the user is back in the library. The kit
     * it carries is kept until the server has either this one or a later one.
     */
    @Test fun aReplacementThatMayStillArriveIsNotForgotten() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        device.signIn(account)
        val old = device.account.revealKit()
        device.saveKit()
        fake.plan(Fault.LostRequest, "PUT recovery-envelope")
        assertProblem(CloudProblem.UNAVAILABLE) { device.account.replaceKit() }
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        device.account.changeLibrary(device.chooser)
        device.saveKit()

        device.choice = { _, _ -> library }
        device.account.changeLibrary(device.chooser)
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        assertTrue(device.state.hasUnsavedKit)
        device.account.restore(old.code)
        assertEquals(CloudKitStatus.REPLACEMENT_NOT_SAVED, device.state.kit)
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.checkSignOut() }
        device.account.replaceKit()
        device.saveKit()
        device.account.signOut()
    }
}
