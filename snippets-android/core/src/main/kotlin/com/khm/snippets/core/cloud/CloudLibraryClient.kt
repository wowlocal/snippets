package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.wire.PortableKeyBundle
import com.khm.snippets.core.wire.SyncEnvelope
import java.util.UUID

/** One library of the account as the server lists it. */
internal class CloudSpace(val scope: CloudScope, val role: CloudRole, val keyEpoch: Int) {
    override fun toString(): String = "CloudSpace(redacted)"

    companion object {
        fun read(fields: CloudFields): CloudSpace {
            val scope = CloudScope.read(fields.fields("scope"), CloudFailure.Companion::invalidAnswer)
            val epoch = fields.int("keyEpoch")
            if (epoch <= 0) CloudFailure.invalidAnswer()
            return CloudSpace(scope, CloudRole.of(fields.text("role")) ?: CloudFailure.invalidAnswer(), epoch)
        }
    }
}

/** The libraries of an account. */
internal class CloudSpaces(private val http: CloudHttp, access: CloudAccess, private val serverInstanceId: UUID) {
    private val authorized = CloudAuthorizedHttp(http, access)

    suspend fun list(): List<CloudSpace> {
        val spaces = body(authorized.send("GET", "v2/spaces", maximumBytes = MAXIMUM_LIST_BYTES), 200).objects("spaces").map(::checked)
        if (spaces.distinctBy { it.scope.spaceId }.size != spaces.size) CloudFailure.invalidAnswer()
        return spaces
    }

    /** `null` when there is no such library for this account. */
    suspend fun get(spaceId: UUID): CloudSpace? {
        val answer = authorized.send("GET", "v2/spaces/$spaceId", maximumBytes = MAXIMUM_BYTES)
        if (answer.code == CloudFailure.Code.NOT_FOUND || answer.code == CloudFailure.Code.FORBIDDEN) return null
        val space = checked(body(answer, 200))
        return if (space.scope.spaceId == spaceId) space else CloudFailure.invalidAnswer()
    }

    /**
     * The account's first library. The key makes that the same one however often this is asked, on
     * whichever device: the server knows it by account, and every client uses this one.
     */
    suspend fun createFirst(): CloudSpace {
        val answer = authorized.send("POST", "v2/spaces", maximumBytes = MAXIMUM_BYTES, headers = listOf("Idempotency-Key" to FIRST_LIBRARY))
        return checked(body(answer, 201, 200))
    }

    private fun checked(fields: CloudFields): CloudSpace =
        CloudSpace.read(fields).also { if (it.scope.serverInstanceId != serverInstanceId) CloudFailure.invalidAnswer() }

    private companion object {
        const val FIRST_LIBRARY = "7b28d156-77fd-4f7f-bdf3-234f7d97ac91"
        const val MAXIMUM_BYTES = 64 * 1_024
        const val MAXIMUM_LIST_BYTES = 1_024 * 1_024
    }
}

internal fun body(answer: CloudAnswer, vararg expected: Int): CloudFields = when {
    answer.status in expected -> answer.fields()
    answer.isSuccess -> CloudFailure.invalidAnswer()
    else -> throw answer.failure()
}

/** The recovery envelope at the server, and the scope it was read in. */
internal class CloudRecoveryState(val scope: CloudScope, val keyEpoch: Int, val envelope: Envelope?) {
    class Envelope(val version: Int, val keyEpoch: Int, val ciphertext: ByteArray) {
        val hash: String get() = SyncEnvelope.sha256Hex(ciphertext)
        fun isThatOf(pending: CloudPendingRecovery) = keyEpoch == pending.kit.keyEpoch && ciphertext.contentEquals(pending.ciphertext)
    }
}

/** A device's request for the library's key as the server has it. */
internal class CloudPairing(val id: UUID, val recipient: CloudRecipient, val isApproved: Boolean, val expiresAt: Long) {
    override fun toString(): String = "CloudPairing(redacted)"
}

/**
 * What a device does with the key of [library] at the server: gives an empty library its first
 * envelope, replaces the envelope, passes the key to another device (`SnippetsCloudBootstrapClient.swift`).
 *
 * Every answer has to be for the membership this device has chosen; anything else is
 * [CloudProblem.SCOPE_REVIEW_REQUIRED] and nothing is made of it.
 */
internal class CloudLibraryClient(private val http: CloudHttp, access: CloudAccess, val library: CloudLibrary, private val now: () -> Long) {
    private val authorized = CloudAuthorizedHttp(http, access)
    private val origin get() = http.origin

    private suspend fun exchange(method: String, path: String, vararg members: Pair<String, JsonValue>): CloudAnswer {
        val body = if (members.isEmpty()) null else CloudJson.encode(*members)
        return authorized.send(method, "v2/spaces/${library.spaceId}/$path", body, MAXIMUM_BYTES)
    }

    private suspend fun send(method: String, path: String, vararg members: Pair<String, JsonValue>): CloudFields =
        body(exchange(method, path, *members), 200)

    /**
     * Requires that [expiresAt] of [answer] is [ahead] seconds from now. When it is so by the clock
     * the server has dated the answer with, this device's own is wrong, and only the user can help.
     */
    private fun requireInTime(expiresAt: Long, ahead: LongRange, answer: CloudAnswer) {
        if (expiresAt - now() in ahead) return
        val sentAt = answer.sentAt
        if (sentAt != null && expiresAt - sentAt in ahead) fail(CloudProblem.CLOCK_WRONG) else CloudFailure.invalidAnswer()
    }

    private fun scopeOf(answer: CloudFields): CloudScope {
        val scope = CloudScope.read(answer.fields("scope"), CloudFailure.Companion::invalidAnswer)
        if (scope.spaceId != library.spaceId) CloudFailure.invalidAnswer()
        if (scope.serverInstanceId != library.serverInstanceId || scope.scopeBinding != library.scopeBinding) fail(CloudProblem.SCOPE_REVIEW_REQUIRED)
        return scope
    }

    // Recovery

    suspend fun recovery(): CloudRecoveryState = recoveryOf(send("GET", "recovery-envelope"))

    private fun recoveryOf(answer: CloudFields): CloudRecoveryState {
        val scope = scopeOf(answer)
        val epoch = answer.int("keyEpoch")
        val envelope = answer.ifPresent("recovery") {
            val fields = fields(it)
            val ciphertext = fields.bytes("ciphertext")
            val version = fields.int("version")
            val isAcceptable = fields.text("purpose") == "recovery" && version > 0 && fields.int("keyEpoch") == epoch &&
                fields.text("algorithm") == CloudKeyEnvelopes.RECOVERY_ALGORITHM && ciphertext.size in 1..MAXIMUM_ENVELOPE_BYTES
            if (!isAcceptable) CloudFailure.invalidAnswer()
            CloudRecoveryState.Envelope(version, epoch, ciphertext)
        }
        return if (epoch > 0) CloudRecoveryState(scope, epoch, envelope) else CloudFailure.invalidAnswer()
    }

    /** Whether anything was ever stored in it. */
    suspend fun hasRecords(): Boolean {
        val answer = body(authorized.send("GET", "v2/spaces/${library.spaceId}/changes?limit=1", maximumBytes = MAXIMUM_PAGE_BYTES), 200)
        scopeOf(answer)
        return answer.array("records").isNotEmpty() || answer.bool("hasMore")
    }

    /**
     * Gives an empty library its key's public half and its first envelope, both or neither.
     *
     * @throws CloudFailure.Refused with `conflict` when it has them already.
     */
    suspend fun bootstrap(pending: CloudPendingRecovery) {
        val current = recovery()
        if (current.keyEpoch != pending.kit.keyEpoch) throw CloudFailure.Refused(CloudFailure.Code.CONFLICT)
        val answer = recoveryOf(
            send(
                "POST", "key-bootstrap",
                "expectedScope" to current.scope.toJson(),
                "publicKey" to publicKey(pending.newMaterial!!).base64Json(),
                "recovery" to JsonValue.obj(
                    "expectedVersion" to JsonValue.Null, "keyEpoch" to pending.kit.keyEpoch.json,
                    "algorithm" to CloudKeyEnvelopes.RECOVERY_ALGORITHM.json, "ciphertext" to pending.ciphertext.base64Json(),
                ),
            ),
        )
        if (answer.scope != current.scope || answer.envelope?.version != 1 || !answer.envelope.isThatOf(pending)) CloudFailure.invalidAnswer()
    }

    /** @throws CloudFailure.Refused with `conflict` when the envelope is not the expected one any more. */
    suspend fun replaceRecovery(pending: CloudPendingRecovery, material: ByteArray) {
        val expectedVersion = pending.expectedVersion!!
        val hash = LibraryActionAuthority.recoveryHash(pending.kit.keyEpoch, expectedVersion, pending.ciphertext)
        val proof = proof("replace_recovery", pending.kit.keyEpoch, hash, material)
        val answer = recoveryOf(
            send(
                "PUT", "recovery-envelope", "proof" to proof, "expectedVersion" to expectedVersion.json,
                "keyEpoch" to pending.kit.keyEpoch.json, "algorithm" to CloudKeyEnvelopes.RECOVERY_ALGORITHM.json,
                "ciphertext" to pending.ciphertext.base64Json(),
            ),
        )
        if (answer.envelope?.isThatOf(pending) != true) CloudFailure.invalidAnswer()
    }

    // The key's public half

    private fun publicKey(material: ByteArray): ByteArray =
        LibraryActionAuthority.publicKey(material, origin, library.serverInstanceId, library.spaceId)

    /** Whether [material] is the key of this library, and not one that some envelope merely contained. */
    suspend fun isKeyOfLibrary(material: ByteArray): Boolean {
        val answer = send("GET", "key-authority")
        scopeOf(answer)
        val registered = answer.ifPresent("publicKey") { bytes(it) } ?: return false
        return Bytes.constantTimeEquals(registered, publicKey(material))
    }

    private suspend fun proof(action: String, keyEpoch: Int, hash: ByteArray, material: ByteArray): JsonValue {
        val scope = recovery().also { if (it.keyEpoch != keyEpoch) throw CloudFailure.Refused(CloudFailure.Code.CONFLICT) }.scope
        val received = exchange(
            "POST", "key-challenges", "expectedScope" to scope.toJson(), "action" to action.json, "keyEpoch" to keyEpoch.json,
            "requestHash" to hash.base64Json(),
        )
        val answer = body(received, 200)
        val challenge = answer.fields("challenge")
        val nonce = challenge.bytes("nonce")
        // Signing anything the server likes would make the signature say something else.
        val isAsked = scopeOf(answer) == scope && challenge.text("action") == action && challenge.int("keyEpoch") == keyEpoch &&
            challenge.bytes("requestHash").contentEquals(hash) && nonce.size == LibraryActionAuthority.NONCE_BYTES
        if (!isAsked) CloudFailure.invalidAnswer()
        requireInTime(challenge.seconds("expiresAt"), 1..MAXIMUM_CHALLENGE_SECONDS, received)
        val signed = LibraryActionAuthority.sign(
            nonce, challenge.uuid("challengeId"), material, origin, library.serverInstanceId, library.spaceId,
        )
        return JsonValue.obj("challengeId" to signed.challengeId.json, "signature" to signed.signature.base64Json())
    }

    // Pairing

    suspend fun createPairing(recipient: CloudRecipient, seconds: Int): CloudPairing {
        val answer = exchange(
            "POST", "pairings", "recipientPublicKey" to recipient.publicKey.base64Json(), "nonce" to recipient.nonce.base64Json(),
            "expiresInSeconds" to seconds.json,
        )
        return pairingOf(answer, status = 201).also { if (it.recipient != recipient || it.isApproved) CloudFailure.invalidAnswer() }
    }

    suspend fun pairing(id: UUID): CloudPairing = pairingOf(exchange("GET", "pairings/$id")).also { if (it.id != id) CloudFailure.invalidAnswer() }

    private fun pairingOf(received: CloudAnswer, status: Int = 200): CloudPairing {
        val answer = body(received, status)
        scopeOf(answer)
        val fields = answer.fields("pairing")
        val recipient = try {
            CloudRecipient(fields.bytes("nonce"), fields.bytes("recipientPublicKey"))
        } catch (_: CloudKeyFailure) {
            CloudFailure.invalidAnswer()
        }
        val expiresAt = fields.seconds("expiresAt")
        val isApproved = when (fields.text("state")) {
            "pending" -> false
            "approved" -> true
            else -> CloudFailure.invalidAnswer()
        }
        // The key is only ever handed out by a claim.
        val isAcceptable = fields.text("authenticationTag") == recipient.confirmationCode && !fields.has("algorithm") && !fields.has("ciphertext")
        if (!isAcceptable) CloudFailure.invalidAnswer()
        requireInTime(expiresAt, PAIRING_SECONDS, received)
        return CloudPairing(fields.uuid("pairingId"), recipient, isApproved, expiresAt)
    }

    suspend fun deletePairing(id: UUID) {
        val answer = authorized.send("DELETE", "v2/spaces/${library.spaceId}/pairings/$id", maximumBytes = MAXIMUM_BYTES)
        if (!answer.isSuccess) throw answer.failure()
    }

    /** Seals [bundle] for the device behind [invitation] and leaves it at the server. */
    suspend fun approvePairing(invitation: CloudPairingInvitation, bundle: PortableKeyBundle) {
        val ciphertext = CloudKeyEnvelopes.sealForPairing(bundle, invitation)
        val keyHash = invitation.recipient.keyHash
        val hash = LibraryActionAuthority.pairingHash(invitation.pairingId, keyHash, ciphertext)
        val material = bundle.material()
        val proof = try {
            proof("approve_pairing", recovery().keyEpoch, hash, material)
        } finally {
            material.fill(0)
        }
        val answer = exchange(
            "PUT", "pairings/${invitation.pairingId}/approval", "proof" to proof, "recipientKeyHash" to keyHash.base64Json(),
            "algorithm" to CloudKeyEnvelopes.PAIRING_ALGORITHM.json, "ciphertext" to ciphertext.base64Json(),
        )
        val pairing = pairingOf(answer)
        if (pairing.id != invitation.pairingId || !pairing.isApproved) CloudFailure.invalidAnswer()
    }

    /** The envelope with the key. The server gives it to this account as often as it asks. */
    suspend fun claimPairing(id: UUID): ByteArray {
        val answer = send("POST", "pairings/$id/claim")
        scopeOf(answer)
        val ciphertext = answer.bytes("ciphertext")
        val isAcceptable = answer.uuid("pairingId") == id && answer.text("algorithm") == CloudKeyEnvelopes.PAIRING_ALGORITHM &&
            ciphertext.size in 1..MAXIMUM_ENVELOPE_BYTES
        return if (isAcceptable) ciphertext else CloudFailure.invalidAnswer()
    }

    /** Lets the device behind the sign-in [requestId] into this account, with the key that [pairingId] holds for it. */
    suspend fun approveDevice(requestId: UUID, pairingId: UUID) {
        val body = CloudJson.encode("spaceId" to library.spaceId.json, "pairingId" to pairingId.json)
        val answer = authorized.send("POST", "v2/auth/device-requests/$requestId/approval", body, MAXIMUM_BYTES)
        if (answer.isSuccess && (answer.status != 204 || answer.body.isNotEmpty())) CloudFailure.invalidAnswer()
        if (!answer.isSuccess) throw answer.failure()
    }

    private companion object {
        const val MAXIMUM_BYTES = 64 * 1_024

        /** One record at its largest. */
        const val MAXIMUM_PAGE_BYTES = 2 * 1_024 * 1_024
        const val MAXIMUM_ENVELOPE_BYTES = 4_096
        const val MAXIMUM_CHALLENGE_SECONDS = 330L
        val PAIRING_SECONDS = -29L..630L
    }
}
