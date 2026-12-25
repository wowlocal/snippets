package com.khm.snippets.core.git

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.crypto.SnippetCrypto
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.crypto.Uuids
import com.khm.snippets.core.wire.SyncKeyMaterial
import java.io.IOException
import java.util.UUID
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Which Git library this device is connected to, and the two secrets that go with it. The
// Git part of `SyncBackendSelectionStore.swift` and `GitSyncKeyStore.swift`. The app
// supplies the two storages; what may be handed to whom is decided here.

/** The library a key belongs to (`GitSyncKeyStore.Scope`). HTTPS and SSH addresses of one repository are one scope. */
data class GitLibraryKeyScope(
    /** [GitRepositoryLocation.canonicalIdentity]. */
    val location: String,
    val refName: String,
    val datasetId: UUID,
) {
    constructor(remote: GitRemote, datasetId: UUID) : this(remote.canonicalLocation, remote.refName, datasetId)

    /** Opaque, so a listing of the key store names no repository. */
    val account: String get() = GitSyncIdentities.keyStoreAccount(location, refName, datasetId)

    override fun toString(): String = "GitLibraryKeyScope(redacted)"
}

/** Where the Git library lives. Not secret, but private: [toString] tells nothing. */
data class GitCoordinates(
    val repository: GitRepositoryLocation,
    val branch: String,
    /** The HTTPS user name; empty for SSH. */
    val username: String,
    /**
     * The library this device holds the key for. A repository whose manifest names another
     * dataset stops sync until it is reconnected.
     */
    val datasetId: UUID,
    /**
     * How the library stores records, as the user agreed when creating or joining it. The
     * transport refuses a manifest that names another mode.
     */
    val mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
) {
    val usesSsh: Boolean get() = repository.isSsh
    val refName: String get() = "refs/heads/$branch"
    val keyScope: GitLibraryKeyScope get() = GitLibraryKeyScope(repository.canonicalIdentity, refName, datasetId)

    /**
     * The folder of the engine's base and journal: one per connected library, so that
     * reconnecting to a replaced or different library starts a fresh, loss-preserving merge
     * instead of reusing another library's record versions.
     */
    val syncStateFolderKey: String
        get() = GitSyncIdentities.syncStateFolderKey(repository.canonicalIdentity, refName, datasetId)

    /** The repository as people write it: `github.com/me/library`, or the SSH address as entered. For display only. */
    val displayLocation: String get() = if (usesSsh) repository.spec else repository.canonicalIdentity

    override fun toString(): String = "GitCoordinates(redacted)"
}

/**
 * A few small secrets by name, kept on this device only: the library keys and the access
 * token. The app implements it on storage encrypted under the Android Keystore and
 * excluded from backup. Names say nothing about the repository; do not log them anyway.
 *
 * Every function may block and may be called from any thread. A failure is an
 * [IOException] and never looks like absence. [store] replaces in place: when it throws,
 * the previous value is still there. When it returns, the secret survives a crash of the
 * device: a library is pushed on the strength of it. [delete] of an absent name succeeds.
 * Arrays passed in are not kept; arrays returned belong to the caller, who may wipe them.
 */
interface GitSecretStore {
    @Throws(IOException::class)
    fun load(name: String): ByteArray?

    @Throws(IOException::class)
    fun store(name: String, secret: ByteArray)

    @Throws(IOException::class)
    fun delete(name: String)

    /**
     * True for a store that carries its entries to the user's other devices. A retired
     * library key is then never deleted: the deletion would reach those devices before they
     * reconnect. Nothing on Android is such a store.
     */
    val isSharedBetweenDevices: Boolean get() = false

    /** For tests and previews. */
    class InMemory(override val isSharedBetweenDevices: Boolean = false) : GitSecretStore {
        private val secrets = HashMap<String, ByteArray>()

        val names: Set<String> get() = synchronized(secrets) { secrets.keys.toSet() }
        override fun load(name: String): ByteArray? = synchronized(secrets) { secrets[name]?.copyOf() }
        override fun store(name: String, secret: ByteArray): Unit = synchronized(secrets) { secrets[name] = secret.copyOf() }
        override fun delete(name: String): Unit = synchronized(secrets) { secrets.remove(name)?.fill(0) }
    }
}

/**
 * The non-secret settings of the Git provider, as one map that is replaced as a whole and
 * durably. The app implements it in its preferences. May block.
 */
interface GitSettingsStore {
    @Throws(IOException::class)
    fun load(): Map<String, String>

    /** An empty map removes everything. */
    @Throws(IOException::class)
    fun save(values: Map<String, String>)

    /** For tests and previews. */
    class InMemory : GitSettingsStore {
        @Volatile private var values: Map<String, String> = emptyMap()
        override fun load(): Map<String, String> = values
        override fun save(values: Map<String, String>) {
            this.values = values.toMap()
        }
    }
}

/**
 * The encryption key of each connected Git library (`GitSyncKeyStore`): 64 bytes, key then
 * salt, minted when the library is created. Each record names the repository, branch and
 * dataset it belongs to, so a repository that copies a manifest can never borrow a key.
 *
 * Blocks; see [GitSecretStore].
 */
class GitLibraryKeys(private val secrets: GitSecretStore) {
    val isSharedBetweenDevices: Boolean get() = secrets.isSharedBetweenDevices

    /**
     * The library's key, or null when this device has none. A record that is damaged or
     * names another library is no key either; storing the right one replaces it.
     */
    @Throws(IOException::class)
    fun material(scope: GitLibraryKeyScope): ByteArray? {
        val record = secrets.load(scope.account) ?: return null
        try {
            val end = record.indexOf(SEPARATOR)
            if (end < 0 || record.size - end - 1 != SyncKeyMaterial.MATERIAL_BYTE_COUNT) return null
            if (!record.copyOf(end).contentEquals(header(scope))) return null
            return record.copyOfRange(end + 1, record.size)
        } finally {
            record.fill(0)
        }
    }

    /** Whether the key is here and readable. */
    fun hasMaterial(scope: GitLibraryKeyScope): Boolean = try {
        material(scope)?.fill(0) != null
    } catch (_: IOException) {
        false
    }

    /** Stores the key. Always before the push that makes a library depend on it. */
    @Throws(IOException::class)
    fun install(material: ByteArray, scope: GitLibraryKeyScope) {
        require(material.size == SyncKeyMaterial.MATERIAL_BYTE_COUNT) { "a library key is ${SyncKeyMaterial.MATERIAL_BYTE_COUNT} bytes" }
        wiping(Bytes.concat(header(scope), byteArrayOf(SEPARATOR), material)) { secrets.store(scope.account, it) }
    }

    @Throws(IOException::class)
    fun forget(scope: GitLibraryKeyScope) = secrets.delete(scope.account)

    /** One line of JSON, then the raw key: the key never becomes a `String`, which could not be wiped. */
    private fun header(scope: GitLibraryKeyScope): ByteArray = Utf8.encode(
        JsonObject(
            linkedMapOf(
                "schemaVersion" to JsonPrimitive(1),
                "location" to JsonPrimitive(scope.location),
                "refName" to JsonPrimitive(scope.refName),
                "datasetID" to JsonPrimitive(Uuids.lowercase(scope.datasetId)),
            ),
        ).toString(),
    )

    companion object {
        private const val SEPARATOR = '\n'.code.toByte()

        /** A new library's key. The caller wipes it. */
        fun mint(): ByteArray = Bytes.random(SnippetCrypto.KEY_BYTE_COUNT + SnippetCrypto.SALT_BYTE_COUNT)
    }
}

/**
 * The one Git connection of this device: coordinates, access token and library keys.
 *
 * The **token** is bound to the exact address (port included) and user it was saved for:
 * it belongs to that endpoint, not to every spelling of the repository's identity. The
 * **library key** is bound to the canonical identity, branch and dataset, so moving
 * between HTTPS and SSH keeps it.
 *
 * Every function blocks; call it off the main thread.
 */
class GitLibraryConnection(
    private val settings: GitSettingsStore,
    private val secrets: GitSecretStore,
    /** The test seam of [GitRemote.normalizedUrl]. */
    val allowsInsecureLoopback: Boolean = false,
) {
    val keys = GitLibraryKeys(secrets)

    /** Null while nothing usable is saved. */
    @Throws(IOException::class)
    fun coordinates(): GitCoordinates? {
        val values = settings.load()
        val spec = values[REPOSITORY] ?: return null
        val branch = values[BRANCH]?.takeIf(GitRemote::isValidBranch) ?: return null
        val datasetId = values[DATASET]?.let(Uuids::parseLowercase) ?: return null
        // Swift reads an unknown mode as encrypted; a value this build did not write is
        // no agreement to anything, so nothing is connected until the user reconnects.
        val mode = values[MODE]?.let(GitLibraryMode::fromRecordProfile) ?: return null
        val repository = try {
            GitRepositoryLocation.parse(spec, allowsInsecureLoopback)
        } catch (_: GitRemoteConfigurationException) {
            return null
        }
        if (repository.spec != spec) return null
        val username = if (repository.isSsh) "" else values[USERNAME]?.takeIf(GitRemote::isValidUsername) ?: return null
        return GitCoordinates(repository, branch, username, datasetId, mode)
    }

    /** The token saved for exactly this HTTPS repository and user; null when there is none. */
    @Throws(IOException::class)
    fun token(coordinates: GitCoordinates): String? {
        if (coordinates.usesSsh) return null
        val record = secrets.load(TOKEN_NAME)?.takeIf { it.size <= 32_768 }?.let(GitJsonObject::parse) ?: return null
        if (record.keys != TOKEN_KEYS || record.integer("schemaVersion") != 1L) return null
        // If the process died between saving a token and its coordinates, the old
        // coordinates find no token here instead of sending another host's credential.
        if (record.text("location") != coordinates.repository.spec || record.text("username") != coordinates.username) return null
        return record.text("token")?.takeIf(GitRemote::isValidToken)
    }

    /** [token], with a store that does not answer read as none: for display and for the token field left empty. */
    fun tokenOrNull(coordinates: GitCoordinates): String? = try {
        token(coordinates)
    } catch (_: IOException) {
        null
    }

    /** The remote a transport talks to. */
    @Throws(GitRemoteConfigurationException::class)
    fun remote(coordinates: GitCoordinates, token: String?): GitRemote = when (val repository = coordinates.repository) {
        is GitRepositoryLocation.Ssh -> GitRemote.ssh(repository.location, coordinates.branch)
        is GitRepositoryLocation.Https -> GitRemote.https(
            repository.url.toString(), coordinates.branch, coordinates.username, token.orEmpty(), allowsInsecureLoopback,
        )
    }

    /**
     * Saves which repository this device is connected to. The token goes first; an SSH
     * address removes any token, so that none is left behind.
     *
     * Only [GitSyncSetup] calls this, after the library and its key both exist, and with
     * sync stopped when Git is the active provider.
     */
    @Throws(IOException::class, GitRemoteConfigurationException::class)
    internal fun save(coordinates: GitCoordinates, token: String?) {
        remote(coordinates, token)
        val previousToken = secrets.load(TOKEN_NAME)
        if (coordinates.usesSsh) {
            secrets.delete(TOKEN_NAME)
        } else {
            val record = JsonObject(
                mapOf(
                    "schemaVersion" to JsonPrimitive(1),
                    "location" to JsonPrimitive(coordinates.repository.spec),
                    "username" to JsonPrimitive(coordinates.username),
                    "token" to JsonPrimitive(token.orEmpty()),
                ),
            )
            secrets.store(TOKEN_NAME, Utf8.encode(record.toString()))
        }
        val values = linkedMapOf(
            REPOSITORY to coordinates.repository.spec,
            BRANCH to coordinates.branch,
            DATASET to Uuids.lowercase(coordinates.datasetId),
            MODE to coordinates.mode.recordProfile,
        )
        if (!coordinates.usesSsh) values[USERNAME] = coordinates.username
        try {
            settings.save(values)
        } catch (failure: IOException) {
            // The old connection is still the saved one; give it back its token.
            try {
                if (previousToken != null) secrets.store(TOKEN_NAME, previousToken)
            } catch (_: IOException) {
                // It then asks for the token again.
            }
            throw failure
        }
    }

    /** Forgets the coordinates and the token. The library key stays, so reconnecting needs no recovery code. */
    @Throws(IOException::class)
    internal fun remove() {
        secrets.delete(TOKEN_NAME)
        settings.save(emptyMap())
    }

    override fun toString(): String = "GitLibraryConnection(redacted)"

    private companion object {
        const val TOKEN_NAME = "git-access-token-v1"
        val TOKEN_KEYS = setOf("schemaVersion", "location", "username", "token")

        const val REPOSITORY = "repository"
        const val BRANCH = "branch"
        const val USERNAME = "username"
        const val DATASET = "datasetID"
        const val MODE = "mode"
    }
}
