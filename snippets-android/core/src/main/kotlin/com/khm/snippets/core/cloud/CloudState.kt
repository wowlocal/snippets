package com.khm.snippets.core.cloud

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.crypto.Uuids
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** The two tokens of a grant. Both are secrets of equal weight: the second one makes the first. */
internal class CloudTokens(val access: String, val refresh: String) {
    override fun toString(): String = "CloudTokens(redacted)"

    companion object {
        private val BYTES = 32..512

        fun isToken(value: String): Boolean = value.length in BYTES && value.all { it in '\u0021'..'\u007E' }

        fun read(fields: CloudFields, refuse: () -> Nothing): CloudTokens {
            val tokens = CloudTokens(fields.text("access_token"), fields.text("refresh_token"))
            return if (isToken(tokens.access) && isToken(tokens.refresh) && tokens.access != tokens.refresh) tokens else refuse()
        }
    }
}

/** A sign-in on this device. */
internal data class CloudSession(
    val tokens: CloudTokens,
    val accountId: UUID,
    /** Until when the access token may be sent, by this device's clock. */
    val accessExpiresAt: Long,
    /** `null` on a device that another one signed in: only who typed or made the key has it. */
    val accountKey: CloudAccountKey?,
    /** The server no longer renews it. It stays until the user signs in again or out. */
    val isEnded: Boolean = false,
) {
    override fun toString(): String = "CloudSession(redacted)"

    /** Also `false` when the clock was set back so far that the time of expiry says nothing. */
    fun isFresh(now: Long): Boolean = accessExpiresAt - now in RENEWAL_MARGIN_SECONDS + 1..MAXIMUM_ACCESS_SECONDS + RENEWAL_MARGIN_SECONDS

    fun toJson(): JsonValue = JsonValue.obj(
        "accessToken" to tokens.access.json, "refreshToken" to tokens.refresh.json, "accountId" to accountId.json,
        "accessExpiresAt" to accessExpiresAt.json, "accountKey" to accountKey.orJsonNull { it.canonical.json }, "isEnded" to isEnded.json,
    )

    companion object {
        const val RENEWAL_MARGIN_SECONDS = 60L
        const val MAXIMUM_ACCESS_SECONDS = 300L
        val KEYS = setOf("accessToken", "refreshToken", "accountId", "accessExpiresAt", "accountKey", "isEnded")

        /** The rest of a grant whose [tokens] are known already. */
        fun granted(tokens: CloudTokens, fields: CloudFields, accountKey: CloudAccountKey?, now: Long): CloudSession {
            val seconds = fields.long("expires_in")
            if (fields.text("token_type") != "Bearer" || seconds !in 1..MAXIMUM_ACCESS_SECONDS) CloudFailure.invalidAnswer()
            return CloudSession(tokens, fields.fields("account").uuid("id"), now + seconds, accountKey)
        }

        fun of(fields: CloudFields, refuse: () -> Nothing): CloudSession {
            val tokens = CloudTokens(fields.text("accessToken"), fields.text("refreshToken"))
            if (!CloudTokens.isToken(tokens.access) || !CloudTokens.isToken(tokens.refresh)) refuse()
            return CloudSession(
                tokens, fields.uuid("accountId"), fields.long("accessExpiresAt"),
                fields.ifPresent("accountKey") { CloudAccountKey.canonical(text(it)) ?: refuse() }, fields.bool("isEnded"),
            )
        }
    }
}

internal enum class CloudRole(val word: String, val canWrite: Boolean) {
    OWNER("owner", true), WRITER("writer", true), READER("reader", false);

    companion object {
        fun of(word: String): CloudRole? = entries.firstOrNull { it.word == word }
    }
}

/** The library this device has chosen, as the account's membership of it was at that moment. */
internal data class CloudLibrary(
    val serverInstanceId: UUID,
    val spaceId: UUID,
    val scopeBinding: String,
    val datasetGeneration: UUID,
    val role: CloudRole,
) {
    constructor(space: CloudSpace) :
        this(space.scope.serverInstanceId, space.scope.spaceId, space.scope.scopeBinding, space.scope.datasetGeneration, space.role)

    override fun toString(): String = "CloudLibrary(redacted)"
    fun address(origin: CloudOrigin) = CloudLibraryAddress(origin, serverInstanceId, spaceId)

    /** Whether it is the same library, perhaps in another membership of it. */
    fun isSameLibraryAs(other: CloudLibrary?): Boolean = other != null && serverInstanceId == other.serverInstanceId && spaceId == other.spaceId

    /** Whether what was begun with [other] may go on: only the role may have changed. */
    fun isSameMembershipAs(other: CloudLibrary?): Boolean = other != null && copy(role = other.role) == other

    fun toJson(): JsonValue = JsonValue.obj(
        "serverInstanceId" to serverInstanceId.json, "spaceId" to spaceId.json, "scopeBinding" to scopeBinding.json,
        "datasetGeneration" to datasetGeneration.json, "role" to role.word.json,
    )

    companion object {
        val KEYS = setOf("serverInstanceId", "spaceId", "scopeBinding", "datasetGeneration", "role")
        fun of(fields: CloudFields, refuse: () -> Nothing) = CloudLibrary(
            fields.uuid("serverInstanceId"), fields.uuid("spaceId"), fields.text("scopeBinding"), fields.uuid("datasetGeneration"),
            CloudRole.of(fields.text("role")) ?: refuse(),
        )
    }
}

/**
 * A recovery envelope on its way to the server. Kept until the server's answer is known: when the
 * answer is lost, only this can tell whether the envelope there is ours, and only this opens it.
 */
internal class CloudPendingRecovery(
    val kit: CloudRecoveryKit,
    val ciphertext: ByteArray,
    /** The version it replaces; `null` for the first one. */
    val expectedVersion: Int?,
    /** The key made for an empty library, which is installed here once the server has taken the envelope. */
    val newMaterial: ByteArray?,
) {
    override fun toString(): String = "CloudPendingRecovery(redacted)"

    fun toJson(): JsonValue = JsonValue.obj(
        "kitPayload" to kit.payload().json, "ciphertext" to ciphertext.base64Json(), "expectedVersion" to expectedVersion.orJsonNull { it.json },
        "newMaterial" to newMaterial.orJsonNull { it.base64Json() },
    )

    companion object {
        val KEYS = setOf("kitPayload", "ciphertext", "expectedVersion", "newMaterial")
        fun of(fields: CloudFields, refuse: () -> Nothing): CloudPendingRecovery {
            val expectedVersion = fields.ifPresent("expectedVersion") { int(it) }
            val newMaterial = fields.ifPresent("newMaterial") { bytes(it) }
            // An empty library gets its key with its first envelope, and never otherwise.
            if ((expectedVersion == null) != (newMaterial != null)) refuse()
            return CloudPendingRecovery(CloudRecoveryKit.parse(fields.text("kitPayload")), fields.bytes("ciphertext"), expectedVersion, newMaterial)
        }
    }
}

/** A kit the user has not proven to have saved. */
internal class CloudUnsavedKit(val kit: CloudRecoveryKit, /** The kit before it has stopped working. */ val isReplacement: Boolean) {
    override fun toString(): String = "CloudUnsavedKit(redacted)"
    fun toJson(): JsonValue = JsonValue.obj("kitPayload" to kit.payload().json, "isReplacement" to isReplacement.json)

    companion object {
        val KEYS = setOf("kitPayload", "isReplacement")
        fun of(fields: CloudFields) = CloudUnsavedKit(CloudRecoveryKit.parse(fields.text("kitPayload")), fields.bool("isReplacement"))
    }
}

/** The envelope that the saved kit was seen to open. */
internal data class CloudVerifiedKit(val keyEpoch: Int, val version: Int, val envelopeHash: String) {
    override fun toString(): String = "CloudVerifiedKit(redacted)"
    fun toJson(): JsonValue = JsonValue.obj("keyEpoch" to keyEpoch.json, "version" to version.json, "envelopeHash" to envelopeHash.json)

    companion object {
        val KEYS = setOf("keyEpoch", "version", "envelopeHash")
        fun of(fields: CloudFields) = CloudVerifiedKit(fields.int("keyEpoch"), fields.int("version"), fields.text("envelopeHash"))
    }
}

/**
 * Everything this device knows about its account but the library's key, as one secret that is
 * replaced in one step.
 *
 * Swift keeps the session, two journals of tokens, the chosen library, eight unfinished steps and
 * two markers in the Keychain and in `UserDefaults`, and has to put them right after a crash
 * between any two writes. Here a change is there or it is not. What remains to survive is the
 * process dying around a **request**, and for that whatever the request puts at stake is written
 * before it is sent.
 */
internal data class CloudState(
    val session: CloudSession? = null,
    /**
     * A sign-in that has not been given a library. It belongs to the operation that is running;
     * found at the start of a process, it is abandoned.
     */
    val candidate: CloudSession? = null,
    /** Grants that no longer count and are still to be revoked. */
    val retired: List<CloudTokens> = emptyList(),
    /** The user signs out: nothing is sent any more but revocations. */
    val isSigningOut: Boolean = false,
    val library: CloudLibrary? = null,
    /** Whether [library] is new or has a key somewhere has not been found out. Sync stays off. */
    val isSetupUnfinished: Boolean = false,
    /** This signed-out device asks another one to let it in. */
    val deviceSignIn: ByteArray? = null,
    /** This device asks another one for the library's key. */
    val recipientPairing: ByteArray? = null,
    /** The user of this device has scanned another one and may let it in. Payload of the invitation. */
    val pairingApproval: String? = null,
    val deviceApproval: ByteArray? = null,
    /** By library, because one may hold the only key of a library this device has left meanwhile. */
    val recoveries: Map<UUID, CloudPendingRecovery> = emptyMap(),
    val unsavedKit: CloudUnsavedKit? = null,
    val verifiedKit: CloudVerifiedKit? = null,
    /** The account was made here, and the user has not said that its key is saved. */
    val isAccountKeyUnsaved: Boolean = false,
) {
    override fun toString(): String = "CloudState(redacted)"

    val recovery: CloudPendingRecovery? get() = library?.let { recoveries[it.spaceId] }
    fun with(recovery: CloudPendingRecovery) = copy(recoveries = recoveries + (library!!.spaceId to recovery))
    fun withoutRecovery() = copy(recoveries = recoveries - library!!.spaceId)

    fun retiring(session: CloudSession?) = if (session == null) this else copy(retired = retired + session.tokens)

    /**
     * [next] is chosen. What was begun with another library is over, except what would lose that
     * library its key. A kit stays with its library whatever becomes of the membership.
     */
    fun choosing(next: CloudLibrary): CloudState {
        val chosen = copy(library = next, isSetupUnfinished = true)
        if (next.isSameMembershipAs(library)) return chosen
        val without = chosen.copy(recipientPairing = null, pairingApproval = null, deviceApproval = null)
        return if (next.isSameLibraryAs(library)) without else without.copy(unsavedKit = null, verifiedKit = null)
    }

    /** The library's key is [material] and is here, so whatever was to bring it is over. */
    fun opened(material: ByteArray): CloudState {
        val first = recovery?.takeIf { it.newMaterial != null }
        val settled = when {
            first == null -> this
            first.newMaterial.contentEquals(material) -> withoutRecovery().copy(unsavedKit = CloudUnsavedKit(first.kit, isReplacement = false))
            // Another device has set the library up. This one's kit opens nothing.
            else -> withoutRecovery()
        }
        return settled.copy(isSetupUnfinished = false, recipientPairing = null)
    }

    /** A replacement has arrived at the server: the kit before works no more. */
    fun replaced(by: CloudPendingRecovery) = withoutRecovery().copy(unsavedKit = CloudUnsavedKit(by.kit, isReplacement = true), verifiedKit = null)

    fun encoded(origin: CloudOrigin): ByteArray = CloudJson.encode(
        "schemaVersion" to SCHEMA_VERSION.json,
        "server" to origin.text.json,
        "session" to session.orJsonNull { it.toJson() },
        "candidate" to candidate.orJsonNull { it.toJson() },
        "retired" to JsonValue.Array(retired.map { JsonValue.obj("accessToken" to it.access.json, "refreshToken" to it.refresh.json) }),
        "isSigningOut" to isSigningOut.json,
        "library" to library.orJsonNull { it.toJson() },
        "isSetupUnfinished" to isSetupUnfinished.json,
        "deviceSignIn" to deviceSignIn.orJsonNull { it.base64Json() },
        "recipientPairing" to recipientPairing.orJsonNull { it.base64Json() },
        "pairingApproval" to pairingApproval.orJsonNull { it.json },
        "deviceApproval" to deviceApproval.orJsonNull { it.base64Json() },
        "recoveries" to JsonValue.Object(recoveries.entries.associate { (space, pending) -> space.toString() to pending.toJson() }),
        "unsavedKit" to unsavedKit.orJsonNull { it.toJson() },
        "verifiedKit" to verifiedKit.orJsonNull { it.toJson() },
        ACCOUNT_KEY_UNSAVED to isAccountKeyUnsaved.json,
    )

    companion object {
        private const val SCHEMA_VERSION = 1
        private val KEYS = setOf(
            "schemaVersion", "server", "session", "candidate", "retired", "isSigningOut", "library", "isSetupUnfinished", "deviceSignIn",
            "recipientPairing", "pairingApproval", "deviceApproval", "recoveries", "unsavedKit", "verifiedKit",
        )

        /** Added since the first version of this schema. A state that was saved before does not have it. */
        private const val ACCOUNT_KEY_UNSAVED = "isAccountKeyUnsaved"

        /**
         * Refuses a state of another schema or of another server. Without [isAccountKeyUnsaved] it is
         * not known whether the user has the account key, so they are warned: a warning too many costs
         * one tap, a missing one the account.
         */
        fun decode(data: ByteArray, origin: CloudOrigin, refuse: () -> Nothing): CloudState {
            val fields = CloudJson.exact(data, KEYS, refuse, optional = setOf(ACCOUNT_KEY_UNSAVED))
            if (fields.int("schemaVersion") != SCHEMA_VERSION || fields.text("server") != origin.text) refuse()
            val recoveries = fields.fields("recoveries")
            return try {
                CloudState(
                    fields.ifPresent("session") { CloudSession.of(fields(it, CloudSession.KEYS), refuse) },
                    fields.ifPresent("candidate") { CloudSession.of(fields(it, CloudSession.KEYS), refuse) },
                    fields.objects("retired").map { CloudTokens(it.text("accessToken"), it.text("refreshToken")) },
                    fields.bool("isSigningOut"),
                    fields.ifPresent("library") { CloudLibrary.of(fields(it, CloudLibrary.KEYS), refuse) },
                    fields.bool("isSetupUnfinished"),
                    fields.ifPresent("deviceSignIn") { bytes(it) },
                    fields.ifPresent("recipientPairing") { bytes(it) },
                    fields.ifPresent("pairingApproval") { text(it) },
                    fields.ifPresent("deviceApproval") { bytes(it) },
                    recoveries.keys.associate { space ->
                        val id = Uuids.parseLowercase(space) ?: refuse()
                        id to CloudPendingRecovery.of(recoveries.fields(space, CloudPendingRecovery.KEYS), refuse)
                    },
                    fields.ifPresent("unsavedKit") { CloudUnsavedKit.of(fields(it, CloudUnsavedKit.KEYS)) },
                    fields.ifPresent("verifiedKit") { CloudVerifiedKit.of(fields(it, CloudVerifiedKit.KEYS)) },
                    fields.ifPresent(ACCOUNT_KEY_UNSAVED) { bool(it) } ?: true,
                )
            } catch (_: CloudKeyFailure) {
                refuse()
            }
        }
    }
}

/**
 * [CloudState] in the secret storage. The only one that reads or writes it, so there may be one of
 * these per storage and process. Main-safe.
 */
internal class CloudStateStore(private val secrets: CloudSecretStore, private val origin: CloudOrigin, private val background: CoroutineDispatcher) {
    private val lock = Mutex()
    private val known = MutableStateFlow<CloudState?>(null)

    /** `null` until it was read for the first time. */
    val latest: StateFlow<CloudState?> get() = known

    /** @throws CloudAccountFailure when the storage does not answer, or holds what cannot be understood. */
    suspend fun current(): CloudState = known.value ?: lock.withLock { known.value ?: withContext(background) { load() } }

    /** Durable when it returns, also for a caller that is cancelled meanwhile. When it throws, nothing has changed. */
    suspend fun update(change: (CloudState) -> CloudState): CloudState = withContext(NonCancellable) {
        lock.withLock {
            withContext(background) {
                val before = known.value ?: load()
                val next = change(before)
                if (next != before) save(next)
                known.value = next
                next
            }
        }
    }

    /** Every secret of the account in one array, which nobody needs once it is saved. */
    private fun save(state: CloudState) {
        val data = state.encoded(origin)
        try {
            storing { secrets.store(NAME, data) }
        } finally {
            data.fill(0)
        }
    }

    /** Forgets everything, readable or not. */
    suspend fun erase() = withContext(NonCancellable) {
        lock.withLock {
            withContext(background) { storing { secrets.delete(NAME) } }
            known.value = CloudState()
        }
    }

    private fun load(): CloudState {
        val data = storing { secrets.load(NAME) }
        val state = if (data == null) CloudState() else try {
            CloudState.decode(data, origin) { fail(CloudProblem.CREDENTIALS_UNREADABLE) }
        } finally {
            data.fill(0)
        }
        // Whoever began it is gone.
        return state.retiring(state.candidate).copy(candidate = null).also { known.value = it }
    }

    companion object {
        const val NAME = "cloud-account-state-v1"

        inline fun <T> storing(work: () -> T): T = try {
            work()
        } catch (_: IOException) {
            fail(CloudProblem.STORAGE_UNAVAILABLE)
        }
    }
}
