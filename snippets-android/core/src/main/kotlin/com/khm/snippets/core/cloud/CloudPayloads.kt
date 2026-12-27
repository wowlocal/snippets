package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Base64Url
import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.P256
import com.khm.snippets.core.crypto.Utf8
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID

// The texts two devices of one account show each other, and what this device keeps while it
// waits for the other (`LibraryKeyBootstrap.swift`, server ADR 0007). Proven against Swift by
// vector `C01`.

/** Why a payload, an envelope or a kit cannot be used. */
sealed class CloudKeyFailure(message: String) : Exception(message) {
    class InvalidFormat : CloudKeyFailure("not in a format this build understands")

    /** It was good once, or this device's clock is wrong. */
    class Expired : CloudKeyFailure("expired")

    /** It does not open: another key, another library, or it was changed on its way. */
    class Cryptographic : CloudKeyFailure("does not authenticate")

    override fun equals(other: Any?): Boolean = other is CloudKeyFailure && javaClass == other.javaClass
    override fun hashCode(): Int = javaClass.hashCode()
}

internal fun invalidFormat(): Nothing = throw CloudKeyFailure.InvalidFormat()

internal object CloudPayload {
    const val MAXIMUM_BYTES = 4_096
    const val NONCE_BYTES = 32

    /** Ten minutes and the 30 seconds that two clocks may differ by. */
    fun requireCurrent(expiresAt: Long, now: Long) {
        if (expiresAt <= now - 30 || expiresAt > now + 630) throw CloudKeyFailure.Expired()
    }

    fun encoded(vararg members: Pair<String, JsonValue>): String {
        val data = CloudJson.encode(*members)
        if (data.size > MAXIMUM_BYTES) invalidFormat()
        return Utf8.decodeStrict(data) ?: invalidFormat()
    }

    fun decoded(payload: String, keys: Set<String>): CloudFields {
        val data = Utf8.encodeStrict(payload) ?: invalidFormat()
        if (data.size > MAXIMUM_BYTES) invalidFormat()
        return CloudJson.exact(data, keys, ::invalidFormat)
    }

    fun origin(fields: CloudFields): CloudOrigin = CloudOrigin.of(fields.text("server")) ?: invalidFormat()
}

/** The public half of what a device makes to receive the library's key: a nonce and a P-256 key. */
internal class CloudRecipient(nonce: ByteArray, publicKey: ByteArray) {
    val nonce: ByteArray = nonce.copyOf()
    val publicKey: ByteArray = publicKey.copyOf()

    init {
        if (nonce.size != CloudPayload.NONCE_BYTES || !P256.isPublicKey(publicKey)) invalidFormat()
    }

    /**
     * What both screens show, so that a person sees that they talk to each other. The server
     * computes the same from the same bytes (its authentication tag).
     */
    val confirmationCode: String
        get() {
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(Bytes.concat(Utf8.encode("snippets-pairing-confirm-v1"), nonce, publicKey))
            return String(CharArray(8) { CloudBase32.ALPHABET[digest[it].toInt() and 31] })
        }

    val keyHash: ByteArray get() = MessageDigest.getInstance("SHA-256").digest(publicKey)

    override fun equals(other: Any?): Boolean =
        other is CloudRecipient && nonce.contentEquals(other.nonce) && publicKey.contentEquals(other.publicKey)

    override fun hashCode(): Int = nonce.contentHashCode()
    override fun toString(): String = "CloudRecipient(redacted)"
}

/** [recipient] with its private key. Kept in this device's secret storage until the key has arrived. */
internal class CloudPairingDraft(val recipient: CloudRecipient, privateKey: ByteArray) {
    val privateKey: ByteArray = privateKey.copyOf()

    init {
        if (!P256.isPair(this.privateKey, recipient.publicKey)) invalidFormat()
    }

    fun toJson(): JsonValue = JsonValue.obj(
        "nonce" to recipient.nonce.base64Json(),
        "privateKey" to privateKey.base64Json(),
        "recipientPublicKey" to recipient.publicKey.base64Json(),
    )

    override fun equals(other: Any?): Boolean =
        other is CloudPairingDraft && recipient == other.recipient && privateKey.contentEquals(other.privateKey)

    override fun hashCode(): Int = recipient.hashCode()
    override fun toString(): String = "CloudPairingDraft(redacted)"

    companion object {
        val KEYS = setOf("recipientPublicKey", "nonce", "privateKey")

        fun create(): CloudPairingDraft {
            val pair = P256.generate()
            return CloudPairingDraft(CloudRecipient(Bytes.random(CloudPayload.NONCE_BYTES), pair.publicKey), pair.privateKey)
        }

        fun of(fields: CloudFields): CloudPairingDraft =
            CloudPairingDraft(CloudRecipient(fields.bytes("nonce"), fields.bytes("recipientPublicKey")), fields.bytes("privateKey"))
    }
}

/** The QR text with which a signed-in device without the library's key asks another one for it. */
internal data class CloudPairingInvitation(
    val server: CloudOrigin,
    val spaceId: UUID,
    val pairingId: UUID,
    val recipient: CloudRecipient,
    /** Seconds since 1970. */
    val expiresAt: Long,
) {
    val confirmationCode: String get() = recipient.confirmationCode

    fun payload(): String = CloudPayload.encoded(
        "schemaVersion" to SCHEMA_VERSION.json, "kind" to KIND.json, "server" to server.text.json,
        "spaceId" to spaceId.json, "pairingId" to pairingId.json, "nonce" to recipient.nonce.base64UrlJson(),
        "recipientPublicKey" to recipient.publicKey.base64UrlJson(), "expiresAt" to expiresAt.json,
    )

    override fun toString(): String = "CloudPairingInvitation(redacted)"

    companion object {
        const val KIND = "snippets-pairing"
        private const val SCHEMA_VERSION = 2
        private val KEYS =
            setOf("schemaVersion", "kind", "server", "spaceId", "pairingId", "nonce", "recipientPublicKey", "expiresAt")

        @Throws(CloudKeyFailure::class)
        fun create(server: CloudOrigin, spaceId: UUID, pairingId: UUID, recipient: CloudRecipient, expiresAt: Long, now: Long): CloudPairingInvitation {
            CloudPayload.requireCurrent(expiresAt, now)
            return CloudPairingInvitation(server, spaceId, pairingId, recipient, expiresAt)
        }

        @Throws(CloudKeyFailure::class)
        fun parse(payload: String, now: Long): CloudPairingInvitation {
            val fields = CloudPayload.decoded(payload, KEYS)
            if (fields.int("schemaVersion") != SCHEMA_VERSION || fields.text("kind") != KIND) invalidFormat()
            return create(
                CloudPayload.origin(fields), fields.uuid("spaceId"), fields.uuid("pairingId"),
                CloudRecipient(fields.urlBytes("nonce"), fields.urlBytes("recipientPublicKey")), fields.long("expiresAt"), now,
            )
        }
    }
}

/** This device's request for the library's key, while the other one has not answered. */
internal class CloudPendingPairing(val draft: CloudPairingDraft, val invitation: CloudPairingInvitation) {
    init {
        if (draft.recipient != invitation.recipient) invalidFormat()
    }

    fun toJson(): ByteArray = CloudJson.encode("draft" to draft.toJson(), "invitationPayload" to invitation.payload().json)

    override fun equals(other: Any?): Boolean =
        other is CloudPendingPairing && draft == other.draft && invitation == other.invitation

    override fun hashCode(): Int = invitation.hashCode()
    override fun toString(): String = "CloudPendingPairing(redacted)"

    companion object {
        @Throws(CloudKeyFailure::class)
        fun parse(json: ByteArray, now: Long): CloudPendingPairing {
            if (json.size > CloudPayload.MAXIMUM_BYTES) invalidFormat()
            val fields = CloudJson.exact(json, setOf("draft", "invitationPayload"), ::invalidFormat)
            val draft = CloudPairingDraft.of(fields.fields("draft", CloudPairingDraft.KEYS))
            return CloudPendingPairing(draft, CloudPairingInvitation.parse(fields.text("invitationPayload"), now))
        }
    }
}

/**
 * The QR text with which a signed-out device asks one that is signed in to let it in. It holds
 * nothing that lets anybody else in: the poll token, the only way to claim the sign-in, stays
 * on the asking device.
 */
internal data class CloudDeviceSignInRequest(
    val server: CloudOrigin,
    val requestId: UUID,
    val recipient: CloudRecipient,
    val expiresAt: Long,
) {
    /** The same as that of the pairing the other device makes for this [recipient]. */
    val confirmationCode: String get() = recipient.confirmationCode

    fun payload(): String = CloudPayload.encoded(
        "expiresAt" to expiresAt.json, "kind" to KIND.json, "nonce" to recipient.nonce.base64UrlJson(),
        "recipientPublicKey" to recipient.publicKey.base64UrlJson(), "requestId" to requestId.json,
        "schemaVersion" to SCHEMA_VERSION.json, "server" to server.text.json,
    )

    /**
     * How long the pairing for this request has to live: `clamp(expiresAt - now - 5, 60, 600)`.
     */
    fun pairingSeconds(now: Long): Int = (expiresAt - now - 5).coerceIn(60, 600).toInt()

    override fun toString(): String = "CloudDeviceSignInRequest(redacted)"

    companion object {
        const val KIND = "snippets-device-sign-in"
        const val SCHEMA_VERSION = 1
        private val KEYS = setOf("expiresAt", "kind", "nonce", "recipientPublicKey", "requestId", "schemaVersion", "server")

        @Throws(CloudKeyFailure::class)
        fun create(server: CloudOrigin, requestId: UUID, recipient: CloudRecipient, expiresAt: Long, now: Long): CloudDeviceSignInRequest {
            CloudPayload.requireCurrent(expiresAt, now)
            return CloudDeviceSignInRequest(server, requestId, recipient, expiresAt)
        }

        @Throws(CloudKeyFailure::class)
        fun parse(payload: String, now: Long): CloudDeviceSignInRequest {
            val fields = CloudPayload.decoded(payload, KEYS)
            if (fields.int("schemaVersion") != SCHEMA_VERSION || fields.text("kind") != KIND) invalidFormat()
            val requestId = fields.uuid("requestId")
            // Only the one spelling, unlike the ids of a pairing.
            if (fields.text("requestId") != requestId.toString()) invalidFormat()
            return create(
                CloudPayload.origin(fields), requestId,
                CloudRecipient(fields.urlBytes("nonce"), fields.urlBytes("recipientPublicKey")), fields.long("expiresAt"), now,
            )
        }

        /** Whether what was scanned means to be such a request. [parse] tells whether it is one. */
        fun isMeantBy(payload: String): Boolean = cloudPayloadKind(payload) == KIND
    }
}

/** What a scanned or pasted text says it is; `null` when it says nothing. */
internal fun cloudPayloadKind(payload: String): String? = try {
    val data = Utf8.encode(payload)
    if (data.size > CloudPayload.MAXIMUM_BYTES) null else CloudJson.open(data, ::invalidFormat).ifPresent("kind") { text(it) }
} catch (_: CloudKeyFailure) {
    null
}

/** The asking device's side of a [request] that has not been answered. */
internal class CloudPendingDeviceSignIn(
    val draft: CloudPairingDraft,
    val request: CloudDeviceSignInRequest,
    /** Claims the sign-in once it is approved. Whoever has it is let in. */
    val pollToken: String,
) {
    init {
        if (draft.recipient != request.recipient || !isPollToken(pollToken)) invalidFormat()
    }

    fun toJson(): ByteArray = CloudJson.encode(
        "schemaVersion" to CloudDeviceSignInRequest.SCHEMA_VERSION.json, "draft" to draft.toJson(),
        "requestPayload" to request.payload().json, "pollToken" to pollToken.json,
    )

    /** The pairing the approving device made for this request, as if this device had asked for it itself. */
    @Throws(CloudKeyFailure::class)
    fun pendingPairing(spaceId: UUID, pairingId: UUID, expiresAt: Long, now: Long): CloudPendingPairing =
        CloudPendingPairing(draft, CloudPairingInvitation.create(request.server, spaceId, pairingId, draft.recipient, expiresAt, now))

    override fun equals(other: Any?): Boolean =
        other is CloudPendingDeviceSignIn && draft == other.draft && request == other.request && pollToken == other.pollToken

    override fun hashCode(): Int = request.hashCode()
    override fun toString(): String = "CloudPendingDeviceSignIn(redacted)"

    companion object {
        private val KEYS = setOf("schemaVersion", "draft", "requestPayload", "pollToken")

        @Throws(CloudKeyFailure::class)
        fun parse(json: ByteArray, now: Long): CloudPendingDeviceSignIn {
            if (json.size > CloudPayload.MAXIMUM_BYTES * 2) invalidFormat()
            val fields = CloudJson.exact(json, KEYS, ::invalidFormat)
            if (fields.int("schemaVersion") != CloudDeviceSignInRequest.SCHEMA_VERSION) invalidFormat()
            val draft = CloudPairingDraft.of(fields.fields("draft", CloudPairingDraft.KEYS))
            return CloudPendingDeviceSignIn(draft, CloudDeviceSignInRequest.parse(fields.text("requestPayload"), now), fields.text("pollToken"))
        }

        /** `sn_d_` and the Base64url of 32 bytes. */
        fun isPollToken(value: String): Boolean {
            if (value.length != 48 || !value.startsWith("sn_d_")) return false
            val symbols = value.substring(5)
            val bytes = Base64Url.decode(symbols) ?: return false
            return bytes.size == 32 && Base64Url.encode(bytes) == symbols
        }
    }
}

/**
 * The approving device's side of a [request]. Written before anything is sent, and again with
 * the [pairing] before that is approved, so that an approval that was cut short goes on with
 * the same pairing instead of making another one.
 */
internal class CloudPendingDeviceApproval(val request: CloudDeviceSignInRequest, val pairing: CloudPairingInvitation?) {
    init {
        if (pairing != null && (pairing.server != request.server || pairing.recipient != request.recipient)) invalidFormat()
    }

    fun toJson(): ByteArray = CloudJson.encode(
        "schemaVersion" to CloudDeviceSignInRequest.SCHEMA_VERSION.json, "requestPayload" to request.payload().json,
        "pairingPayload" to pairing.orJsonNull { it.payload().json },
    )

    override fun equals(other: Any?): Boolean =
        other is CloudPendingDeviceApproval && request == other.request && pairing == other.pairing

    override fun hashCode(): Int = request.hashCode()
    override fun toString(): String = "CloudPendingDeviceApproval(redacted)"

    companion object {
        private val KEYS = setOf("schemaVersion", "requestPayload", "pairingPayload")

        @Throws(CloudKeyFailure::class)
        fun parse(json: ByteArray, now: Long): CloudPendingDeviceApproval {
            if (json.size > CloudPayload.MAXIMUM_BYTES * 2) invalidFormat()
            val fields = CloudJson.exact(json, KEYS, ::invalidFormat)
            if (fields.int("schemaVersion") != CloudDeviceSignInRequest.SCHEMA_VERSION) invalidFormat()
            return CloudPendingDeviceApproval(
                CloudDeviceSignInRequest.parse(fields.text("requestPayload"), now),
                fields.ifPresent("pairingPayload") { CloudPairingInvitation.parse(text(it), now) },
            )
        }
    }
}

/**
 * What the user saves to get the library back without another device: a secret that opens the
 * recovery envelope on the server, as a QR text and as a code to type.
 */
internal class CloudRecoveryKit(val server: CloudOrigin, val spaceId: UUID, val keyEpoch: Int, secret: ByteArray) {
    val secret: ByteArray = secret.copyOf()

    init {
        if (keyEpoch <= 0 || secret.size != SECRET_BYTES) invalidFormat()
    }

    val code: String get() = CloudBase32.encode(secret).chunked(4).joinToString("-")

    fun payload(): String = CloudPayload.encoded(
        "schemaVersion" to SCHEMA_VERSION.json, "kind" to KIND.json, "server" to server.text.json, "spaceId" to spaceId.json,
        "keyEpoch" to keyEpoch.json, "secret" to secret.base64UrlJson(),
    )

    override fun equals(other: Any?): Boolean = other is CloudRecoveryKit && server == other.server &&
        spaceId == other.spaceId && keyEpoch == other.keyEpoch && Bytes.constantTimeEquals(secret, other.secret)

    override fun hashCode(): Int = spaceId.hashCode()
    override fun toString(): String = "CloudRecoveryKit(redacted)"

    companion object {
        const val KIND = "snippets-recovery"
        const val SECRET_BYTES = 32
        private const val SCHEMA_VERSION = 1
        private val KEYS = setOf("schemaVersion", "kind", "server", "spaceId", "keyEpoch", "secret")

        @Throws(CloudKeyFailure::class)
        fun parse(payload: String): CloudRecoveryKit {
            val fields = CloudPayload.decoded(payload, KEYS)
            if (fields.int("schemaVersion") != SCHEMA_VERSION || fields.text("kind") != KIND) invalidFormat()
            return CloudRecoveryKit(CloudPayload.origin(fields), fields.uuid("spaceId"), fields.int("keyEpoch"), fields.urlBytes("secret"))
        }

        /** The code alone does not name its library; [server], [spaceId] and [keyEpoch] come from the account. */
        @Throws(CloudKeyFailure::class)
        fun ofCode(code: String, server: CloudOrigin, spaceId: UUID, keyEpoch: Int): CloudRecoveryKit {
            val secret = CloudBase32.decode(code)?.takeIf { it.size == SECRET_BYTES } ?: invalidFormat()
            return CloudRecoveryKit(server, spaceId, keyEpoch, secret)
        }
    }
}

/** 32 bytes as 52 symbols that are hard to mistake for each other. */
internal object CloudBase32 {
    const val ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789"
    private const val CODE_SYMBOLS = 52

    fun encode(bytes: ByteArray): String {
        val out = StringBuilder((bytes.size * 8 + 4) / 5)
        var buffer = 0
        var bits = 0
        for (byte in bytes) {
            buffer = (buffer shl 8) or (byte.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                out.append(ALPHABET[(buffer ushr bits) and 31])
            }
        }
        if (bits > 0) out.append(ALPHABET[(buffer shl (5 - bits)) and 31])
        return out.toString()
    }

    /** `null` unless it is the one way to write some 32 bytes; case, `-` and white space do not count. */
    fun decode(code: String): ByteArray? {
        val symbols = code.uppercase(Locale.ROOT).filter { it != '-' && !it.isWhitespace() }
        if (symbols.length != CODE_SYMBOLS) return null
        val out = ByteArray(symbols.length * 5 / 8)
        var count = 0
        var buffer = 0
        var bits = 0
        for (symbol in symbols) {
            val value = ALPHABET.indexOf(symbol)
            if (value < 0) return null
            buffer = (buffer shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out[count++] = (buffer ushr bits).toByte()
            }
        }
        return out.takeIf { encode(it) == symbols }
    }
}
