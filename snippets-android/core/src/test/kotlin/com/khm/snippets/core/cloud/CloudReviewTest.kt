package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.VaultAuthenticationResult
import java.util.Base64
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.Test

/** Findings of the review of the Snippets Cloud account. Each says what should happen, and once did not. */
class CloudReviewTest {

    private suspend fun ready(fake: FakeCloudServer): Triple<CloudDevice, FakeCloudServer.Account, UUID> {
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        assertNull(device.signIn(account).setupFailure)
        assertEquals(CloudStage.READY, device.state.stage)
        return Triple(device, account, library)
    }

    /** Nobody but this device ever had the key, and the kit that was saved no longer works. */
    @Test fun changingTheLibraryDoesNotLoseTheOnlyKeyAndTheOnlyKit() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        device.account.confirmKit(device.account.revealKit().code.takeLast(9))
        device.account.replaceKit()
        // Signing out is refused here, for this reason.
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.signOut() }

        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        runCatching { device.account.changeLibrary(device.chooser) }
        device.choice = { _, _ -> library }
        runCatching { device.account.changeLibrary(device.chooser) }
        assertTrue(device.key(library) != null || device.state.hasUnsavedKit, "nothing opens the library any more: ${device.state}")
    }

    /** The key slot was taken by the other library, and what is left of the replacement needs that key. */
    @Test fun anUnfinishedReplacementDoesNotLockTheLibraryAfterUsingAnotherOne() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        val kit = device.account.revealKit()
        device.account.confirmKit(kit.code.takeLast(9))
        // Never carried out: the saved kit still works.
        fake.plan(Fault.LostRequest, "PUT recovery-envelope")
        assertProblem(CloudProblem.UNAVAILABLE) { device.account.replaceKit() }
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        device.account.changeLibrary(device.chooser)
        device.choice = { _, _ -> library }

        val change = runCatching { device.account.changeLibrary(device.chooser) }.exceptionOrNull()
        val resume = runCatching { device.account.resumeSetup() }.exceptionOrNull()
        val restore = runCatching { device.account.restore(kit.code) }.exceptionOrNull()
        val leave = if (device.state.stage == CloudStage.READY) null else runCatching { device.account.signOut() }.exceptionOrNull()
        assertEquals(CloudStage.READY, device.state.stage, "change: $change, resume: $resume, restore: $restore, sign out: $leave")
    }

    /** The invitation is still shown on this device, and nobody has answered it yet. */
    @Test fun signingInAgainWhileWaitingForAnotherDeviceGoesOnWaiting() = cloudTest { fake ->
        val (first, account, _) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        val invitation = second.account.beginPairing()
        fake.endSessions(account)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { second.account.checkPairing() }

        assertNull(second.signIn(account).setupFailure)
        assertEquals(CloudStage.WAITING_FOR_APPROVAL, second.state.stage)
        first.signIn(account)
        first.account.approve(first.account.prepareApproval(invitation.payload))
        assertTrue(second.account.checkPairing())
    }

    /** The user reads the prompt and thinks about it for longer than the invitation lasts. */
    @Test fun anInvitationThatExpiresWhileTheOwnerIsAskedIsAnOrdinaryProblem() = cloudTest { fake ->
        val (first, account, _) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        suspend fun approveTooLate(payload: String, problem: CloudProblem) {
            val approval = first.account.prepareApproval(payload)
            val prompt = CompletableDeferred<VaultAuthenticationResult>()
            val shown = CompletableDeferred<Unit>()
            first.owner.gate = prompt
            first.owner.started = shown
            coroutineScope {
                val approving = async { runCatching { first.account.approve(approval) } }
                shown.await()
                fake.skewSeconds += 700
                prompt.complete(VaultAuthenticationResult.SUCCESS)
                val failure = assertNotNull(approving.await().exceptionOrNull())
                assertEquals(problem, (failure as? CloudAccountFailure)?.problem, "$failure")
            }
        }
        approveTooLate(second.account.beginPairing().payload, CloudProblem.PAIRING_EXPIRED)
        approveTooLate(CloudDevice(fake).account.beginDeviceSignIn().payload, CloudProblem.DEVICE_SIGN_IN_EXPIRED)
    }

    /** The library has got its key, only the answer was lost. Signing in again would find it. */
    @Test fun signingOutAfterTheSignInEndedDoesNotLoseTheOnlyKeyOfTheLibrary() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        assertNotNull(fake.authority(library))
        fake.endSessions(account)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.resumeSetup() }

        runCatching { device.account.signOut() }
        device.signIn(account)
        assertEquals(CloudStage.READY, device.state.stage, "the library has a key, and nobody has it")
    }

    /** What is kept for the library before is kept because it may be its only key. */
    @Test fun signingOutDoesNotLoseTheOnlyKeyOfTheLibraryBefore() = cloudTest { fake ->
        val (_, other, _) = ready(fake)
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        assertNotNull(fake.authority(library))
        device.choice = { _, options -> options.single().id }
        device.signIn(other)

        runCatching { device.account.signOut() }
        device.signIn(account)
        assertEquals(CloudStage.READY, device.state.stage, "the library has a key, and nobody has it")
    }

    /** `awaitDeviceSignIn` says that it goes on through a bad connection. */
    @Test fun waitingForAnotherDeviceOutlastsAConnectionThatBreaksAfterTheClaim() = cloudTest { fake ->
        val (first, _, _) = ready(fake)
        val new = CloudDevice(fake)
        first.account.approve(first.account.prepareApproval(new.account.beginDeviceSignIn().payload))
        // Claimed, and then nothing gets through for a while, not even giving the grant back.
        var isOffline = false
        fake.breaksAt = { operation, isCarriedOut ->
            if (operation == "POST claim" && isCarriedOut) false.also { isOffline = true } else isOffline
        }
        var waits = 0
        new.onPause = { if (++waits == 2) { fake.breaksAt = { _, _ -> false } } }
        assertNull(new.account.awaitDeviceSignIn(new.chooser).setupFailure)
        assertEquals(CloudStage.READY, new.state.stage)
    }

    /** This device had begun to set the library up, another one was faster and then let it in. */
    @Test fun aKitIsReplacedAlsoWhereAnotherDeviceHadSetUpTheLibrary() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val slow = CloudDevice(fake)
        fake.plan(Fault.LostRequest, "POST key-bootstrap")
        assertNotNull(slow.signIn(account).setupFailure)
        val fast = CloudDevice(fake)
        assertNull(fast.signIn(account).setupFailure)
        fast.account.approve(fast.account.prepareApproval(slow.account.beginDeviceSignIn().payload))
        assertNull(slow.account.awaitDeviceSignIn(slow.chooser).setupFailure)
        slow.assertHasKeyOf(library)
        // The kit it had begun with opens nothing, so it is not offered to be saved.
        assertProblem(CloudProblem.KIT_NOT_SAVED) { slow.account.revealKit() }

        slow.account.replaceKit()
        assertEquals(2, fake.recoveryVersion(library), "it said that the kit was replaced")
    }

    /**
     * A new grant is written down as one to revoke before it becomes the sign-in. The cleaning up
     * after a renewal of the old sign-in, which runs beside it, must not take it at its word.
     */
    @Test fun cleaningUpBesideASignInDoesNotRevokeIt() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val storage = CloudSecretStore.InMemory()
        val hold = Fault.Hold()
        var writes = Int.MIN_VALUE
        val slow = object : CloudSecretStore by storage {
            override fun store(name: String, secret: ByteArray) {
                when (++writes) {
                    // The new grant is noted. The renewal gets its answer and waits for its turn to write.
                    1 -> { hold.release(); Thread.sleep(500) }
                    // The new grant becomes the candidate; a write takes a moment.
                    3 -> { val end = System.nanoTime() + 2_000_000_000; while (fake.count("POST revoke") == 0 && System.nanoTime() < end) Thread.sleep(5) }
                }
                storage.store(name, secret)
            }
        }
        val cloud = CloudAccount(fake.http(), slow, FakeAuthenticator(), Dispatchers.IO, fake::now) { delay(1) }
        val nobody = CloudLibraryChooser { _, _ -> throw AssertionError("nobody expected to be asked") }
        assertNull(cloud.signIn(account.key, nobody).setupFailure)
        fake.skewSeconds += 1_000
        fake.plan(hold, "POST refresh")
        val access = cloud.syncAccess(CloudLibraryAddress(fake.origin, fake.instance, library)).http
        coroutineScope {
            val round = async { runCatching { access.send("GET", "v2/spaces/$library", maximumBytes = 65_536) } }
            while (hold.reached.count > 0) delay(5)
            writes = 0
            val signIn = runCatching { cloud.signIn(account.key, nobody) }
            round.await()
            assertNull(signIn.exceptionOrNull()?.toString() ?: signIn.getOrThrow().setupFailure?.toString())
        }
        cloud.close()
    }

    // What goes with these findings

    @Test fun aFirstKitThatWasNeverSavedKeepsTheLibraryAsWell() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.changeLibrary(device.chooser) }
        val stranger = fake.account()
        fake.newLibrary(stranger)
        device.choice = { _, options -> options.single().id }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.signIn(stranger) }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.signOut() }
        assertEquals(library, device.state.library?.id)
        device.assertHasKeyOf(library)
        device.account.cleanUp()
        assertEquals(0, fake.liveSessions(stranger))
        device.saveKit()
        device.choice = { _, _ -> other }
        device.account.changeLibrary(device.chooser)
        assertEquals(other, device.state.library?.id)
    }

    /** A kit opens the library whatever becomes of the membership, and the key is still only here. */
    @Test fun aKitThatIsNotSavedStaysWithItsLibraryInANewMembership() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        val kit = device.account.revealKit()
        fake.rebind(library, account)
        assertNull(device.signIn(account).setupFailure)
        assertEquals(kit.code, device.account.revealKit().code)
        assertProblem(CloudProblem.KIT_NOT_SAVED) { device.account.signOut() }
        device.saveKit()
        device.account.signOut()
    }

    /** The replacement was stored and only its answer was lost: the saved kit is dead, and what is kept opens the library. */
    @Test fun aReplacementThatHadArrivedBringsTheKeyBack() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        val old = device.account.revealKit()
        device.saveKit()
        fake.plan(Fault.LostAnswer, "PUT recovery-envelope")
        assertProblem(CloudProblem.UNAVAILABLE) { device.account.replaceKit() }
        val other = fake.newLibrary(account)
        device.choice = { _, _ -> other }
        device.account.changeLibrary(device.chooser)
        assertNull(device.key(library))
        assertEquals(listOf(CloudUnfinishedLibrary(library, CloudDisplayIds.library(fake.instance, library))), device.state.unfinishedLibraries)
        device.saveKit()
        assertProblem(CloudProblem.LIBRARY_UNFINISHED) { device.account.signOut() }

        device.choice = { _, _ -> library }
        device.account.changeLibrary(device.chooser)
        assertEquals(CloudStage.READY, device.state.stage)
        device.assertHasKeyOf(library)
        assertEquals(CloudKitStatus.REPLACEMENT_NOT_SAVED, device.state.kit)
        val new = device.account.revealKit()
        assertTrue(new.code != old.code)
        device.saveKit()
        device.account.signOut()
        device.signIn(account)
        device.account.restore(new.code)
        device.assertHasKeyOf(library)
    }

    /** The way out for somebody who cannot get at the other library any more. */
    @Test fun whatWouldBeLostIsLostOnlyWhenTheUserSaysSo() = cloudTest { fake ->
        val (_, other, _) = ready(fake)
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        device.choice = { _, options -> options.single().id }
        device.signIn(other)
        assertEquals(listOf(library), device.state.unfinishedLibraries.map { it.id })
        assertProblem(CloudProblem.LIBRARY_UNFINISHED) { device.account.checkSignOut() }
        assertProblem(CloudProblem.LIBRARY_UNFINISHED) { device.account.signOut() }
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        device.account.signOut(acceptsLoss = true)
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        assertEquals(emptySet(), device.storage.names)
        assertEquals(1, fake.liveSessions(other))
    }

    @Test fun anotherRoleInTheSameLibraryIsTakenOver() = cloudTest { fake ->
        val (device, account, library) = ready(fake)
        fake.setRole(library, account, "writer")
        device.saveKit()
        device.choice = { _, _ -> library }
        device.account.changeLibrary(device.chooser)
        assertEquals(CloudLibraryRole.WRITER, device.state.library?.role)
        assertEquals(CloudStage.READY, device.state.stage)
        assertProblem(CloudProblem.REFUSED) { device.account.replaceKit() }
        assertEquals(1, fake.recoveryVersion(library))
    }

    @Test fun oneAnswerThatDoesNotFitDoesNotCostTheKit() = cloudTest { fake ->
        val (device, _, _) = ready(fake)
        val kit = device.account.revealKit()
        fake.rewrite = { operation, answer -> if (operation == "GET recovery-envelope") JsonObject(answer + ("recovery" to envelopeWith(answer, ByteArray(80)))) else answer }
        assertProblem(CloudProblem.KIT_CHANGED) { device.saveKit() }
        fake.rewrite = { _, answer -> answer }
        assertEquals(kit.code, device.account.revealKit().code)
        device.saveKit()
        assertEquals(CloudKitStatus.VERIFIED, device.state.kit)
    }

    // What the server says is compared with what was asked

    private fun text(bytes: ByteArray) = JsonPrimitive(Base64.getEncoder().encodeToString(bytes))
    private fun JsonObject.changing(member: String, vararg changes: Pair<String, JsonElement>) =
        JsonObject(this + (member to JsonObject(getValue(member).jsonObject + changes)))
    private fun envelopeWith(answer: JsonObject, ciphertext: ByteArray) = JsonObject(answer.getValue("recovery").jsonObject + ("ciphertext" to text(ciphertext)))
    private fun someId() = JsonPrimitive(UUID.randomUUID().toString())

    /** Signing whatever the server likes would let it do with the library what it likes. */
    @Test fun onlyTheChallengeThatWasAskedForIsSigned() = cloudTest { fake ->
        val (device, _, library) = ready(fake)
        val late = JsonPrimitive(java.time.Instant.ofEpochSecond(fake.now() + 3_600).toString())
        val over = JsonPrimitive(java.time.Instant.ofEpochSecond(fake.now() - 1).toString())
        val lies = listOf<(JsonObject) -> JsonObject>(
            { it.changing("challenge", "action" to JsonPrimitive("approve_pairing")) },
            { it.changing("challenge", "keyEpoch" to JsonPrimitive(2)) },
            { it.changing("challenge", "requestHash" to text(ByteArray(32) { 7 })) },
            { it.changing("challenge", "nonce" to text(ByteArray(31) { 7 })) },
            { it.changing("challenge", "expiresAt" to late) },
            { it.changing("challenge", "expiresAt" to over) },
            { it.changing("scope", "feedEpoch" to someId()) },
        )
        for ((index, lie) in lies.withIndex()) {
            fake.rewrite = { operation, answer -> if (operation == "POST key-challenges") lie(answer) else answer }
            assertProblem(CloudProblem.INVALID_ANSWER) { device.account.replaceKit() }
            assertEquals(0, fake.count("PUT recovery-envelope"), "lie $index was signed")
        }
        fake.rewrite = { _, answer -> answer }
        device.account.replaceKit()
        assertEquals(2, fake.recoveryVersion(library))
    }

    @Test fun theKeyIsSealedOnlyForTheDeviceTheUserCompared() = cloudTest { fake ->
        val (first, account, _) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        val approval = first.account.prepareApproval(second.account.beginPairing().payload)
        val stranger = CloudPairingDraft.create().recipient
        fun lie(answer: JsonObject) = if ("pairing" !in answer) answer else answer.changing(
            "pairing", "recipientPublicKey" to text(stranger.publicKey), "nonce" to text(stranger.nonce), "authenticationTag" to JsonPrimitive(stranger.confirmationCode),
        )
        fake.rewrite = { operation, answer -> if (operation.startsWith("GET ")) lie(answer) else answer }
        assertProblem(CloudProblem.PAIRING_MISSING) { first.account.approve(approval) }
        assertNull(first.state.approval)

        fake.rewrite = { _, answer -> answer }
        val request = first.account.prepareApproval(CloudDevice(fake).account.beginDeviceSignIn().payload)
        fake.rewrite = { operation, answer -> if (operation == "POST pairings") lie(answer) else answer }
        assertProblem(CloudProblem.INVALID_ANSWER) { first.account.approve(request) }
        assertEquals(0, fake.count("PUT approval"))
        assertEquals(0, fake.count("POST approval"))
    }

    /** The key is used only when the server has its public half, and not when it merely says that all is well. */
    @Test fun aFirstKeyTheServerDoesNotHaveIsNotUsed() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.rewrite = { operation, answer -> if (operation == "GET key-authority") JsonObject(answer + ("publicKey" to text(ByteArray(32) { 9 }))) else answer }
        assertEquals(CloudProblem.INVALID_ANSWER, device.signIn(account).setupFailure?.problem)
        assertNull(device.key(library))
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
        fake.rewrite = { _, answer -> answer }
        device.account.resumeSetup()
        device.assertHasKeyOf(library)
        assertEquals(1, fake.recoveryVersion(library))
    }

    @Test fun anAnswerToTheSetupThatIsAboutSomethingElseIsNotTaken() = cloudTest { fake ->
        val lies = listOf<(JsonObject) -> JsonObject>(
            { JsonObject(it + ("recovery" to JsonNull)) },
            { JsonObject(it + ("recovery" to envelopeWith(it, ByteArray(80)))) },
            { it.changing("recovery", "version" to JsonPrimitive(2)) },
            { it.changing("scope", "feedEpoch" to someId()) },
        )
        for ((index, lie) in lies.withIndex()) {
            val account = fake.account()
            val library = fake.newLibrary(account)
            val device = CloudDevice(fake)
            fake.rewrite = { operation, answer -> if (operation == "POST key-bootstrap") lie(answer) else answer }
            assertEquals(CloudProblem.INVALID_ANSWER, device.signIn(account).setupFailure?.problem, "lie $index")
            assertNull(device.key(library))
            fake.rewrite = { _, answer -> answer }
            device.account.resumeSetup()
            device.assertHasKeyOf(library)
        }
    }

    @Test fun anAnswerToAReplacementThatIsAboutSomethingElseLeavesItOpen() = cloudTest { fake ->
        val (device, _, library) = ready(fake)
        device.saveKit()
        for (lie in listOf<(JsonObject) -> JsonElement>({ JsonNull }, { envelopeWith(it, ByteArray(80)) })) {
            fake.rewrite = { operation, answer -> if (operation == "PUT recovery-envelope") JsonObject(answer + ("recovery" to lie(answer))) else answer }
            assertProblem(CloudProblem.INVALID_ANSWER) { device.account.replaceKit() }
            assertProblem(CloudProblem.KIT_UNCONFIRMED) { device.account.revealKit() }
            assertEquals(CloudKitStatus.REPLACEMENT_NOT_SAVED, device.state.kit)
            val before = fake.recoveryVersion(library)!!
            fake.rewrite = { _, answer -> answer }
            device.account.replaceKit()
            assertEquals(before, fake.recoveryVersion(library), "sent once")
            device.saveKit()
        }
    }

    @Test fun anAnswerToAnApprovalThatIsAboutSomethingElseLeavesItOpen() = cloudTest { fake ->
        val (first, account, _) = ready(fake)
        for (lie in listOf<Pair<String, JsonElement>>("state" to JsonPrimitive("pending"), "pairingId" to someId())) {
            val second = CloudDevice(fake)
            second.signIn(account)
            val approval = first.account.prepareApproval(second.account.beginPairing().payload)
            fake.rewrite = { operation, answer -> if (operation == "PUT approval") answer.changing("pairing", lie) else answer }
            assertProblem(CloudProblem.INVALID_ANSWER) { first.account.approve(approval) }
            assertEquals(approval, first.state.approval)
            fake.rewrite = { _, answer -> answer }
            first.account.approve(approval)
            assertTrue(second.account.checkPairing())
        }
    }

    @Test fun theAnswerForAnotherPairingIsNotTaken() = cloudTest { fake ->
        val (first, account, library) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        first.account.approve(first.account.prepareApproval(second.account.beginPairing().payload))
        fake.rewrite = { operation, answer -> if (operation.startsWith("GET ") && "pairing" in answer) answer.changing("pairing", "pairingId" to someId()) else answer }
        assertProblem(CloudProblem.INVALID_ANSWER) { second.account.checkPairing() }
        assertEquals(0, fake.count("POST claim"))
        for (lie in listOf("pairingId" to someId(), "algorithm" to JsonPrimitive("other"), "ciphertext" to text(ByteArray(5_000)))) {
            fake.rewrite = { operation, answer -> if (operation == "POST claim") JsonObject(answer + lie) else answer }
            assertProblem(CloudProblem.INVALID_ANSWER) { second.account.checkPairing() }
            assertNull(second.key(library))
        }
        fake.rewrite = { _, answer -> answer }
        assertTrue(second.account.checkPairing())
    }

    /** The code is good for as long as it says and no longer, whoever else says so. */
    @Test fun anInvitationWithAnotherEndThanTheServersIsRefused() = cloudTest { fake ->
        val (first, account, _) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        val invitation = second.account.beginPairing()
        val end = JsonPrimitive(java.time.Instant.ofEpochSecond(invitation.expiresAtEpochSeconds + 60).toString())
        fake.rewrite = { operation, answer -> if (operation.startsWith("GET ") && "pairing" in answer) answer.changing("pairing", "expiresAt" to end) else answer }
        assertProblem(CloudProblem.PAIRING_MISSING) { first.account.prepareApproval(invitation.payload) }
        assertNull(first.state.approval)
    }
}
