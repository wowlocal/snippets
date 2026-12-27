package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import com.khm.snippets.core.cloud.testing.eventually
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** What a server may answer to a request for a grant, and what becomes of one that is not wanted. */
class CloudGrantTest {
    private fun FakeCloudServer.changing(operation: String, change: (JsonObject) -> Map<String, JsonElement>) {
        rewrite = { called, answer -> if (called == operation) JsonObject(change(answer)) else answer }
    }

    private suspend fun signedIn(fake: FakeCloudServer): Triple<CloudDevice, FakeCloudServer.Account, UUID> {
        val account = fake.account()
        val device = CloudDevice(fake)
        assertNull(device.signIn(account).setupFailure)
        return Triple(device, account, fake.libraries(account).single())
    }

    @Test fun refreshRejectsAccountSubstitution() = cloudTest { fake ->
        val (device, account, _) = signedIn(fake)
        val stranger = fake.account()
        fake.skewSeconds += 1_000
        fake.changing("POST refresh") { it + ("account" to JsonObject(mapOf("id" to JsonPrimitive(stranger.id.toString())))) }
        assertProblem(CloudProblem.INVALID_ANSWER) { device.account.replaceKit() }
        fake.rewrite = { _, answer -> answer }
        assertEquals(CloudDisplayIds.account(account.id), device.state.accountId)
        device.account.cleanUp()
        assertEquals(0, fake.liveSessions())
        // The refresh token is used up, so the user has to sign in again.
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.replaceKit() }
    }

    @Test fun refreshRejectsATokenThatIsNotNew() = cloudTest { fake ->
        val (device, _, _) = signedIn(fake)
        val first = fake.secrets.toList()
        fake.skewSeconds += 1_000
        val oldRefresh = first.last { it.startsWith("sn_r_") }
        fake.changing("POST refresh") { it + ("refresh_token" to JsonPrimitive(oldRefresh)) }
        assertProblem(CloudProblem.INVALID_ANSWER) { device.account.replaceKit() }
    }

    @Test fun oneSecondAccessTokenLifetimeIsAccepted() = cloudTest { fake ->
        val account = fake.account()
        val device = CloudDevice(fake)
        fake.rewrite = { _, answer -> if ("expires_in" in answer) JsonObject(answer + ("expires_in" to JsonPrimitive(1))) else answer }
        assertNull(device.signIn(account).setupFailure)
        assertEquals(CloudStage.READY, device.state.stage)
    }

    @Test fun malformedCreatedKeyOrAccountIsJournaledBeforeFailureAndRevoked() = cloudTest { fake ->
        val device = CloudDevice(fake)
        val changes = listOf<(JsonObject) -> Map<String, JsonElement>>(
            { it + ("accountKey" to JsonPrimitive("0".repeat(28))) },
            { it - "accountKey" },
            { answer -> answer + ("session" to JsonObject(answer.getValue("session").jsonObject + ("account" to JsonObject(emptyMap())))) },
        )
        for (change in changes) {
            fake.changing("POST accounts", change)
            assertProblem(CloudProblem.INVALID_ANSWER) { device.account.createAccount(device.chooser) }
            eventually({ "the grant is still alive" }) { fake.liveSessions() == 0 }
        }
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
    }

    @Test fun cancellationWhileTheServerAnswersRetiresTheGrant() = cloudTest { fake ->
        val account = fake.account()
        val device = CloudDevice(fake)
        val hold = Fault.Hold()
        fake.plan(hold, "POST sign-in")
        coroutineScope {
            val job = launch { device.signIn(account) }
            while (hold.reached.count > 0) delay(5)
            job.cancel()
            hold.release()
            job.join()
        }
        eventually({ "the grant is still alive" }) { fake.count("POST revoke") == 1 && fake.liveSessions() == 0 }
        device.account.refresh()
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        assertEquals(0, fake.count("GET spaces"))
    }

    @Test fun signingInWaitsForTheRevocationOfWhatWasAbandoned() = cloudTest { fake ->
        val account = fake.account()
        val device = CloudDevice(fake)
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "POST revoke", times = 2)
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET spaces")
        assertProblem(CloudProblem.UNAVAILABLE) { device.signIn(account) }
        eventually({ "no attempt to revoke" }) { fake.count("POST revoke") == 1 }
        assertProblem(CloudProblem.CLEANUP_REQUIRED) { device.signIn(account) }
        assertEquals(1, fake.count("POST sign-in"))
        assertNull(device.signIn(account).setupFailure)
        assertEquals(1, fake.liveSessions(account))
    }

    // Claims

    private fun FakeCloudServer.approved(device: CloudDevice, payload: String): suspend () -> Unit =
        { device.account.approve(device.account.prepareApproval(payload)) }

    @Test fun claimShapesAreExactAndAnApprovedGrantIsJournaledBeforeItsShapeIsChecked() = cloudTest { fake ->
        val (first, account, _) = signedIn(fake)
        val new = CloudDevice(fake)
        new.account.beginDeviceSignIn()
        fake.changing("POST claim") { it + ("extra" to JsonPrimitive(1)) }
        assertProblem(CloudProblem.INVALID_ANSWER) { new.account.awaitDeviceSignIn(new.chooser) }
        val request = new.account.beginDeviceSignIn()
        fake.approved(first, request.payload)()
        assertProblem(CloudProblem.INVALID_ANSWER) { new.account.awaitDeviceSignIn(new.chooser) }
        eventually({ "the grant is still alive" }) { fake.liveSessions(account) == 1 }
        assertEquals(CloudStage.SIGNED_OUT, new.state.stage)
    }

    @Test fun missingLibraryOrForeignPairingFailsClosedAndRetiresTheGrant() = cloudTest { fake ->
        val (first, account, _) = signedIn(fake)
        for ((member, problem) in listOf("spaceId" to CloudProblem.DEVICE_SIGN_IN_LIBRARY_MISSING, "pairingId" to CloudProblem.REFUSED)) {
            val new = CloudDevice(fake)
            fake.approved(first, new.account.beginDeviceSignIn().payload)()
            fake.changing("POST claim") { it + (member to JsonPrimitive(UUID.randomUUID().toString())) }
            assertProblem(problem) { new.account.awaitDeviceSignIn(new.chooser) }
            assertEquals(CloudStage.SIGNED_OUT, new.state.stage)
            eventually({ "the grant is still alive" }) { fake.liveSessions(account) == 1 }
        }
        // The pairing of somebody else, which this device could not even open.
        val other = CloudDevice(fake)
        other.account.beginDeviceSignIn().let { fake.approved(first, it.payload)() }
        val pairing = fake.calls.last { it.operation == "POST approval" }.body!!.getValue("pairingId")
        fake.rewrite = { _, answer -> answer }
        val new = CloudDevice(fake)
        fake.approved(first, new.account.beginDeviceSignIn().payload)()
        fake.changing("POST claim") { it + ("pairingId" to pairing) }
        assertProblem(CloudProblem.INVALID_ANSWER) { new.account.awaitDeviceSignIn(new.chooser) }
        assertEquals(CloudStage.SIGNED_OUT, new.state.stage)
    }

    @Test fun interruptedApprovalRetriesTheBindingWithoutASecondPairing() = cloudTest { fake ->
        val (first, _, library) = signedIn(fake)
        val new = CloudDevice(fake)
        val approval = first.account.prepareApproval(new.account.beginDeviceSignIn().payload)
        val waits = ArrayList<Long>()
        first.onPause = { waits.add(it) }
        fake.breaksAt = { operation, isCarriedOut -> operation == "POST approval" && !isCarriedOut }
        assertProblem(CloudProblem.UNAVAILABLE) { first.account.approve(approval) }
        assertEquals(listOf<Long>(1_000, 2_000, 4_000), waits)
        assertEquals(approval, first.state.approval)
        fake.breaksAt = { _, _ -> false }
        first.relaunch()
        first.account.refresh()
        first.account.approve(assertNotNull(first.state.approval))
        assertEquals(1, fake.pairings(library))
        assertNull(new.account.awaitDeviceSignIn(new.chooser).setupFailure)
        assertEquals(CloudStage.READY, new.state.stage)
    }

    @Test fun mismatchedPairingTagIsNeverApproved() = cloudTest { fake ->
        val (first, _, _) = signedIn(fake)
        val new = CloudDevice(fake)
        val approval = first.account.prepareApproval(new.account.beginDeviceSignIn().payload)
        fake.changing("POST pairings") { answer ->
            answer + ("pairing" to JsonObject(answer.getValue("pairing").jsonObject + ("authenticationTag" to JsonPrimitive("ABCDEFGH"))))
        }
        assertProblem(CloudProblem.INVALID_ANSWER) { first.account.approve(approval) }
        assertEquals(0, fake.count("PUT approval"))
        assertEquals(0, fake.count("POST approval"))
    }

    // The data plane

    @Test fun syncGetsATokenOnlyForItsLibraryAndOnlyAfterTheSetup() = cloudTest { fake ->
        val (device, account, library) = signedIn(fake)
        val address = CloudLibraryAddress(fake.origin, fake.instance, library)
        val access = device.account.syncAccess(address).http
        assertEquals(200, access.send("GET", "v2/spaces/$library", maximumBytes = 65_536).status)
        assertProblem(CloudProblem.LIBRARY_SELECTION_REQUIRED) { device.account.syncAccess(address.copy(spaceId = UUID.randomUUID())) }

        device.saveKit()
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET recovery-envelope")
        assertProblem(CloudProblem.UNAVAILABLE) { device.account.changeLibrary(device.chooser) }
        val asked = fake.calls.size
        // An engine that still runs with the library before can no longer talk to anybody.
        kotlin.test.assertFailsWith<CloudFailure.SignInRequired> { access.send("GET", "v2/spaces/$library", maximumBytes = 65_536) }
        assertProblem(CloudProblem.SETUP_INCOMPLETE) { device.account.syncAccess(address.copy(spaceId = other)) }
        assertEquals(asked, fake.calls.size)
        device.account.resumeSetup()
        assertEquals(other, device.state.library?.id)
        assertTrue(device.state.stage == CloudStage.READY)
        kotlin.test.assertFailsWith<CloudFailure.SignInRequired> { access.send("GET", "v2/spaces/$library", maximumBytes = 65_536) }
        device.saveKit()
        device.account.signOut()
        assertFalse(fake.liveSessions(account) > 0)
    }

    @Test fun anotherMembershipOfTheLibraryIsForTheUserToReview() = cloudTest { fake ->
        val (device, account, library) = signedIn(fake)
        fake.rebind(library, account)
        assertProblem(CloudProblem.SCOPE_REVIEW_REQUIRED) { device.account.replaceKit() }
        assertNull(device.signIn(account).setupFailure)
        device.account.replaceKit()
    }
}
