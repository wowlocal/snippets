package com.khm.snippets.core.cloud

import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.Ed25519
import com.khm.snippets.core.crypto.NonceSource
import com.khm.snippets.core.crypto.P256
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.json.SwiftVectors
import com.khm.snippets.core.wire.PortableKeyBundle
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Everything another device or the server reads, against the shipping Swift code (vector `C01`), in both directions. */
class CloudSwiftVectorsTest {
    private val sealed = SwiftVectors.cases("C01-cloud-codecs")
    private val open = SwiftVectors.openCases("C01-cloud-codecs")

    private fun cases(kind: String) = sealed.filter { it.kind == kind }.also { assertTrue(it.isNotEmpty(), kind) }
    private fun SwiftVectors.Case.uuid(key: String): UUID = Uuids.parse(string(key))!!
    private fun SwiftVectors.Case.origin(): CloudOrigin = CloudOrigin.of(string("server"))!!

    @Test
    fun accountKeysAreReadAsSwiftReadsThem() {
        for (case in cases("account-key")) {
            val input = case.text("input")
            val key = CloudAccountKey.typed(input)
            assertEquals(case.stringOrNull("canonical"), key?.canonical, case.label)
            assertEquals(case.stringOrNull("display"), key?.displayForm, case.label)
            assertEquals(case.boolean("isCanonicalForm"), CloudAccountKey.canonical(input) != null, case.label)
        }
        for (case in cases("account-id")) assertEquals(case.string("display"), CloudDisplayIds.account(case.uuid("accountID")))
        // From SnippetsCloudNativeAuthTests; that Swift file cannot be linked to the vector tool.
        assertEquals("1A60C0E7", CloudDisplayIds.library(
            UUID.fromString("00000000-0000-4000-8000-000000000010"), UUID.fromString("00000000-0000-4000-8000-000000000001"),
        ))
    }

    @Test
    fun identitiesOfAccountsAndDataSetsAreSwifts() {
        for (case in cases("scope-identity")) {
            val scope = CloudScope(
                case.uuid("serverInstanceID"), case.uuid("spaceID"), case.string("scopeBinding"),
                case.uuid("datasetGeneration"), UUID.randomUUID(),
            )
            assertContentEquals(case.bytes("accountHex"), scope.accountIdentity(case.origin()).data, case.label)
            assertContentEquals(case.bytes("datasetHex"), scope.datasetIdentity(case.origin()).data, case.label)
        }
    }

    @Test
    fun payloadsAreSwiftsByteForByte() {
        val case = cases("payloads").single()
        val now = case.string("now").toLong()
        val recipient = CloudRecipient(case.bytes("nonceHex"), case.bytes("publicKeyHex"))
        val draft = CloudPairingDraft(recipient, case.bytes("privateKeyHex"))
        val pairing = CloudPairingInvitation.create(
            case.origin(), case.uuid("spaceID"), case.uuid("pairingID"), recipient, now + 300, now)
        val request = CloudDeviceSignInRequest.create(case.origin(), case.uuid("pairingID"), recipient, now + 600, now)
        assertEquals(case.string("confirmationCode"), recipient.confirmationCode)
        assertContentEquals(case.bytes("recipientKeyHashHex"), recipient.keyHash)
        assertEquals(case.string("pairingPayload"), pairing.payload())
        assertEquals(case.string("deviceSignInPayload"), request.payload())
        assertEquals(pairing, CloudPairingInvitation.parse(pairing.payload(), now))
        assertEquals(request, CloudDeviceSignInRequest.parse(request.payload(), now))

        fun same(key: String, json: ByteArray) = assertEquals(case.string(key), Utf8.decodeStrict(json), key)
        val waiting = CloudPendingPairing(draft, pairing)
        val signIn = CloudPendingDeviceSignIn(draft, request, case.string("pollToken"))
        val approval = CloudPendingDeviceApproval(request, null)
        val approvalOfPairing = CloudPendingDeviceApproval(request, pairing)
        same("pendingPairing", waiting.toJson())
        same("pendingDeviceSignIn", signIn.toJson())
        same("pendingApproval", approval.toJson())
        same("pendingApprovalWithPairing", approvalOfPairing.toJson())
        assertEquals(waiting, CloudPendingPairing.parse(waiting.toJson(), now))
        assertEquals(signIn, CloudPendingDeviceSignIn.parse(signIn.toJson(), now))
        assertEquals(approval, CloudPendingDeviceApproval.parse(approval.toJson(), now))
        assertEquals(approvalOfPairing, CloudPendingDeviceApproval.parse(approvalOfPairing.toJson(), now))
    }

    @Test
    fun payloadsOfOthersAreJudgedAsSwiftJudgesThem() {
        for (case in cases("parse-pairing") + cases("parse-device")) {
            val now = case.string("now").toLong()
            val read = {
                if (case.kind == "parse-pairing") CloudPairingInvitation.parse(case.string("payload"), now).payload()
                else CloudDeviceSignInRequest.parse(case.string("payload"), now).payload()
            }
            val outcome = try {
                read()
            } catch (failure: CloudKeyFailure) {
                if (failure is CloudKeyFailure.Expired) "expired" else "refused"
            }
            val expected = when {
                case.has("ok") -> case.string("ok")
                case.string("error").endsWith(".expired") -> "expired"
                else -> "refused"
            }
            assertEquals(expected, outcome, case.label)
        }
        for (case in cases("poll-token")) {
            assertEquals(case.boolean("isValid"), CloudPendingDeviceSignIn.isPollToken(case.string("token")), case.label)
        }
        val payloads = cases("payloads").single()
        val request = CloudDeviceSignInRequest.parse(payloads.string("deviceSignInPayload"), payloads.string("now").toLong())
        for (case in cases("pairing-seconds")) {
            assertEquals(case.int("seconds"), request.pairingSeconds(request.expiresAt - case.string("left").toLong()), case.label)
        }
    }

    @Test
    fun pairingEnvelopesAreSwiftsAndOpen() {
        val case = cases("pairing-envelope").single()
        val invitation = CloudPairingInvitation.parse(case.string("pairingPayload"), case.string("now").toLong())
        assertContentEquals(case.bytes("aadHex"), CloudKeyEnvelopes.pairingAad(invitation))
        val sender = P256.KeyPair(case.bytes("senderPublicKeyHex"), case.bytes("senderPrivateKeyHex"))
        val envelope = CloudKeyEnvelopes.sealForPairing(
            PortableKeyBundle(case.bytes("materialHex")), invitation, sender, NonceSource { case.bytes("sealNonceHex") })
        assertEquals(case.string("envelope"), Utf8.decodeStrict(envelope))
        for (each in listOf(case, open.single { it.kind == "pairing-envelope" })) {
            val asked = CloudPairingInvitation.parse(each.string("pairingPayload"), each.string("now").toLong())
            val pending = CloudPendingPairing(CloudPairingDraft(asked.recipient, each.bytes("privateKeyHex")), asked)
            val bundle = CloudKeyEnvelopes.openPairing(Utf8.encode(each.string("envelope")), pending)
            assertContentEquals(each.bytes("materialHex"), bundle.material(), each.label)
        }
    }

    @Test
    fun recoveryKitsAndEnvelopesAreSwiftsAndOpen() {
        val case = cases("recovery-kit").single()
        val kit = CloudRecoveryKit(case.origin(), case.uuid("spaceID"), case.int("keyEpoch"), case.bytes("secretHex"))
        assertEquals(case.string("payload"), kit.payload())
        assertEquals(case.string("code"), kit.code)
        assertContentEquals(case.bytes("aadHex"), CloudKeyEnvelopes.recoveryAad(kit))
        assertContentEquals(case.bytes("envelopeHex"), CloudKeyEnvelopes.sealForRecovery(
            PortableKeyBundle(case.bytes("materialHex")), kit, NonceSource { case.bytes("sealNonceHex") }))
        for (each in listOf(case, open.single { it.kind == "recovery-kit" })) {
            val scanned = CloudRecoveryKit.parse(each.string("payload"))
            val typed = CloudRecoveryKit.ofCode(each.string("code"), scanned.server, scanned.spaceId, scanned.keyEpoch)
            assertEquals(scanned, typed)
            assertContentEquals(each.bytes("materialHex"), CloudKeyEnvelopes.openRecovery(each.bytes("envelopeHex"), typed).material())
        }
        for (code in cases("recovery-code")) {
            val secret = try {
                Bytes.toHex(CloudRecoveryKit.ofCode(code.text("input"), kit.server, kit.spaceId, 1).secret)
            } catch (_: CloudKeyFailure.InvalidFormat) {
                null
            }
            assertEquals(if (code.has("ok")) code.string("ok") else null, secret, code.label)
        }
    }

    @Test
    fun libraryActionsAreSignedWithSwiftsKey() {
        val case = cases("action-authority").single()
        val material = case.bytes("materialHex")
        val publicKey = LibraryActionAuthority.publicKey(material, case.origin(), case.uuid("serverInstanceID"), case.uuid("spaceID"))
        assertContentEquals(case.bytes("publicKeyHex"), publicKey)
        assertContentEquals(case.bytes("recoveryHashFirstHex"), LibraryActionAuthority.recoveryHash(7, null, case.bytes("ciphertextHex")))
        assertContentEquals(case.bytes("recoveryHashReplaceHex"), LibraryActionAuthority.recoveryHash(7, 3, case.bytes("ciphertextHex")))
        assertContentEquals(case.bytes("pairingHashHex"), LibraryActionAuthority.pairingHash(
            case.uuid("pairingID"), case.bytes("recipientKeyHashHex"), case.bytes("pairingCiphertextHex")))
        val proof = open.single { it.kind == "action-proof" }
        val message = Utf8.encode("snippets-library-action-proof-v1\n") + proof.bytes("nonceHex")
        assertTrue(JdkEd25519.verifies(proof.bytes("publicKeyHex"), message, proof.bytes("signatureHex")))
        val own = LibraryActionAuthority.sign(
            proof.bytes("nonceHex"), UUID.randomUUID(), material, case.origin(), case.uuid("serverInstanceID"), case.uuid("spaceID"))
        assertTrue(JdkEd25519.verifies(publicKey, message, own.signature))
    }

    /** Kotlin to Swift: `tools/swift-interop/checks/cloud-codecs.sh` has the shipping code read this file. */
    @Test
    fun writesWhatSwiftChecks() {
        val folder = System.getenv("CLOUD_CODECS_DIR") ?: return
        val now = System.currentTimeMillis() / 1_000
        val server = assertNotNull(CloudOrigin.of("https://sync.example"))
        val space = UUID.randomUUID()
        val material = Bytes.random(64)
        val bundle = PortableKeyBundle(material)
        val draft = CloudPairingDraft.create()
        val pending = CloudPendingPairing(
            draft, CloudPairingInvitation.create(server, space, UUID.randomUUID(), draft.recipient, now + 500, now))
        val request = CloudDeviceSignInRequest.create(server, UUID.randomUUID(), draft.recipient, now + 500, now)
        val signIn = CloudPendingDeviceSignIn(draft, request, "sn_d_" + Base64Url.encode(Bytes.random(32)))
        val kit = CloudRecoveryKit(server, space, 3, Bytes.random(32))
        val instance = UUID.randomUUID()
        val challenge = Bytes.random(32)
        val file = CloudJson.encode(
            "materialHex" to Bytes.toHex(material).json,
            "pendingPairing" to Utf8.decodeStrict(pending.toJson())!!.json,
            "pairingPayload" to pending.invitation.payload().json,
            "pairingEnvelope" to Utf8.decodeStrict(CloudKeyEnvelopes.sealForPairing(bundle, pending.invitation))!!.json,
            "deviceSignInPayload" to request.payload().json,
            "confirmationCode" to request.confirmationCode.json,
            "pendingDeviceSignIn" to Utf8.decodeStrict(signIn.toJson())!!.json,
            "recoveryPayload" to kit.payload().json,
            "recoveryCode" to kit.code.json,
            "recoveryEnvelopeHex" to Bytes.toHex(CloudKeyEnvelopes.sealForRecovery(bundle, kit)).json,
            "serverInstanceID" to instance.json,
            "publicKeyHex" to Bytes.toHex(LibraryActionAuthority.publicKey(material, server, instance, space)).json,
            "challengeHex" to Bytes.toHex(challenge).json,
            "signatureHex" to Bytes.toHex(
                LibraryActionAuthority.sign(challenge, UUID.randomUUID(), material, server, instance, space).signature).json,
        )
        File(folder, "kotlin-cloud.json").writeBytes(file)
    }
}
