package com.khm.snippets.core.sync.app

import com.khm.snippets.core.cloud.CloudAccount
import com.khm.snippets.core.cloud.CloudAccountFailure
import com.khm.snippets.core.cloud.CloudProblem
import com.khm.snippets.core.cloud.CloudTransport
import com.khm.snippets.core.crypto.Utf8
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitHttpEngine
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitPlainCodec
import com.khm.snippets.core.git.GitRemoteConfigurationException
import com.khm.snippets.core.git.GitSshConnector
import com.khm.snippets.core.git.GitSyncTransport
import com.khm.snippets.core.io.ProtocolLocations
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.time.TimeSource

/**
 * One provider as the coordinator needs it: which library it is connected to, and how to reach it
 * (`makeProvider` in `SyncBackendSelectionStore.swift`). An implementation decides nothing about
 * when sync runs, and tells the account apart only through its transport's preflight.
 *
 * Main-safe.
 */
interface SyncBackend {
    val id: SyncProviderId

    /**
     * The key of the folder that holds base and journal of the library this device is connected to
     * ([com.khm.snippets.core.io.StorageLocations.protocolLocations]), or `null` without a
     * connection. Another library must have another key.
     *
     * @throws IOException when it is not known now. Its cause is a [SyncStartFailure] when that
     *   lasts until something changes.
     */
    @Throws(IOException::class)
    suspend fun locationKey(): String?

    /**
     * Opens the connection without talking to anybody.
     *
     * @throws SyncStartFailure when it cannot be opened until something changes.
     */
    @Throws(SyncStartFailure::class, IOException::class)
    suspend fun open(locations: ProtocolLocations): SyncConnection
}

/** An open connection. Whoever opened it calls [SyncTransport.shutdown]. */
class SyncConnection(
    val transport: SyncTransport,
    val sealer: BlobSealer,
    /** Names the key behind [sealer] without telling it ([fingerprintOf]). Everything is sealed again when it changes. */
    val keyFingerprint: String,
) {
    companion object {
        /** The first eight bytes of the SHA-256 of [material]. */
        fun fingerprintOf(material: ByteArray): String = SyncEnvelope.sha256Hex(material).take(16)
    }
}

/** Why sync cannot start (`StartIssue` in `SyncCoordinator.swift`). Codes for the app to phrase. */
enum class SyncStartIssue {
    /** `selection.json` cannot be understood. The user has to choose the provider again. */
    SELECTION_UNREADABLE,

    /** Protocol files of a newer version of the app. */
    NEWER_LOCAL_STATE,

    /** Protocol files are damaged or one of them is missing. `REPAIR_CHECKPOINT` goes on from here. */
    CHECKPOINT_UNREADABLE,

    /** The provider is not connected on this device. */
    NOT_CONNECTED,

    /** This device has no access token for the repository, or no way to reach an SSH address. */
    CREDENTIAL_REQUIRED,

    /** This device does not have the library's key, and must never make one (`git_key_required`). */
    KEY_REQUIRED,

    /** The key store did not answer. */
    KEY_UNREADABLE,

    /** A file could not be read or written, or the vault has to be unlocked first. It is tried again. */
    TEMPORARY,
}

class SyncStartFailure(val issue: SyncStartIssue, cause: Throwable? = null) : Exception("sync cannot start: $issue", cause)

/** The connected Git library. Never makes a key, a branch or a vault. */
class GitBackend(
    private val connection: GitLibraryConnection,
    /** Carries SSH addresses; `null` where this device has no SSH key. */
    private val sshConnector: () -> GitSshConnector? = { null },
    private val httpEngine: GitHttpEngine? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val background: CoroutineDispatcher = Dispatchers.IO,
) : SyncBackend {

    override val id: SyncProviderId get() = SyncProviderId.GIT

    override suspend fun locationKey(): String? = withContext(background) { connection.coordinates()?.syncStateFolderKey }

    override suspend fun open(locations: ProtocolLocations): SyncConnection = withContext(background) {
        val coordinates = connection.coordinates() ?: throw SyncStartFailure(SyncStartIssue.NOT_CONNECTED)
        // The folder was chosen before; the connection may have moved since.
        if (locations.locationKey != coordinates.syncStateFolderKey) throw IOException("the connection has changed")
        val token = readingKeys { connection.token(coordinates) }
        val connector = if (coordinates.usesSsh) sshConnector() else null
        if (if (coordinates.usesSsh) connector == null else token == null) throw SyncStartFailure(SyncStartIssue.CREDENTIAL_REQUIRED)
        val material = readingKeys { connection.keys.material(coordinates.keyScope) }
            ?: throw SyncStartFailure(SyncStartIssue.KEY_REQUIRED)
        try {
            val sealer = SyncKeyMaterial.sealer(material)
            SyncConnection(transport(coordinates, token, connector, sealer, locations), sealer, SyncConnection.fingerprintOf(material))
        } catch (failure: GitRemoteConfigurationException) {
            throw SyncStartFailure(SyncStartIssue.NOT_CONNECTED, failure)
        } finally {
            material.fill(0)
        }
    }

    private inline fun <T> readingKeys(read: () -> T): T = try {
        read()
    } catch (failure: IOException) {
        throw SyncStartFailure(SyncStartIssue.KEY_UNREADABLE, failure)
    }

    private fun transport(
        coordinates: GitCoordinates,
        token: String?,
        connector: GitSshConnector?,
        sealer: BlobSealer,
        locations: ProtocolLocations,
    ): SyncTransport = GitSyncTransport(
        GitSyncTransport.Configuration(
            remote = connection.remote(coordinates, token),
            cacheDirectory = File(locations.folder, CACHE_FOLDER),
            expectedDatasetId = coordinates.datasetId,
            sshConnector = connector,
            // Only for a library the user agreed to keep readable.
            plainText = if (coordinates.mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(sealer) else null,
            expectedMode = coordinates.mode,
        ),
        httpEngine = httpEngine, timeSource = timeSource, ioDispatcher = background,
    )

    private companion object {
        /** Beside base and journal, so that every connected library has its own. Safe to lose. */
        const val CACHE_FOLDER = "GitCache"
    }
}

/**
 * The library of the iCloud account this device is linked to. There is one per container and
 * environment, so its folder is always the same; which **account** it belongs to is the engine's
 * account binding, exactly as on Apple devices.
 *
 * The linking (session, wire key, vault) belongs to its own setup. This asks [connect] for the
 * result of it.
 *
 * @param isLinked whether there is a session and a key.
 * @param connect builds the transport in the given folder.
 */
class ICloudBackend(
    container: String,
    environment: String,
    private val isLinked: suspend () -> Boolean,
    private val connect: suspend (ProtocolLocations) -> SyncConnection,
) : SyncBackend {
    private val key =
        SyncEnvelope.sha256Hex(Utf8.encode(listOf("snippets.sync.provider.v1", "icloud", container, environment).joinToString("\u0000"))).take(32)

    override val id: SyncProviderId get() = SyncProviderId.ICLOUD
    override suspend fun locationKey(): String? = key.takeIf { isLinked() }
    override suspend fun open(locations: ProtocolLocations): SyncConnection = connect(locations)
}

/**
 * The Snippets Cloud library this device has chosen. Exists only in a build that has the service:
 * an account cannot be made without a [com.khm.snippets.core.cloud.CloudFeature]. Never signs in,
 * renews nothing by itself and never makes a key.
 */
class CloudBackend(private val account: CloudAccount) : SyncBackend {
    override val id: SyncProviderId get() = SyncProviderId.SNIPPETS_CLOUD

    override suspend fun locationKey(): String? = try {
        account.syncAddress()?.syncStateFolderKey
    } catch (failure: CloudAccountFailure) {
        // Also when it can never be read again: that is not the absence of a connection.
        val isLasting = failure.problem == CloudProblem.CREDENTIALS_UNREADABLE
        throw IOException("the account cannot be read", if (isLasting) SyncStartFailure(SyncStartIssue.KEY_UNREADABLE, failure) else failure)
    }

    override suspend fun open(locations: ProtocolLocations): SyncConnection = answering {
        val address = account.syncAddress() ?: throw SyncStartFailure(SyncStartIssue.NOT_CONNECTED)
        // The folder was chosen before; the library may be another one since.
        if (locations.locationKey != address.syncStateFolderKey) throw IOException("the connection has changed")
        val access = account.syncAccess(address)
        try {
            SyncConnection(CloudTransport(access.http, address), SyncKeyMaterial.sealer(access.material), SyncConnection.fingerprintOf(access.material))
        } finally {
            access.material.fill(0)
        }
    }

    private suspend fun <T> answering(work: suspend () -> T): T = try {
        work()
    } catch (failure: CloudAccountFailure) {
        when (failure.problem) {
            CloudProblem.STORAGE_UNAVAILABLE -> throw IOException("the secret storage did not answer", failure)
            CloudProblem.SIGN_IN_REQUIRED -> throw SyncStartFailure(SyncStartIssue.CREDENTIAL_REQUIRED, failure)
            CloudProblem.CREDENTIALS_UNREADABLE -> throw SyncStartFailure(SyncStartIssue.KEY_UNREADABLE, failure)
            // The setup is not finished, or it was and this device has no key.
            else -> throw SyncStartFailure(SyncStartIssue.KEY_REQUIRED, failure)
        }
    }
}
