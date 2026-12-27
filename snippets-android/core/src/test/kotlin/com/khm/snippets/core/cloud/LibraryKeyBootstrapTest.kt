package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.CanonicalJson
import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.wire.PortableKeyBundle
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Test
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Ports of `LibraryKeyBootstrapTests.swift`, `DeviceSignInCodecTests.swift` and `SnippetsCloudAccountKeyTests.swift`. */
class LibraryKeyBootstrapTest {
    private val server = CloudOrigin.of("https://sync.example")!!
    private val now = 1_800_000_000L
    private val material = ByteArray(64) { it.toByte() }
    private val pollToken = "sn_d_" + Base64Url.encode(ByteArray(32) { 7 })

    private fun invitation(draft: CloudPairingDraft, pairingId: UUID = UUID.randomUUID(), space: UUID = UUID.randomUUID()) =
        CloudPairingInvitation.create(server, space, pairingId, draft.recipient, now + 300, now)

    private fun request(draft: CloudPairingDraft, expiresAt: Long = now + 600, at: Long = now) =
        CloudDeviceSignInRequest.create(server, UUID.fromString("6a1d2c3b-4e5f-4a6b-8c7d-9e0f1a2b3c4d"), draft.recipient, expiresAt, at)

    @Test
    fun libraryActionKeysAreDeterministicAndBoundToDeploymentAndSpace() {
        val instance = UUID.fromString("10000000-0000-0000-0000-000000000001")
        val space = UUID.fromString("20000000-0000-0000-0000-000000000001")
        val first = LibraryActionAuthority.publicKey(material, server, instance, space)
        assertEquals("BpJCgx4cUQSQFyZtp9NGBSH/vu8g+LUff0Gzc60K4kc=", Base64Std.encode(first))
        val others = listOf(
            LibraryActionAuthority.publicKey(material, CloudOrigin.of("https://local.example")!!, instance, space),
            LibraryActionAuthority.publicKey(material, server, UUID.randomUUID(), space),
            LibraryActionAuthority.publicKey(material, server, instance, UUID.randomUUID()),
        )
        for (other in others) assertFalse(first.contentEquals(other))
        assertNull(CloudOrigin.of("http://sync.example"))
        val nonce = ByteArray(32) { 7 }
        val message = Utf8.encode("snippets-library-action-proof-v1\n") + nonce
        val proof = LibraryActionAuthority.sign(nonce, UUID.randomUUID(), material, server, instance, space)
        assertTrue(JdkEd25519.verifies(first, message, proof.signature))
        val swifts = "SpmC5BUDjmvaeUhXOjcTs6NtUfD+ncwuUbzstz3x7AqqSNwKasvgalPp0F0Ly8JKPW+qqzodsPyV8VuMniznCw=="
        assertTrue(JdkEd25519.verifies(first, message, Base64Std.decodeCanonical(swifts)!!))
        assertFalse(LibraryActionAuthority.recoveryHash(1, null, nonce).contentEquals(LibraryActionAuthority.recoveryHash(1, 1, nonce)))
    }

    /** The other implementation's fixture (`snippets-linux`, Python and OpenSSL). */
    @Test
    fun theLinuxFixtureAgrees() {
        val fixture = Json.parseToJsonElement(
            javaClass.getResourceAsStream("/fixtures/linux/bootstrap-v1.json")!!.readBytes().decodeToString()).jsonObject
        fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
        val pairing = fixture.getValue("pairing").jsonObject
        val at = 1_700_000_000L
        val asked = CloudPairingInvitation.parse(pairing.text("invitationJSON"), at)
        assertEquals(pairing.text("invitationJSON"), asked.payload())
        assertEquals(pairing.text("confirmationCode"), asked.confirmationCode)
        val pending = CloudPendingPairing(
            CloudPairingDraft(asked.recipient, Base64Std.decodeCanonical(pairing.text("recipientPrivate"))!!), asked)
        val envelope = Utf8.encode(pairing.text("envelopeJSON"))
        assertContentEquals(material, CloudKeyEnvelopes.openPairing(envelope, pending).material())
        assertEquals(pairing.text("requestHash"), Base64Std.encode(
            LibraryActionAuthority.pairingHash(asked.pairingId, asked.recipient.keyHash, envelope)))
        val recovery = fixture.getValue("recovery").jsonObject
        val kit = CloudRecoveryKit.parse(recovery.text("qrJSON"))
        assertEquals(recovery.text("code"), kit.code)
        val ciphertext = Base64Std.decodeCanonical(recovery.text("ciphertext"))!!
        assertContentEquals(material, CloudKeyEnvelopes.openRecovery(ciphertext, kit).material())
        assertEquals(recovery.text("createHash"), Base64Std.encode(LibraryActionAuthority.recoveryHash(7, null, ciphertext)))
        assertTrue(recovery.text("replaceHash") in (1..9).map { Base64Std.encode(LibraryActionAuthority.recoveryHash(7, it, ciphertext)) })
    }

    @Test
    fun pairingRoundTripBindsInvitationAndNeverPlacesRootKeyInQr() {
        val bundle = PortableKeyBundle(material)
        val draft = CloudPairingDraft.create()
        val invitation = invitation(draft)
        val payload = invitation.payload()
        for (half in listOf(material.copyOfRange(0, 32), material.copyOfRange(32, 64))) {
            assertFalse(payload.contains(Base64Std.encode(half)))
            assertFalse(payload.contains(Base64Url.encode(half)))
        }
        val parsed = CloudPairingInvitation.parse(payload, now)
        assertEquals(invitation, parsed)
        assertEquals(8, parsed.confirmationCode.length)
        val restored = CloudPendingPairing.parse(CloudPendingPairing(draft, parsed).toJson(), now)
        val envelope = CloudKeyEnvelopes.sealForPairing(bundle, parsed)
        assertEquals(bundle, CloudKeyEnvelopes.openPairing(envelope, restored))

        val text = Utf8.decodeStrict(envelope)!!
        val at = text.indexOf("\"sealed\":\"") + 14
        val tampered = text.substring(0, at) + (if (text[at] == 'A') 'B' else 'A') + text.substring(at + 1)
        assertFailsWith<CloudKeyFailure.Cryptographic> { CloudKeyEnvelopes.openPairing(Utf8.encode(tampered), restored) }
        val elsewhere = CloudPendingPairing(draft, invitation(draft, space = parsed.spaceId))
        assertFailsWith<CloudKeyFailure.Cryptographic> { CloudKeyEnvelopes.openPairing(envelope, elsewhere) }
    }

    @Test
    fun recoveryRoundTripFromQrAndLongCode() {
        val bundle = PortableKeyBundle(material)
        val kit = CloudRecoveryKit(server, UUID.randomUUID(), 1, Bytes.random(32))
        val envelope = CloudKeyEnvelopes.sealForRecovery(bundle, kit)
        assertEquals(bundle, CloudKeyEnvelopes.openRecovery(envelope, CloudRecoveryKit.parse(kit.payload())))
        val typed = CloudRecoveryKit.ofCode(kit.code, server, kit.spaceId, 1)
        assertEquals(kit, typed)
        assertEquals(bundle, CloudKeyEnvelopes.openRecovery(envelope, typed))
        val otherEpoch = CloudRecoveryKit(server, kit.spaceId, 2, kit.secret)
        assertFailsWith<CloudKeyFailure.Cryptographic> { CloudKeyEnvelopes.openRecovery(envelope, otherEpoch) }
    }

    @Test
    fun oversizedPayloadIsRejectedBeforeParsing() {
        val oversized = "{\"kind\":\"snippets-device-sign-in\",\"pad\":\"" + "a".repeat(4_100) + "\"}"
        assertFailsWith<CloudKeyFailure.InvalidFormat> { CloudDeviceSignInRequest.parse(oversized, now) }
        assertFalse(CloudDeviceSignInRequest.isMeantBy(oversized))
        assertTrue(CloudDeviceSignInRequest.isMeantBy(request(CloudPairingDraft.create()).payload()))
        assertFalse(CloudDeviceSignInRequest.isMeantBy("not json"))
    }

    @Test
    fun expiryWindowIsEnforced() {
        val draft = CloudPairingDraft.create()
        assertFailsWith<CloudKeyFailure.Expired> { request(draft, now - 31) }
        assertFailsWith<CloudKeyFailure.Expired> { request(draft, now + 631) }
        val payload = request(draft).payload()
        CloudDeviceSignInRequest.parse(payload, now + 620)
        assertFailsWith<CloudKeyFailure.Expired> { CloudDeviceSignInRequest.parse(payload, now + 631) }
    }

    @Test
    fun pendingSignInRoundTripsStrictlyAndOpensTheApprovedPairing() {
        val draft = CloudPairingDraft.create()
        val request = request(draft)
        val pending = CloudPendingDeviceSignIn(draft, request, pollToken)
        val restored = CloudPendingDeviceSignIn.parse(pending.toJson(), now)
        assertEquals(pending, restored)
        assertFailsWith<CloudKeyFailure> { CloudPendingDeviceSignIn.parse(edited(pending.toJson()) { it["extra"] = JsonValue.of(true) }, now) }
        assertFailsWith<CloudKeyFailure> { CloudPendingDeviceSignIn(CloudPairingDraft.create(), request, pollToken) }
        assertFailsWith<CloudKeyFailure> { CloudPendingDeviceSignIn(draft, request, "sn_d_short") }

        val recipient = restored.pendingPairing(UUID.randomUUID(), UUID.randomUUID(), now + 300, now)
        assertEquals(request.confirmationCode, recipient.invitation.confirmationCode)
        val bundle = PortableKeyBundle(material)
        assertEquals(bundle, CloudKeyEnvelopes.openPairing(CloudKeyEnvelopes.sealForPairing(bundle, recipient.invitation), recipient))
    }

    @Test
    fun pendingApprovalRecordsThePairingAndRejectsAForeignOne() {
        val draft = CloudPairingDraft.create()
        val request = request(draft)
        val first = CloudPendingDeviceApproval(request, null)
        assertTrue(Utf8.decodeStrict(first.toJson())!!.contains("\"pairingPayload\":null"))
        assertNull(CloudPendingDeviceApproval.parse(first.toJson(), now).pairing)
        val pairing = invitation(draft)
        assertEquals(pairing, CloudPendingDeviceApproval.parse(CloudPendingDeviceApproval(request, pairing).toJson(), now).pairing)
        assertFailsWith<CloudKeyFailure> { CloudPendingDeviceApproval(request, invitation(CloudPairingDraft.create())) }
        assertFailsWith<CloudKeyFailure> { CloudPendingDeviceApproval.parse(edited(first.toJson()) { it.remove("pairingPayload") }, now) }
    }

    private fun edited(json: ByteArray, change: (MutableMap<String, JsonValue>) -> Unit): ByteArray =
        CanonicalJson.encode(JsonValue.Object(LinkedHashMap(CanonicalJson.parse(json).objectOrNull!!).also(change)))

    @Test
    fun everySingleSymbolSubstitutionIsDetectedOrMapsToAnotherValidKey() {
        val key = CloudAccountKey.canonical("7KQF9M2XR4TDH8WBZN3CP6YE1AQ7")!!
        var accepted = 0
        for (index in key.canonical.indices) for (symbol in CloudAccountKey.ALPHABET) {
            if (symbol == key.canonical[index]) continue
            if (CloudAccountKey.canonical(key.canonical.replaceRange(index, index + 1, symbol.toString())) != null) accepted += 1
        }
        assertTrue(accepted < 10)
    }

    @Test
    fun nothingSecretIsEverPrinted() {
        val draft = CloudPairingDraft.create()
        val invitation = invitation(draft)
        val request = request(draft)
        val kit = CloudRecoveryKit(server, UUID.randomUUID(), 1, Bytes.random(32))
        val printed = listOf(
            CloudAccountKey.canonical("7KQF9M2XR4TDH8WBZN3CP6YE1AQ7")!!, draft, draft.recipient, invitation, request, kit, server,
            CloudPendingPairing(draft, invitation), CloudPendingDeviceSignIn(draft, request, pollToken),
            CloudPendingDeviceApproval(request, invitation),
        ).map { it.toString() }
        for (text in printed) assertTrue(text.endsWith("(redacted)"), text)
        assertNotEquals(kit.code, kit.toString())
    }

    @Test
    fun onlyAnHttpsOriginIsAnOrigin() {
        for (good in listOf("https://sync.example", "https://sync.example:8443", "https://a", "https://[::1]:443")) {
            assertEquals(good, CloudOrigin.of(good)?.text)
        }
        for (bad in listOf(
            "", "sync.example", "http://sync.example", "https://", "https://sync.example/", "https://sync.example/v2",
            "https://user@sync.example", "https://sync.example?a", "https://sync.example#a", "https://sync.example:0",
            "https://sync.example:70000", "https://sync.example ", "https://sync example", "https://sync.example\n",
        )) {
            assertNull(CloudOrigin.of(bad), bad)
        }
    }
}
