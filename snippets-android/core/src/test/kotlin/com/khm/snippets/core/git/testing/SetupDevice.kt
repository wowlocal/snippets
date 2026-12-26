package com.khm.snippets.core.git.testing

import com.khm.snippets.core.git.GitConnectionStatus
import com.khm.snippets.core.git.GitCoordinates
import com.khm.snippets.core.git.GitHttpEngine
import com.khm.snippets.core.git.GitHttpRequest
import com.khm.snippets.core.git.GitHttpResponse
import com.khm.snippets.core.git.GitInspection
import com.khm.snippets.core.git.GitKeyRotationReport
import com.khm.snippets.core.git.GitLibraryConnection
import com.khm.snippets.core.git.GitLibraryKeyScope
import com.khm.snippets.core.git.GitLibraryMode
import com.khm.snippets.core.git.GitPlainCodec
import com.khm.snippets.core.git.GitRemote
import com.khm.snippets.core.git.GitSecretStore
import com.khm.snippets.core.git.GitSettingsStore
import com.khm.snippets.core.git.GitSetupForm
import com.khm.snippets.core.git.GitSetupOutcome
import com.khm.snippets.core.git.GitSetupStep
import com.khm.snippets.core.git.GitSshDevice
import com.khm.snippets.core.git.GitSyncBusyException
import com.khm.snippets.core.git.GitSyncCoordination
import com.khm.snippets.core.git.GitSyncManifest
import com.khm.snippets.core.git.GitSyncRoundResult
import com.khm.snippets.core.git.GitSyncSetup
import com.khm.snippets.core.git.GitSyncTransport
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.LibraryProjection
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.RemoteApplication
import com.khm.snippets.core.sync.engine.SyncHoldReason
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.Components
import com.khm.snippets.core.vault.FakeAuthenticator
import com.khm.snippets.core.vault.THIS_DEVICE
import com.khm.snippets.core.vault.VaultAuthenticationReason
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** A [GitSecretStore] that can refuse, and that remembers the order of what happened. */
class FaultySecretStore(private val inner: GitSecretStore.InMemory = GitSecretStore.InMemory()) : GitSecretStore by inner {
    /** Called with `load:`, `store:` or `delete:` and the name, before the operation; throw to refuse it. */
    @Volatile var before: (String) -> Unit = {}
    val names: Set<String> get() = inner.names

    override fun load(name: String): ByteArray? {
        before("load:$name")
        return inner.load(name)
    }

    override fun store(name: String, secret: ByteArray) {
        before("store:$name")
        inner.store(name, secret)
    }

    override fun delete(name: String) {
        before("delete:$name")
        inner.delete(name)
    }
}

class FaultySettingsStore(private val inner: GitSettingsStore = GitSettingsStore.InMemory()) : GitSettingsStore by inner {
    @Volatile var failSaving = false

    override fun save(values: Map<String, String>) {
        if (failSaving) throw IOException("the disk is full")
        inner.save(values)
    }
}

/**
 * One device: real key files, vault and transport, in-memory settings, and the smallest sync
 * coordinator that does a real round. The counterpart of `Device` in
 * `GitSyncSettingsMacTests.swift`.
 */
internal class SetupDevice(
    val fixture: GitFixture,
    val name: String,
    sharedKeys: Boolean = false,
    ssh: GitSshDevice? = null,
    hasVault: Boolean = true,
    httpEngine: GitHttpEngine? = null,
) : Closeable {
    val secrets = FaultySecretStore(GitSecretStore.InMemory(sharedKeys))
    val settings = FaultySettingsStore()
    val connection = GitLibraryConnection(settings, secrets, allowsInsecureLoopback = true)
    val vault = Components(name)

    /** Asked by setup itself; `vault.owner` is asked by unlocking the vault. */
    val owner = FakeAuthenticator()
    val sync = MiniSync(this, ssh)
    val reports = CopyOnWriteArrayList<GitKeyRotationReport>()

    /** Set to collect the step shown at every request. */
    @Volatile var engineSteps: MutableList<GitSetupStep>? = null
    private val scratch = File(fixture.root, "setup-$name")
    val engine: GitHttpEngine = object : GitHttpEngine {
        private val inner = httpEngine ?: fixture.engine()
        override suspend fun execute(request: GitHttpRequest, maximumResponseBytes: Long): GitHttpResponse {
            setup.step.value?.let { engineSteps?.add(it) }
            return inner.execute(request, maximumResponseBytes)
        }
    }

    val setup: GitSyncSetup = GitSyncSetup(
        connection, sync, if (hasVault) vault.store else null, owner, ssh, scratch, engine, onKeyRotation = { reports.add(it) },
    )

    var snippets: List<Snippet> = emptyList()
    val coordinates: GitCoordinates? get() = connection.coordinates()
    val vaultPrompts: Int get() = vault.owner.count.get()
    val ownerPrompts: Int get() = owner.count.get()

    fun form(branch: String = "main", token: String = fixture.password) =
        GitSetupForm(fixture.url, branch, fixture.username, token)

    suspend fun status(): GitConnectionStatus = setup.status() ?: error("nothing is connected")

    /** Creates a library as the screen does, and returns its code. */
    suspend fun create(mode: GitLibraryMode = GitLibraryMode.ENCRYPTED, form: GitSetupForm = form()): String {
        assertEquals(GitInspection.Empty, setup.inspect(form))
        return setup.createLibrary(form, mode, confirmedPrivate = true).recoveryCode.text
    }

    /** Joins whatever library is there. */
    suspend fun join(code: String? = null, form: GitSetupForm = form()): GitInspection.Library {
        val library = assertIs<GitInspection.Library>(setup.inspect(form))
        setup.connect(form, library.datasetId, library.mode, code)
        return library
    }

    suspend fun activate() {
        sync.isGitActive = true
        vault.policy.libraryOwnsVault = true
        vault.policy.syncIsEnabled = true
    }

    suspend fun switchToGit() {
        activate()
        syncFully()
    }

    suspend fun syncFully() = assertEquals(GitSyncRoundResult.SYNCED, sync.syncNow(), "sync stopped on ${sync.attentionDetail}")

    suspend fun addSecure(name: String, body: String): UUID {
        vault.session.unlock(TEST_REASON).fill(0)
        return vault.store.addSecure(name, name.lowercase().replace(' ', '-'), body.toByteArray(), emptyList(), true, false)
            .also { vault.session.lock() }
    }

    suspend fun secureContent(id: UUID): String =
        vault.store.leaseContent(id, TEST_REASON).use { lease -> lease.makeUtf8String()!! }

    /** The key store's names of vault keys, and the names of everything in [secrets]. */
    fun storedKeys(): Set<String> = vault.keys.inner.storedKeyIds.toSet() + secrets.names

    fun hasKey(datasetId: UUID): Boolean =
        connection.keys.hasMaterial(GitLibraryKeyScope(fixture.remote(), datasetId))

    override fun close() {
        scratch.deleteRecursively()
        vault.scratch.destroy()
    }

    companion object {
        val TEST_REASON = VaultAuthenticationReason.Reveal("a test")
    }
}

/**
 * Enough of a sync coordinator for setup: rounds over the real transport with a base per
 * library, where the later of two versions simply wins. The projection between vault records
 * and sealed envelopes is the real one.
 */
internal class MiniSync(private val device: SetupDevice, private val ssh: GitSshDevice?) : GitSyncCoordination {
    private class Base {
        var cursor: SyncCursor? = null
        val versions = HashMap<UUID, SyncRecordVersion>()
        val agreed = HashMap<UUID, SyncEnvelope>()
    }

    private val bases = HashMap<String, Base>()
    private val round = Mutex()

    @Volatile override var isGitActive = false
        set(value) {
            field = value
            if (value) isGitSelected = true
        }

    /** Stays when sync is switched off. */
    @Volatile override var isGitSelected = false
    @Volatile override var hasUnfinishedProviderSwitch = false

    /** The location an unfinished switch pins, when it pins one. */
    @Volatile var pinnedLocation: String? = null
    @Volatile override var isWaitingForVault = false
    @Volatile override var heldRecords: Map<UUID, SyncHoldReason> = emptyMap()
    @Volatile override var attentionDetail: String? = null

    /** Sync cannot be stopped. */
    @Volatile var isBusy = false
    var rounds = 0
        private set
    var stops = 0
        private set

    /** Runs right after a round has completed. */
    var afterRound: suspend () -> Unit = {}

    /** Thrown once sync should start again after [withSyncStopped]. */
    var failRestart: Exception? = null

    override fun mayMoveGitTo(syncStateFolderKey: String): Boolean = pinnedLocation == null || pinnedLocation == syncStateFolderKey

    override fun mayRemoveGit(): Boolean = !isGitActive && !hasUnfinishedProviderSwitch

    override suspend fun <T> withSyncStopped(block: suspend () -> T): T {
        if (isBusy) throw GitSyncBusyException()
        return round.withLock {
            stops += 1
            block().also {
                attentionDetail = null
                failRestart?.let { throw it }
            }
        }
    }

    override suspend fun mergedCursor(syncStateFolderKey: String): SyncCursor? = bases[syncStateFolderKey]?.cursor

    override suspend fun syncNow(): GitSyncRoundResult = round.withLock {
        rounds += 1
        attentionDetail = null
        isWaitingForVault = false
        if (!isGitActive) return GitSyncRoundResult.NOT_SYNCED
        val finished = try {
            runRound()
        } catch (failure: SyncTransportFailure) {
            attentionDetail = ((failure as? SyncTransportFailure.Rejected)?.rejection as? SyncRejection.Permanent)?.detail
                ?: failure.message
            false
        }
        when {
            !finished || isWaitingForVault -> GitSyncRoundResult.NOT_SYNCED
            heldRecords.isNotEmpty() -> GitSyncRoundResult.HELD_BACK
            else -> GitSyncRoundResult.SYNCED
        }
    }.also { afterRound() }

    private suspend fun runRound(): Boolean {
        val coordinates = device.connection.coordinates() ?: return false.also { attentionDetail = "git_configuration_required" }
        val material = device.connection.keys.material(coordinates.keyScope) ?: return false.also { attentionDetail = "git_key_required" }
        val sealer = SyncKeyMaterial.sealer(material)
        val base = bases.getOrPut(coordinates.syncStateFolderKey) { Base() }
        val remote = device.connection.remote(coordinates, device.connection.token(coordinates))
        val transport = GitSyncTransport(
            GitSyncTransport.Configuration(
                remote, device.fixture.cacheDirectory("${device.name}-${coordinates.syncStateFolderKey}"), coordinates.datasetId,
                ssh?.connector, if (coordinates.mode == GitLibraryMode.PLAIN_TEXT) GitPlainCodec(sealer) else null, coordinates.mode,
            ),
            httpEngine = device.engine,
        )
        transport.preflightScope()
        val fetch = transport.fetchChanges(base.cursor)
        for (record in fetch.records) base.versions[record.id] = record.recordVersion!!
        val arrived = fetch.records.map { WireCodec.open(it, sealer) }
        val classified = RemoteApplication.classify(arrived, LibrarySnapshot(device.snippets, device.vault.store.document))
        apply(classified.applicable)
        isWaitingForVault = classified.deferredIds.isNotEmpty() || classified.incompatibleVaultIds.isNotEmpty()
        // A record that waits must be fetched again: the cursor stays where it was.
        if (!isWaitingForVault) base.cursor = fetch.cursor
        for (envelope in classified.applicable) base.agreed[envelope.id] = envelope

        val document = device.vault.store.document
        val current = LibraryProjection.currentEnvelopes(
            device.snippets, document?.records.orEmpty(), THIS_DEVICE, emptyMap(), base.agreed, document?.kid,
        )
        val pending = current.values.filter { base.agreed[it.id]?.canonicalBytes()?.contentEquals(it.canonicalBytes()) != true }
        if (pending.isEmpty()) return true
        val submission = transport.submit(
            pending.map { WireCodec.seal(it, sealer).copy(recordVersion = base.versions[it.id]) }, base.cursor,
        )
        for (result in submission.results) {
            val outcome = result.outcome as? SyncSubmitOutcome.Accepted ?: return false
            base.versions[result.id] = outcome.recordVersion
            base.agreed[result.id] = current.getValue(result.id)
        }
        if (!isWaitingForVault) base.cursor = submission.cursor
        if (pending.any { it.secure }) device.vault.sync.secureHistory = true
        return true
    }

    private fun apply(envelopes: List<SyncEnvelope>) {
        val secure = envelopes.filter { it.secure }
        for (envelope in envelopes.filter { !it.secure }) {
            val fields = envelope.fields ?: continue
            val local = device.snippets.firstOrNull { it.id == envelope.id }
            if (local != null && local.updatedAt >= fields.updatedAt) continue
            device.snippets = device.snippets.filter { it.id != envelope.id } + Snippet(
                envelope.id, fields.name, fields.keyword, String(fields.content, Charsets.UTF_8), fields.tags, fields.isEnabled,
                fields.isPinned, fields.createdAt, fields.updatedAt,
            )
        }
        if (secure.isEmpty()) return
        device.vault.scratch.vaultFile().update(5_000) { document ->
            var records = document!!.records
            for (envelope in secure) {
                val record = LibraryProjection.vaultRecord(envelope) ?: continue
                val local = records.firstOrNull { it.id == record.id }
                if (local == null || local.hlc < record.hlc) records = records.filter { it.id != record.id } + record
            }
            document.copy(records = records)
        }
        device.vault.sync.secureHistory = true
        device.vault.store.reload()
    }
}

// Faults

/** Closes the connection in the middle of an answer. */
val LOST_ANSWER = GitTestServer.Response(200, mapOf("Content-Type" to "text/plain"), ByteArray(0), declaredLength = 100)

val GitTestServer.RecordedRequest.isPush: Boolean get() = method == "POST" && path.endsWith("/git-receive-pack")

/** The next push is carried out and its answer lost. With `thenOffline`, nothing after it gets an answer. */
fun GitTestServer.loseAnswerOfNextPush(thenOffline: Boolean = false, whenPushed: () -> Unit = {}) {
    transform = { request, answer ->
        if (!request.isPush) {
            answer
        } else {
            transform = null
            whenPushed()
            if (thenOffline) intercept = { LOST_ANSWER }
            LOST_ANSWER
        }
    }
}

/** The next push never arrives, and nothing after it gets an answer. */
fun GitTestServer.goOfflineAtNextPush() {
    intercept = { request -> if (request.isPush) LOST_ANSWER.also { intercept = { LOST_ANSWER } } else null }
}

fun GitTestServer.goOffline() {
    intercept = { LOST_ANSWER }
}

fun GitTestServer.goOnline() {
    intercept = null
    transform = null
}

/** Answers requests without credentials itself and passes the others on: the anonymous check cannot be staged on the test server. */
class FakeForge(private val inner: GitHttpEngine) : GitHttpEngine {
    var anonymous: (GitHttpRequest) -> GitHttpResponse = { GitHttpResponse(500, emptyMap(), ByteArray(0)) }
    val anonymousRequests = CopyOnWriteArrayList<GitHttpRequest>()

    override suspend fun execute(request: GitHttpRequest, maximumResponseBytes: Long): GitHttpResponse {
        if (request.headers.any { it.first == "Authorization" }) return inner.execute(request, maximumResponseBytes)
        anonymousRequests.add(request)
        return anonymous(request)
    }
}

/** The library the repository holds now. */
fun GitFixture.datasetId(branch: String = "main"): UUID =
    GitSyncManifest.decode(bareGitBytes("show", "$branch:snippets-sync.json")).datasetId

fun GitFixture.keyFile(name: String): ByteArray = bareGitBytes("show", "main:keys/$name")

fun GitFixture.removeFile(path: String) = commitAsAnotherWriter { work -> File(work, path).delete() }

fun GitFixture.createForeignBranch(branch: String = "main") = commitAsAnotherWriter(branch) { File(it, "main.c").writeText("code\n") }

fun snippet(content: String = "ordinary body text"): Snippet = Snippet(
    id = UUID.fromString("617a0002-0000-4000-8000-000000000001"), name = "Settings Git", keyword = "gitset", content = content,
    createdAt = 800_000_000.0, updatedAt = 800_000_000.0,
)

/** What Create, Connect and the rest leave in [GitRemote] terms: used by tests that look at raw stores. */
fun GitFixture.keyAccount(datasetId: UUID): String = GitLibraryKeyScope(remote(), datasetId).account

internal val GitSetupOutcome.code: String get() = (this as GitSetupOutcome.Created).recoveryCode.text
