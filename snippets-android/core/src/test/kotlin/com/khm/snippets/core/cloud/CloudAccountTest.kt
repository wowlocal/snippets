package com.khm.snippets.core.cloud

import com.khm.snippets.core.cloud.testing.CloudDevice
import com.khm.snippets.core.cloud.testing.FakeCloudServer
import com.khm.snippets.core.cloud.testing.FakeCloudServer.Fault
import com.khm.snippets.core.cloud.testing.assertProblem
import com.khm.snippets.core.cloud.testing.cloudTest
import com.khm.snippets.core.cloud.testing.eventually
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.vault.VaultAuthenticationResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The account of one or more devices against the fake server. Ports what `SnippetsCloudNativeAuthTests`,
 * `SnippetsCloudDeviceSignInTests` and `SnippetsCloudSafetyTests` say about behaviour.
 */
class CloudAccountTest {

    private suspend fun ready(fake: FakeCloudServer): Pair<CloudDevice, FakeCloudServer.Account> {
        val device = CloudDevice(fake)
        val signIn = device.account.createAccount(device.chooser)
        signIn.setupFailure?.let { throw it }
        return device to fake.accountOf(assertNotNull(signIn.newAccountKey).canonical)
    }

    private fun library(fake: FakeCloudServer, account: FakeCloudServer.Account) = fake.libraries(account).single()

    // Setting up

    @Test fun aNewAccountGetsALibraryWithAKeyOnlyThisDeviceKnows() = cloudTest { fake ->
        val (device, account) = ready(fake)
        val library = library(fake, account)
        assertEquals(CloudStage.READY, device.state.stage)
        assertEquals(CloudKitStatus.NOT_SAVED, device.state.kit)
        assertTrue(device.state.hasUnsavedKit && device.state.hasAccountKey)
        assertEquals(CloudDisplayIds.account(account.id), device.state.accountId)
        assertEquals(CloudDisplayIds.library(fake.instance, library), device.state.library?.displayId)
        device.assertHasKeyOf(library)
        assertEquals(1, device.changes.get())
        assertEquals(1, fake.liveSessions(account))
        assertEquals(0, device.owner.count.get())
        assertEquals("GET snippets-sync", fake.operations().first())
        // The key itself, in any spelling, was in no request.
        val key = java.util.Base64.getEncoder().encodeToString(device.key(library)!!.copyOf(32))
        assertTrue(fake.calls.none { key in it.body.toString() })
    }

    @Test fun signingInKeepsTheTypedKeyOnTheDeviceUntilItIsWellFormed() = cloudTest { fake ->
        val device = CloudDevice(fake)
        for (typed in listOf("", "0000", "ABCD-ABCD-ABCD-ABCD-ABCD-ABCD-ABCD")) {
            assertProblem(CloudProblem.ACCOUNT_KEY_MALFORMED) { device.account.signIn(typed, device.chooser) }
        }
        assertEquals(emptyList(), fake.operations())
        val account = fake.account()
        fake.newLibrary(account)
        device.account.signIn(account.key.lowercase().chunked(4).joinToString(" - "), device.chooser)
        assertEquals(CloudStage.READY, device.state.stage)
    }

    @Test fun refusalsOfASignInAreClosedProblems() = cloudTest { fake ->
        val device = CloudDevice(fake)
        val account = fake.account()
        fake.plan(Fault.Refuse(401, "invalid_account_key"), "POST sign-in")
        assertProblem(CloudProblem.ACCOUNT_KEY_NOT_ACCEPTED) { device.signIn(account) }
        fake.plan(Fault.Refuse(429, "rate_limited", retryAfter = 17), "POST sign-in")
        assertEquals(17, assertProblem(CloudProblem.RATE_LIMITED) { device.signIn(account) }.retryAfterSeconds)
        fake.plan(Fault.LostRequest, "POST sign-in")
        assertProblem(CloudProblem.UNAVAILABLE) { device.signIn(account) }
        fake.plan(Fault.Answer(200, "{}"), "POST sign-in")
        assertProblem(CloudProblem.INVALID_ANSWER) { device.signIn(account) }
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        assertEquals(0, fake.liveSessions())
        assertEquals(0, device.changes.get())
    }

    @Test fun aServerThatIsNotUpToItGetsNoCredential() = cloudTest { fake ->
        val device = CloudDevice(fake)
        val account = fake.account()
        val broken = listOf<(Map<String, kotlinx.serialization.json.JsonElement>) -> Map<String, kotlinx.serialization.json.JsonElement>>(
            { it + ("protocolMajor" to JsonPrimitive(3)) },
            { it + ("serverInstanceId" to JsonPrimitive("00000000-0000-0000-0000-000000000000")) },
            { it + ("recordProfile" to JsonPrimitive("other")) },
            { it + ("apiBase" to JsonPrimitive("https://elsewhere.example/v2")) },
            { it - "limits" },
            { it - "nativeAuth" },
            { document ->
                val auth = document.getValue("nativeAuth") as kotlinx.serialization.json.JsonObject
                document + ("nativeAuth" to kotlinx.serialization.json.JsonObject(auth + ("signInEndpoint" to JsonPrimitive("https://elsewhere.example/v2/auth/sign-in"))))
            },
        )
        for (change in broken) {
            fake.discovery = change
            assertProblem(CloudProblem.SERVER_INSECURE) { device.signIn(account) }
        }
        fake.discovery = { it }
        val all = fake.capabilities
        for (missing in listOf("native-account-key-v1", "library-action-proof-v1", "pairing-v2", "offline-recovery-v1", "resource-session-revocation")) {
            fake.capabilities = all - missing
            assertProblem(CloudProblem.SERVER_INSECURE) { device.signIn(account) }
        }
        assertEquals(setOf("GET snippets-sync"), fake.operations().toSet())
    }

    @Test fun aGrantWithAnImpossibleRestIsRevoked() = cloudTest { fake ->
        val device = CloudDevice(fake)
        val account = fake.account()
        for (change in listOf("token_type" to JsonPrimitive("bearer"), "expires_in" to JsonPrimitive(301), "expires_in" to JsonPrimitive(0), "account" to JsonPrimitive("x"))) {
            fake.rewrite = { operation, answer -> if (operation == "POST sign-in") kotlinx.serialization.json.JsonObject(answer + change) else answer }
            assertProblem(CloudProblem.INVALID_ANSWER) { device.signIn(account) }
            eventually({ "a grant is still alive after $change" }) { fake.liveSessions() == 0 }
        }
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
    }

    // A second device

    @Test fun aSecondDeviceGetsTheKeyFromTheFirst() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val second = CloudDevice(fake)
        val library = library(fake, account)
        assertNull(second.signIn(account).setupFailure)
        assertEquals(CloudStage.KEY_REQUIRED, second.state.stage)
        assertEquals(first.state.library?.displayId, second.state.library?.displayId)

        val invitation = second.account.beginPairing()
        assertEquals(CloudStage.WAITING_FOR_APPROVAL, second.state.stage)
        assertEquals(invitation.payload, second.account.beginPairing().payload)
        assertFalse(second.account.checkPairing())

        val approval = first.account.prepareApproval(invitation.payload)
        assertEquals(CloudApproval(CloudApproval.Kind.PAIRING, invitation.confirmationCode), approval)
        assertEquals(approval, first.state.approval)
        first.owner.result = VaultAuthenticationResult.CANCELLED
        assertProblem(CloudProblem.OWNER_NOT_CONFIRMED) { first.account.approve(approval) }
        assertFalse(second.account.checkPairing())
        first.owner.result = VaultAuthenticationResult.SUCCESS
        first.account.approve(approval)
        assertIs<VaultAuthenticationReason.ApproveCloudDevice>(first.owner.reasons.last())
        assertNull(first.state.approval)

        assertTrue(second.account.checkPairing())
        assertEquals(CloudStage.READY, second.state.stage)
        second.assertHasKeyOf(library)
        assertContentEquals(first.key(library), second.key(library))
        assertTrue(second.account.checkPairing())
    }

    @Test fun onlyWhatTheUserComparedIsApproved() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val second = CloudDevice(fake)
        val third = CloudDevice(fake)
        second.signIn(account)
        third.signIn(account)
        val compared = first.account.prepareApproval(second.account.beginPairing().payload)
        first.account.prepareApproval(third.account.beginPairing().payload)
        assertProblem(CloudProblem.PAIRING_EXPIRED) { first.account.approve(compared) }
        assertEquals(0, first.owner.count.get())
        assertFalse(second.account.checkPairing())
        assertFalse(third.account.checkPairing())
        first.account.cancelApproval()
        assertNull(first.state.approval)
    }

    @Test fun invitationsThatAreNotForThisLibraryAreRefused() = cloudTest { fake ->
        val (first, _) = ready(fake)
        val (_, other) = ready(fake)
        val stranger = CloudDevice(fake)
        stranger.signIn(other)
        assertProblem(CloudProblem.PAIRING_MISSING) { first.account.prepareApproval(stranger.account.beginPairing().payload) }
        for (text in listOf("", "hello", "{}", """{"kind":"snippets-pairing"}""", """{"kind":"snippets-device-sign-in"}""")) {
            assertProblem(CloudProblem.PAIRING_MISSING) { first.account.prepareApproval(text) }
        }
        // Signed in, but it has no key to give.
        assertProblem(CloudProblem.LIBRARY_KEY_REQUIRED) { stranger.account.prepareApproval("{}") }
    }

    @Test fun anInvitationExpiresAndIsMadeAnew() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        val old = second.account.beginPairing()
        fake.skewSeconds += 400
        assertProblem(CloudProblem.PAIRING_EXPIRED) { second.account.checkPairing() }
        assertEquals(CloudStage.KEY_REQUIRED, second.state.stage)
        assertProblem(CloudProblem.PAIRING_EXPIRED) { first.account.prepareApproval(old.payload) }
        val new = second.account.beginPairing()
        assertNotEquals(old.confirmationCode, new.confirmationCode)
        second.account.cancelPairing()
        assertEquals(CloudStage.KEY_REQUIRED, second.state.stage)
        assertProblem(CloudProblem.PAIRING_MISSING) { first.account.prepareApproval(new.payload) }
        assertProblem(CloudProblem.PAIRING_MISSING) { second.account.checkPairing() }
    }

    @Test fun aKeyThatIsNotTheLibrarysIsNotTaken() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val second = CloudDevice(fake)
        second.signIn(account)
        val library = library(fake, account)
        first.account.approve(first.account.prepareApproval(second.account.beginPairing().payload))
        val authority = fake.authority(library)
        fake.setAuthority(library, ByteArray(32) { 9 })
        assertProblem(CloudProblem.KEY_NOT_VERIFIED) { second.account.checkPairing() }
        assertNull(second.key(library))
        assertEquals(CloudStage.KEY_REQUIRED, second.state.stage)
        fake.setAuthority(library, authority)
        assertProblem(CloudProblem.PAIRING_MISSING) { second.account.checkPairing() }
    }

    // A device let in by another one

    @Test fun aDeviceIsSignedInByAnotherOne() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val new = CloudDevice(fake)
        assertTrue(new.account.offersDeviceSignIn())
        val request = new.account.beginDeviceSignIn()
        assertEquals(request.payload, new.account.beginDeviceSignIn().payload)
        var polls = 0
        new.onPause = {
            polls += 1
            if (polls == 2) fake.plan(Fault.LostRequest, "POST claim")
            if (polls == 4) {
                val approval = first.account.prepareApproval(request.payload)
                assertEquals(CloudApproval(CloudApproval.Kind.DEVICE_SIGN_IN, request.confirmationCode), approval)
                first.account.approve(approval)
            }
        }
        val signIn = new.account.awaitDeviceSignIn(new.chooser)
        assertNull(signIn.setupFailure)
        assertNull(signIn.newAccountKey)
        assertEquals(4, polls)
        assertEquals(CloudStage.READY, new.state.stage)
        assertFalse(new.state.hasAccountKey)
        assertNull(new.account.revealAccountKey())
        new.assertHasKeyOf(library(fake, account))
        assertIs<VaultAuthenticationReason.SignInCloudDevice>(first.owner.reasons.single())
        assertEquals(2, fake.liveSessions(account))
        // The token that claims it was in no text that is shown.
        val poll = fake.calls.first { it.operation == "POST claim" }.body!!.getValue("pollToken").toString().trim('"')
        assertFalse(poll in request.payload)
    }

    @Test fun aSignInRequestEndsOnlyForGood() = cloudTest { fake ->
        val device = CloudDevice(fake)
        val first = device.account.beginDeviceSignIn()
        fake.plan(Fault.Refuse(409, "conflict"), "POST claim")
        assertProblem(CloudProblem.DEVICE_SIGN_IN_REJECTED) { device.account.awaitDeviceSignIn(device.chooser) }
        val second = device.account.beginDeviceSignIn()
        assertNotEquals(first.payload, second.payload)
        device.onPause = { fake.skewSeconds += 200 }
        assertProblem(CloudProblem.DEVICE_SIGN_IN_EXPIRED) { device.account.awaitDeviceSignIn(device.chooser) }
        assertProblem(CloudProblem.DEVICE_SIGN_IN_EXPIRED) { device.account.awaitDeviceSignIn(device.chooser) }
        assertNotEquals(second.payload, device.account.beginDeviceSignIn().payload)
        device.account.cancelDeviceSignIn()

        fake.capabilities = fake.capabilities - "native-device-sign-in-v1"
        assertFalse(device.account.offersDeviceSignIn())
        assertProblem(CloudProblem.DEVICE_SIGN_IN_UNAVAILABLE) { device.account.beginDeviceSignIn() }
    }

    @Test fun waitingForAnotherDeviceSlowsDownWhenAsked() = cloudTest { fake ->
        val device = CloudDevice(fake)
        device.account.beginDeviceSignIn()
        val waits = ArrayList<Long>()
        device.onPause = { waits.add(it / 1_000); if (waits.size == 9) fake.plan(Fault.Refuse(404, "not_found"), "POST claim") }
        fake.plan(Fault.Refuse(429, "rate_limited", retryAfter = 40), "POST claim")
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "POST claim", times = 6)
        assertProblem(CloudProblem.DEVICE_SIGN_IN_REJECTED) { device.account.awaitDeviceSignIn(device.chooser) }
        assertEquals(listOf<Long>(40, 2, 4, 8, 16, 30, 30, 2, 2), waits)
    }

    @Test fun aRequestTheServerNoLongerKnowsIsForgottenByTheApprovingDevice() = cloudTest { fake ->
        val (first, _) = ready(fake)
        val new = CloudDevice(fake)
        val approval = first.account.prepareApproval(new.account.beginDeviceSignIn().payload)
        fake.plan(Fault.Refuse(404, "not_found"), "POST approval")
        assertProblem(CloudProblem.DEVICE_SIGN_IN_REJECTED) { first.account.approve(approval) }
        assertNull(first.state.approval)
        assertEquals(CloudStage.SIGNED_OUT, new.state.stage)
    }

    // The recovery kit

    @Test fun theSavedKitOpensTheLibraryOnANewDevice() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val library = library(fake, account)
        val kit = first.account.revealKit()
        assertEquals(kit.code, first.account.revealKit().code)
        // Every time, also right after it was made.
        assertEquals(2, first.owner.reasons.size)
        assertTrue(first.owner.reasons.all { it is VaultAuthenticationReason.RevealCloudKit })
        assertProblem(CloudProblem.KIT_CHECK_MISMATCH) { first.account.confirmKit("ABCDEFGH") }
        first.account.confirmKit(kit.code.takeLast(9).lowercase())
        assertEquals(CloudKitStatus.VERIFIED, first.state.kit)
        assertFalse(first.state.hasUnsavedKit)
        first.relaunch()
        first.account.refresh()
        assertEquals(CloudKitStatus.UNCONFIRMED, first.state.kit)
        first.account.refreshKitStatus()
        assertEquals(CloudKitStatus.VERIFIED, first.state.kit)

        for (text in listOf(kit.payload, kit.code, " ${kit.code.lowercase().replace("-", " ")}\n")) {
            val device = CloudDevice(fake)
            device.signIn(account)
            val before = fake.count("GET recovery-envelope")
            assertProblem(CloudProblem.KEY_NOT_VERIFIED) { device.account.restore(kit.code.dropLast(1)) }
            assertEquals(before, fake.count("GET recovery-envelope"))
            assertProblem(CloudProblem.KEY_NOT_VERIFIED) { device.account.restore("A".repeat(52)) }
            assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
            device.account.restore(text)
            assertEquals(CloudStage.READY, device.state.stage)
            device.assertHasKeyOf(library)
        }
    }

    @Test fun aReplacedKitWorksAndTheOneBeforeDoesNot() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val library = library(fake, account)
        val old = first.account.revealKit()
        first.account.confirmKit(old.code.takeLast(9))
        val second = CloudDevice(fake)
        second.signIn(account)
        second.account.restore(old.code)

        second.owner.result = VaultAuthenticationResult.FAILED
        assertProblem(CloudProblem.OWNER_NOT_CONFIRMED) { second.account.replaceKit() }
        assertEquals(1, fake.recoveryVersion(library))
        second.owner.result = VaultAuthenticationResult.SUCCESS
        second.account.replaceKit()
        assertEquals(2, fake.recoveryVersion(library))
        assertEquals(CloudKitStatus.REPLACEMENT_NOT_SAVED, second.state.kit)
        assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.checkSignOut() }
        assertProblem(CloudProblem.KIT_NOT_SAVED) { second.account.signOut() }
        val new = second.account.revealKit()
        assertNotEquals(old.code, new.code)

        first.account.refreshKitStatus()
        assertEquals(CloudKitStatus.REPLACED, first.state.kit)
        assertProblem(CloudProblem.KIT_CHANGED) { first.account.signOut() }
        assertEquals(CloudStage.READY, first.state.stage)
        val third = CloudDevice(fake)
        third.signIn(account)
        assertProblem(CloudProblem.KEY_NOT_VERIFIED) { third.account.restore(old.payload) }
        third.account.restore(new.payload)
        third.assertHasKeyOf(library)

        // Replaced once more before the second one was saved.
        first.account.replaceKit()
        assertProblem(CloudProblem.KIT_CHANGED) { second.account.confirmKit(new.code.takeLast(9)) }
        // One answer is no reason to throw a kit away.
        assertEquals(new.code, second.account.revealKit().code)
        second.account.replaceKit()
        second.saveKit()
        assertEquals(CloudKitStatus.VERIFIED, second.state.kit)
    }

    // The session

    @Test fun oneRenewalServesEverybody() = cloudTest { fake ->
        val (device, account) = ready(fake)
        val library = library(fake, account)
        fake.expireAccessTokens()
        fake.skewSeconds += 1_000
        val access = device.account.syncAccess(CloudLibraryAddress(fake.origin, fake.instance, library)).http
        coroutineScope { List(12) { async { access.send("GET", "v2/spaces/$library", maximumBytes = 65_536) } }.awaitAll() }
            .forEach { assertEquals(200, it.status) }
        assertEquals(1, fake.count("POST refresh"))
        assertEquals(1, fake.mostRefreshesAtOnce.get())
        assertEquals(1, fake.liveSessions(account))
        // A relaunch goes on with what was saved.
        device.relaunch()
        fake.skewSeconds += 1_000
        device.account.refreshKitStatus()
        device.account.replaceKit()
        assertEquals(2, fake.count("POST refresh"))
    }

    @Test fun aCancelledCallerDoesNotLoseTheRenewedSession() = cloudTest { fake ->
        val (device, account) = ready(fake)
        fake.skewSeconds += 1_000
        val hold = Fault.Hold()
        fake.plan(hold, "POST refresh")
        val access = device.account.syncAccess(CloudLibraryAddress(fake.origin, fake.instance, library(fake, account))).http
        coroutineScope {
            val job = launch { access.send("GET", "v2/spaces", maximumBytes = 65_536) }
            while (hold.reached.count > 0) kotlinx.coroutines.delay(5)
            job.cancel()
            job.join()
        }
        hold.release()
        assertEquals(200, access.send("GET", "v2/spaces", maximumBytes = 65_536).status)
        device.relaunch()
        device.account.replaceKit()
        assertEquals(1, fake.count("POST refresh"))
    }

    @Test fun anEndedSignInIsSignedInAgainWithoutLosingAnything() = cloudTest { fake ->
        val (device, account) = ready(fake)
        val library = library(fake, account)
        fake.endSessions(account)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.replaceKit() }
        assertTrue(device.state.isSignInEnded)
        assertEquals(CloudStage.READY, device.state.stage)
        val asked = fake.count("POST refresh")
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.replaceKit() }
        assertEquals(asked, fake.count("POST refresh"))
        val before = device.changes.get()
        device.signIn(account)
        assertFalse(device.state.isSignInEnded)
        assertEquals(CloudStage.READY, device.state.stage)
        assertEquals(before + 1, device.changes.get())
        device.assertHasKeyOf(library)
        assertTrue(device.state.hasUnsavedKit)
        assertEquals(1, fake.liveSessions(account))
    }

    @Test fun beingOfflineIsNotBeingSignedOut() = cloudTest { fake ->
        val (device, _) = ready(fake)
        fake.skewSeconds += 1_000
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "POST refresh")
        assertProblem(CloudProblem.UNAVAILABLE) { device.account.replaceKit() }
        assertFalse(device.state.isSignInEnded)
        device.account.replaceKit()
    }

    // Accounts and libraries

    @Test fun anotherAccountIsTakenOnlyWhenTheUserAgrees() = cloudTest { fake ->
        val (device, old) = ready(fake)
        val (_, new) = ready(fake)
        val oldLibrary = library(fake, old)
        val newLibrary = library(fake, new)
        device.choice = { current, options ->
            assertEquals(oldLibrary, current?.id)
            assertEquals(listOf(newLibrary), options.map { it.id })
            null
        }
        assertProblem(CloudProblem.CANCELLED) { device.signIn(new) }
        assertEquals(CloudStage.READY, device.state.stage)
        assertEquals(CloudDisplayIds.account(old.id), device.state.accountId)
        device.saveKit()
        eventually({ "the abandoned sign-in is still alive" }) { fake.liveSessions(new) == 1 }
        assertEquals(1, fake.liveSessions(old))

        device.choice = { _, options -> options.single().id }
        device.signIn(new)
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        assertEquals(CloudDisplayIds.account(new.id), device.state.accountId)
        assertFalse(device.state.hasUnsavedKit)
        eventually({ "the sign-in before is still alive" }) { fake.liveSessions(old) == 0 }
    }

    @Test fun aLibraryIsChosenAmongThoseOneCanWriteTo() = cloudTest { fake ->
        val account = fake.account()
        val stranger = fake.account()
        val mine = fake.newLibrary(account)
        val shared = fake.newLibrary(stranger)
        val readable = fake.newLibrary(stranger)
        fake.setRole(shared, account, "writer")
        fake.setRole(readable, account, "reader")
        val device = CloudDevice(fake)
        var offered = emptyList<CloudLibraryOption>()
        device.choice = { _, options -> offered = options; readable }
        assertProblem(CloudProblem.READ_ONLY_LIBRARY) { device.signIn(account) }
        assertEquals(mapOf(mine to CloudLibraryRole.OWNER, shared to CloudLibraryRole.WRITER, readable to CloudLibraryRole.READER), offered.associate { it.id to it.role })
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        device.choice = { _, _ -> shared }
        device.signIn(account)
        // An empty library of somebody else gets its key from its owner.
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        assertNull(fake.authority(shared))
        device.choice = { current, _ -> assertEquals(shared, current?.id); mine }
        device.account.changeLibrary(device.chooser)
        assertEquals(CloudStage.READY, device.state.stage)
        device.assertHasKeyOf(mine)

        val reader = fake.account()
        fake.setRole(readable, reader, "reader")
        assertProblem(CloudProblem.READ_ONLY_LIBRARY) { CloudDevice(fake).signIn(reader) }
        assertEquals(listOf(readable), fake.libraries(reader))
    }

    @Test fun anInterruptedSetupGoesOnOnlyWithItsLibrary() = cloudTest { fake ->
        val (_, other) = ready(fake)
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        assertEquals(CloudProblem.UNAVAILABLE, device.signIn(account).setupFailure?.problem)
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
        assertProblem(CloudProblem.SETUP_INCOMPLETE) { device.account.beginPairing() }
        fake.endSessions(account)
        assertProblem(CloudProblem.SIGN_IN_REQUIRED) { device.account.resumeSetup() }
        assertProblem(CloudProblem.RESUME_ACCOUNT_MISMATCH) { device.account.signIn(other.key, device.chooser, resumesSetup = true) }
        assertEquals(CloudStage.SETUP_UNFINISHED, device.state.stage)
        assertNull(device.account.signIn(account.key, device.chooser, resumesSetup = true).setupFailure)
        assertEquals(CloudStage.READY, device.state.stage)
        // Made once, although the first answer was lost.
        device.assertHasKeyOf(library)
        assertEquals(1, fake.recoveryVersion(library))
    }

    @Test fun theOnlyKeyOfALibraryIsNotLostByUsingAnotherOneMeanwhile() = cloudTest { fake ->
        val (_, other) = ready(fake)
        val account = fake.account()
        val library = fake.newLibrary(account)
        val device = CloudDevice(fake)
        fake.plan(Fault.LostAnswer, "POST key-bootstrap")
        device.signIn(account)
        device.choice = { _, options -> options.single().id }
        device.signIn(other)
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        device.signIn(account)
        assertEquals(CloudStage.READY, device.state.stage)
        device.assertHasKeyOf(library)
    }

    @Test fun twoDevicesThatSetUpOneLibraryAtOnceAgreeOnTheFirst() = cloudTest { fake ->
        val account = fake.account()
        val library = fake.newLibrary(account)
        val slow = CloudDevice(fake)
        val fast = CloudDevice(fake)
        val hold = Fault.Hold()
        fake.plan(hold, "POST key-bootstrap")
        coroutineScope {
            val waiting = async { slow.signIn(account) }
            while (hold.reached.count > 0) kotlinx.coroutines.delay(5)
            fast.signIn(account)
            hold.release()
            assertNull(waiting.await().setupFailure)
        }
        assertEquals(CloudStage.READY, fast.state.stage)
        fast.assertHasKeyOf(library)
        assertEquals(CloudStage.KEY_REQUIRED, slow.state.stage)
        assertNull(slow.key(library))
        assertFalse(slow.state.hasUnsavedKit)
    }

    @Test fun aLibraryWithRecordsButNoEnvelopeGetsNoKeyMade() = cloudTest { fake ->
        val phone = com.khm.snippets.core.cloud.testing.CloudPhone(fake)
        phone.transport().submit(listOf(com.khm.snippets.core.cloud.testing.CloudRecords.sealed(1)), null)
        val device = CloudDevice(fake)
        assertNull(device.signIn(phone.account).setupFailure)
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
        assertEquals(0, fake.count("POST key-bootstrap"))
    }

    // Leaving

    @Test fun signingOutRevokesFirstAndForgetsThen() = cloudTest { fake ->
        val (device, account) = ready(fake)
        device.saveKit()
        fake.plan(Fault.LostRequest, "POST revoke")
        assertProblem(CloudProblem.CLEANUP_REQUIRED) { device.account.signOut() }
        assertEquals(CloudStage.SIGN_OUT_UNFINISHED, device.state.stage)
        assertNull(device.account.syncAddress())
        assertProblem(CloudProblem.CLEANUP_REQUIRED) { device.signIn(account) }
        device.relaunch()
        device.account.signOut()
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        assertEquals(emptySet(), device.storage.names)
        assertEquals(0, fake.liveSessions(account))
        device.account.signOut()
        assertEquals(1, fake.recoveryVersion(library(fake, account)))
    }

    @Test fun signingOutNeedsToKnowThatTheSavedKitStillWorks() = cloudTest { fake ->
        val (device, _) = ready(fake)
        device.account.confirmKit(device.account.revealKit().code.takeLast(9))
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET recovery-envelope")
        assertProblem(CloudProblem.KIT_UNCONFIRMED) { device.account.signOut() }
        assertEquals(CloudStage.READY, device.state.stage)
        fake.plan(Fault.Refuse(503, "dependency_unavailable"), "GET recovery-envelope")
        assertProblem(CloudProblem.KIT_UNCONFIRMED) { device.account.checkSignOut() }
        // Asking signs nobody out.
        device.account.checkSignOut()
        assertEquals(CloudStage.READY, device.state.stage)
        assertEquals(0, fake.count("POST revoke"))
        device.account.signOut()
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        device.account.checkSignOut()
    }

    @Test fun aSignInThatCannotBeReadIsResetOnlyByTheUser() = cloudTest { fake ->
        val (device, account) = ready(fake)
        device.storage.store(CloudStateStore.NAME, Utf8.encode("{\"schemaVersion\":2}"))
        device.relaunch()
        assertProblem(CloudProblem.CREDENTIALS_UNREADABLE) { device.account.refresh() }
        assertEquals(CloudStage.UNREADABLE, device.state.stage)
        assertProblem(CloudProblem.CREDENTIALS_UNREADABLE) { device.signIn(account) }
        device.assertHasKeyOf(library(fake, account))
        device.account.resetUnreadable()
        assertEquals(CloudStage.SIGNED_OUT, device.state.stage)
        assertEquals(emptySet(), device.storage.names)
        device.signIn(account)
        device.account.resetUnreadable()
        assertEquals(CloudStage.KEY_REQUIRED, device.state.stage)
    }

    @Test fun theAccountKeyIsShownToTheOwnerOnly() = cloudTest { fake ->
        val (device, account) = ready(fake)
        device.owner.result = VaultAuthenticationResult.LOCKOUT
        val failure = assertProblem(CloudProblem.OWNER_NOT_CONFIRMED) { device.account.revealAccountKey() }
        assertEquals(VaultAuthenticationResult.LOCKOUT, failure.authentication)
        device.owner.result = VaultAuthenticationResult.SUCCESS
        assertEquals(account.key, device.account.revealAccountKey()?.canonical)
    }

    // Secrets

    @Test fun nothingSecretIsEverPartOfATextOrAnAddress() = cloudTest { fake ->
        val (first, account) = ready(fake)
        val texts = ArrayList<Any?>()
        val new = CloudDevice(fake)
        val request = new.account.beginDeviceSignIn()
        val approval = first.account.prepareApproval(request.payload)
        first.account.approve(approval)
        val signIn = new.account.awaitDeviceSignIn(new.chooser)
        val kit = first.account.revealKit()
        texts.addAll(listOf(first.state, new.state, request, approval, signIn, kit, first.account, first.account.revealAccountKey(), first.owner.reasons))
        for (operation in listOf("GET recovery-envelope", "POST refresh")) {
            fake.skewSeconds += 1_000
            for (fault in listOf(Fault.Answer(200, "{\"access_token\":\"x\"}"), Fault.Refuse(400, account.key), Fault.LostRequest)) {
                fake.plan(fault, operation, times = 2)
                val failure = kotlin.runCatching { first.account.replaceKit() }.exceptionOrNull() ?: continue
                texts += failure
                texts += failure.stackTraceToString()
            }
            fake.forgetFaults()
        }
        val secrets = fake.secrets + account.key + CloudAccountKey.canonical(account.key)!!.displayForm + kit.code + kit.payload
        assertTrue(secrets.size > 6)
        for (text in texts.map(Any?::toString) + fake.calls.map { "${it.path}?${it.query}" }) {
            assertTrue(secrets.none { it in text }, "a secret in: ${text.take(40)}")
        }
    }
}
