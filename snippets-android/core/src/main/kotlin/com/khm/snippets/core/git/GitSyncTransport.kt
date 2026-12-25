package com.khm.snippets.core.git

import com.khm.snippets.core.model.SnippetDisplayOrder
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncRoundPacing
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.WireRecord
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeMark
import kotlin.time.TimeSource
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Serverless sync through an ordinary hosted git repository
 * (`snippets/Core/Git/GitSyncTransport.swift`).
 *
 * GitHub, GitLab, Gitea/Forgejo, GitVerse, or any other git host acts as the sync
 * service. The transport speaks the git wire protocol directly; there is no Snippets
 * server and no host-specific REST API. It only ever handles opaque [WireRecord]s, so the
 * host stores ciphertext it cannot read (except in a plain-text library, which the user
 * asked for).
 *
 * ## Repository layout (one branch)
 *
 * ```text
 * snippets-sync.json            manifest: format, schema, random dataset id
 * README.md                     explains the repository to a human browsing it
 * keys/…                        the library key and vault key under the recovery code
 * records/<2 hex>/<uuid>.json   {"blob","deleted","id","rev"}: one WireRecord
 * snippets/<name>-<id8>.md      plain-text libraries only: one ordinary snippet
 * ```
 *
 * Anything else in the tree is preserved byte for byte on every commit.
 *
 * ## How the sync contract maps onto git
 *
 * - **Record version** (per-record compare-and-swap token): the git blob id of the
 *   record's file. It survives rebasing onto another device's commit.
 * - **Cursor**: the dataset id plus the commit the engine last fetched. A fetch diffs that
 *   commit's tree against the current head locally, so it returns exactly the changed
 *   records however many commits lie between them.
 * - **Batch atomicity**: one commit per chunk of a submission. The push names the head it
 *   was built on, and the server moves the ref only if it still points there. A lost race
 *   reads the new head and evaluates every record's version against it again.
 * - **Dataset identity**: the manifest's random dataset id. A branch recreated with a new
 *   manifest is a remote reset, never silently merged.
 * - **Tombstones** are record saves. A record file that vanishes from the tree is remote
 *   data loss and requires review.
 * - **Notifications**: none; the transport polls, which costs one small request when
 *   nothing changed.
 *
 * Two answers differ from the general contract of [SyncTransport], as in Swift: an empty
 * batch is refused (`invalid_batch_size`), and an update of a ciphertext record the
 * branch does not hold is [SyncTransportFailure.RemoteDataReset], because only someone
 * else's hand can have removed it.
 *
 * **Threading.** Main-safe, the constructor included. Operations run one at a time in the
 * order they were called, on `ioDispatcher`, so two calls never interleave cache access
 * across a network suspension. No operation may be called from inside another.
 *
 * **Cancellation** is let through at every suspension. A push that was under way may or
 * may not have landed; the next call reads the branch again.
 */
class GitSyncTransport(
    private val configuration: Configuration,
    /** Carries HTTPS remotes. Null makes one that [shutdown] closes; a given one stays the caller's. */
    private val httpEngine: GitHttpEngine? = null,
    private val now: () -> Instant = Instant::now,
    /**
     * Measures how long ago a preflight was. Should keep counting while the device sleeps
     * (on Android, `SystemClock.elapsedRealtimeNanos`); the default does not, which can
     * only make one fetch see a branch as the preflight before the sleep saw it.
     */
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) : SyncTransport {

    /**
     * Not a data class: whether two configurations need two transports depends on
     * [plainText] and [sshConnector], which have no useful equality.
     */
    class Configuration(
        val remote: GitRemote,
        /** Private snapshot cache. Safe to delete while no transport uses it; keep it out of backups. */
        val cacheDirectory: File,
        /**
         * The library this device was connected to and holds the key for. A branch whose
         * manifest names any other dataset was replaced underneath this device; the data
         * plane stops (`git_library_replaced`) instead of encrypting the local library under
         * a key the new library's other devices do not have. Setup-only transports leave it null.
         */
        val expectedDatasetId: UUID? = null,
        /** Carries SSH remotes; without one they fail as unsupported. Ignored for HTTPS. */
        val sshConnector: GitSshConnector? = null,
        /**
         * The library sealer, needed to read and write a plain-text library's Markdown
         * files. Give it only when the user agreed to a plain-text library. A data-plane
         * transport without it refuses such a library (`git_key_required`).
         */
        val plainText: GitPlainCodec? = null,
        /**
         * The storage mode this device agreed to. A manifest that names another mode (someone
         * with push access turning an encrypted library into plain text) stops sync
         * (`git_library_mode_changed`) until the user reconnects and consents. Setup-only
         * transports leave it null.
         */
        val expectedMode: GitLibraryMode? = null,
    )

    /** What a repository and branch currently hold, for the setup flow. */
    sealed class RepositoryState {
        /** The branch does not exist yet; [initializeRepository] may create it. */
        object Empty : RepositoryState() {
            override fun toString(): String = "Empty"
        }

        data class Library(val datasetId: UUID, val mode: GitLibraryMode) : RepositoryState()

        /** The branch exists but is not a Snippets library. It is never overwritten. */
        object Foreign : RepositoryState() {
            override fun toString(): String = "Foreign"
        }
    }

    private class PreflightDiscovery(val advertisement: GitRefAdvertisement, val sequence: Long, val at: TimeMark)

    /** A commit made here: its id and every object it adds. */
    private class NewCommit(val id: GitObjectId, val objects: List<GitObject>)

    override val identifier: String get() = "git"
    override val supportsPush: Boolean get() = true
    override val pollInterval: Double get() = 60.0
    override val roundPacing: SyncRoundPacing = SyncRoundPacing(
        localChangeDelay = LOCAL_CHANGE_DEBOUNCE,
        localChangeMaximumWait = LOCAL_CHANGE_MAXIMUM_WAIT,
        activationRefreshInterval = ACTIVATION_REFRESH_INTERVAL,
    )
    override val events: Flow<SyncTransportEvent> = emptyFlow()

    private val remote = configuration.remote
    private val accountIdentity: SyncAccountIdentity =
        GitSyncIdentities.account(remote.canonicalLocation, remote.refName)

    // Everything below is touched only by the operation that holds `gate`.
    private val gate = Mutex()

    /**
     * The engine this transport makes when it is given none, and closes on shutdown. Made by
     * the first operation, not the constructor: OkHttp reads the system's trust store.
     */
    private val ownedEngine = lazy(LazyThreadSafetyMode.NONE) { OkHttpGitHttpEngine() }
    private val client: GitWireClient by lazy(LazyThreadSafetyMode.NONE) {
        when (val location = remote.location) {
            is GitRepositoryLocation.Https -> GitSmartHttpClient(remote, httpEngine ?: ownedEngine.value)
            is GitRepositoryLocation.Ssh ->
                GitSshClient(remote, location.location, configuration.sshConnector ?: GitUnavailableSshConnector())
        }
    }
    private val store = GitSnapshotStore(
        configuration.cacheDirectory, GitSyncIdentities.cacheScope(remote.canonicalLocation, remote.refName),
    )
    private val plain = GitPlainLibrary(store, configuration.plainText)

    /** The dataset the engine admitted for data-plane use. Only an explicit review moves it. */
    private var pinnedDatasetId: UUID? = null
    private var uploadPackAdvertisement: GitRefAdvertisement? = null

    /** Counts operations, so a fetch can tell it immediately follows a preflight. */
    private var operationSequence = 0L

    /**
     * A sync round opens with a preflight and its fetch; a fetch that is the very next
     * operation, within a few seconds, reuses the preflight's view of the branch instead of
     * asking again. That halves the cost of every idle poll. Anything in between (a push,
     * another preflight) or a later fetch asks the host afresh.
     */
    private var preflightDiscovery: PreflightDiscovery? = null

    /** A device that could not push (read-only access, say) pauses rewriting edited files. */
    private var normalizationPausedUntil: TimeMark? = null

    @Volatile private var isShutDown = false

    // MARK: Setup

    suspend fun inspectRepository(): RepositoryState = serialized {
        val advertisement = client.discover(GitService.UPLOAD_PACK)
        uploadPackAdvertisement = advertisement
        val head = advertisement.refs[remote.refName] ?: return@serialized RepositoryState.Empty
        val manifest = libraryOrNull(head)?.manifest ?: return@serialized RepositoryState.Foreign
        RepositoryState.Library(manifest.datasetId, manifest.mode)
    }

    /**
     * Creates the library branch if it does not exist and returns its dataset id. An
     * existing library is adopted, never replaced; a foreign branch is refused, so the
     * returned id differs from `datasetId` exactly when another device created the library
     * first. `files` are extra paths under `keys/` written in the same commit.
     *
     * The only operation that ever creates a branch.
     */
    suspend fun initializeRepository(
        datasetId: UUID = UUID.randomUUID(),
        files: Map<String, ByteArray> = emptyMap(),
        mode: GitLibraryMode = GitLibraryMode.ENCRYPTED,
    ): UUID {
        val keys = auxiliaryPaths(files)
        return serialized {
            repeat(MAXIMUM_PUSH_ATTEMPTS) {
                val advertisement = client.discover(GitService.RECEIVE_PACK)
                advertisement.refs[remote.refName]?.let { head ->
                    return@serialized snapshotAt(head).manifest.datasetId
                }
                val content = libraryFiles(GitSyncManifest(datasetId, mode), keys)
                val commit = checkNotNull(
                    newCommit(parent = null, content.mapValues { it.value.id }, content.values, "Create Snippets library"),
                )
                if (push(GitObjectId.ZERO, commit, advertisement) == GitPushResult.UPDATED) return@serialized datasetId
                // Another device created the branch first; adopt it on the next pass. If the
                // branch still does not exist, the host refused the creation itself.
                if (client.discover(GitService.RECEIVE_PACK).refs[remote.refName] == null) {
                    throw permanentFailure("git_push_rejected")
                }
            }
            throw tooManyRaces()
        }
    }

    /**
     * Fails unless the credential may push. Hosts authorize the receive-pack advertisement
     * only for writers, so joining a library with a read-only token is refused at setup
     * instead of at the first sync.
     */
    suspend fun verifyWriteAccess() {
        serialized { client.discover(GitService.RECEIVE_PACK) }
    }

    /**
     * The bytes at `path` in the current library head, or null if absent. Only paths under
     * `keys/` are readable this way.
     */
    suspend fun readFile(path: String): ByteArray? {
        val components = auxiliaryPath(path)
        return serialized {
            healingCache {
                var entries = currentSnapshot().rootEntries
                for (directory in components.dropLast(1)) {
                    val entry = entries.firstOrNull { it.isNamed(directory) }
                    if (entry == null || !entry.isTree) return@healingCache null
                    entries = store.entries(entry.id)
                }
                val file = entries.firstOrNull { it.isNamed(components.last()) }
                if (file == null || !file.isRegularFile) null else store.blobOrNull(file.id)?.content?.copyOf()
            }
        }
    }

    /**
     * Replaces files under `keys/` in one compare-and-swap commit on top of the current
     * head, retrying a lost race. Records and the manifest are never touched. Content the
     * branch already holds makes no commit.
     */
    suspend fun writeFiles(files: Map<String, ByteArray>, message: String) {
        val paths = auxiliaryPaths(files)
        if (paths.isEmpty()) return
        serialized {
            healingCache {
                pushingOnHead { head ->
                    val content = paths.mapValues { GitObject(GitObjectType.BLOB, it.value) }
                    Proposal(newCommit(head, content.mapValues { it.value.id }, content.values, message)) {}
                }
            }
        }
    }

    /**
     * Replaces the library `current` on the branch with a new, empty one named `datasetId`,
     * in one compare-and-swap commit on top of the current head: a new manifest (same
     * storage mode, [GitSyncManifest.ROTATED_SCHEMA_VERSION]), `files` as the whole of
     * `keys/`, and no records. Files this client does not own are kept byte for byte. This
     * is how a library's keys are rotated: nothing sealed under the old library key stays
     * in the tree, and the creating device uploads its library again under the new one.
     *
     * Every other device stops with `git_library_replaced` until it is reconnected. The
     * commit is an ordinary fast-forward, so earlier commits (and the old ciphertext)
     * remain in history.
     *
     * `expectedHead` is the commit the caller has fully synced ([commitOf]). A head that
     * moved since holds changes the caller has not merged; the call fails with the
     * retryable `git_ref_moved` and writes nothing. A branch that already holds `datasetId`
     * is success, so a lost response can be retried.
     */
    suspend fun replaceLibrary(
        current: UUID,
        datasetId: UUID,
        files: Map<String, ByteArray>,
        mode: GitLibraryMode,
        expectedHead: GitObjectId? = null,
    ) {
        val keys = auxiliaryPaths(files)
        serialized {
            healingCache {
                val advertisement = client.discover(GitService.RECEIVE_PACK)
                val headId = advertisement.refs[remote.refName] ?: throw notInitialized()
                val head = snapshotAt(headId)
                if (head.manifest.datasetId == datasetId) return@healingCache
                if (head.manifest.datasetId != current) throw permanentFailure("git_library_replaced")
                if (head.manifest.mode != mode) throw permanentFailure("git_library_mode_changed")
                if (expectedHead != null && expectedHead != headId) throw SyncTransportFailure.Unreachable("git_ref_moved")

                val content = libraryFiles(
                    GitSyncManifest(datasetId, mode, GitSyncManifest.ROTATED_SCHEMA_VERSION), keys,
                )
                // Everything the old library owned goes: its records, its key files and, in a
                // plain-text library, its Markdown files (the new library writes them again).
                val edits = LinkedHashMap<List<String>, GitObjectId?>()
                edits[listOf(GitSyncLayout.RECORDS_NAME)] = null
                edits[listOf(GitSyncLayout.KEYS_NAME)] = null
                if (mode == GitLibraryMode.PLAIN_TEXT) edits[listOf(GitPlainSnippetFile.DIRECTORY_NAME)] = null
                content.mapValuesTo(edits) { it.value.id }
                // Never null: the manifest names another dataset.
                val commit = checkNotNull(newCommit(head, edits, content.values, "Replace library keys"))
                if (push(headId, commit, advertisement) == GitPushResult.UPDATED) return@healingCache
                // A head that did not move was refused by the host; one that moved has changes
                // the caller must sync before trying again.
                if (client.discover(GitService.RECEIVE_PACK).refs[remote.refName] == headId) {
                    throw permanentFailure("git_push_rejected")
                }
                throw SyncTransportFailure.Unreachable("git_ref_moved")
            }
        }
    }

    // MARK: SyncTransport: scope

    override suspend fun resolveAccountIdentity(): SyncAccountIdentity? = preflightScope().identity

    override suspend fun preflightScope(): SyncScopePreflight = serialized {
        healingCache {
            val datasetId = currentSnapshot().manifest.datasetId
            preflightDiscovery = uploadPackAdvertisement
                ?.let { PreflightDiscovery(it, operationSequence, timeSource.markNow()) }
            if (pinnedDatasetId == null) pinnedDatasetId = datasetId
            SyncScopePreflight(identity = accountIdentity, datasetIdentity = datasetIdentity(datasetId))
        }
    }

    override suspend fun resetAfterAccountReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = adoptReviewedScope(expectedIdentity, expectedDatasetIdentity, discardingCache = true)

    override suspend fun resetAfterCheckpointReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = adoptReviewedScope(expectedIdentity, expectedDatasetIdentity, discardingCache = true)

    override suspend fun resetAfterRemoteDataResetReview(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = adoptReviewedScope(expectedIdentity, expectedDatasetIdentity, discardingCache = true)

    /**
     * The cursor lives in the engine's base and the cache is content addressed, so there is
     * no scheduler progress to discard; this pins the reviewed scope for the full fetch.
     */
    override suspend fun resetForLocalFullResync(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
    ) = adoptReviewedScope(expectedIdentity, expectedDatasetIdentity, discardingCache = false)

    private suspend fun adoptReviewedScope(
        expectedIdentity: SyncAccountIdentity?,
        expectedDatasetIdentity: SyncDatasetIdentity?,
        discardingCache: Boolean,
    ) {
        serialized {
            if (expectedIdentity != accountIdentity) throw SyncTransportFailure.AccountChanged()
            if (discardingCache) store.clear()
            val datasetId = currentSnapshot().manifest.datasetId
            if (datasetIdentity(datasetId) != expectedDatasetIdentity) throw datasetReset()
            pinnedDatasetId = datasetId
        }
    }

    /**
     * Waits for an operation in flight. Every later one fails with
     * `git_transport_shut_down`, so nothing touches the cache or the network after this
     * returns.
     */
    override suspend fun shutdown() {
        isShutDown = true
        gate.withLock { if (ownedEngine.isInitialized()) ownedEngine.value.close() }
    }

    // MARK: SyncTransport: data plane

    override suspend fun fetchChanges(since: SyncCursor?): SyncFetch = serialized {
        healingCache {
            val datasetId = establishedDatasetId()
            val head = currentSnapshot(reusingPreflight = true)
            validateDataset(head.manifest)
            if (head.manifest.mode == GitLibraryMode.PLAIN_TEXT) fetchPlain(head, since, datasetId)
            else fetchEncrypted(head, since, datasetId)
        }
    }

    private suspend fun fetchEncrypted(head: GitSnapshot, since: SyncCursor?, datasetId: UUID): SyncFetch {
        val headPin = head.commit to head.tree
        val position = since?.let(GitSyncCursor::parse)?.takeIf { it.datasetId == datasetId }
        if (position != null && position.commit == head.commit) {
            store.pin(listOf(headPin))
            return page(emptyList(), since, datasetId)
        }
        val next = GitSyncCursor(datasetId, head.commit).cursor
        val base = position?.let { store.snapshotOrNull(it.commit) }?.takeIf { it.manifest.datasetId == datasetId }
        if (base != null) {
            val records = changedRecords(base, head)
            // The engine may not adopt the new cursor (for example while a record is
            // quarantined); keep the base it diffed from as well.
            store.pin(listOf(headPin, base.commit to base.tree))
            return page(records, next, datasetId)
        }
        // No usable base: a first fetch, a cursor from another dataset, or a base snapshot
        // this device no longer holds. A full snapshot is always safe.
        val records = allRecords(head)
        store.pin(listOf(headPin))
        return page(records, next, datasetId, isFullResync = true, replacesPriorPages = since != null)
    }

    private fun page(
        records: List<WireRecord>,
        cursor: SyncCursor?,
        datasetId: UUID,
        isFullResync: Boolean = false,
        replacesPriorPages: Boolean = false,
    ): SyncFetch = SyncFetch(
        records = records,
        cursor = cursor,
        isFullResync = isFullResync,
        replacesPriorPages = replacesPriorPages,
        accountIdentity = accountIdentity,
        datasetIdentity = datasetIdentity(datasetId),
    )

    private suspend fun changedRecords(base: GitSnapshot, head: GitSnapshot): List<WireRecord> {
        if (base.recordsTree == head.recordsTree) return emptyList()
        val changed = ArrayList<WireRecord>()
        for (prefix in (base.fanout.keys + head.fanout.keys).sorted()) {
            val before = base.fanout[prefix]
            val after = head.fanout[prefix]
            if (before == after) continue
            val old = before?.let { store.recordEntries(it, prefix) }.orEmpty()
            val new = after?.let { store.recordEntries(it, prefix) }.orEmpty()
            // The apps never delete a record file; tombstones are saves.
            if (!new.keys.containsAll(old.keys)) throw SyncTransportFailure.RemoteDataReset("git_record_removed")
            changed += readRecords(new.filter { (id, blob) -> old[id] != blob })
        }
        return changed
    }

    private suspend fun allRecords(snapshot: GitSnapshot): List<WireRecord> {
        val records = ArrayList<WireRecord>()
        for (prefix in snapshot.fanout.keys.sorted()) {
            records += readRecords(store.recordEntries(snapshot.fanout.getValue(prefix), prefix))
        }
        return records
    }

    private suspend fun readRecords(files: Map<UUID, GitObjectId>): List<WireRecord> =
        files.entries.sortedWith { a, b -> SnippetDisplayOrder.compareUuidStrings(a.key, b.key) }.map { (id, blob) ->
            currentCoroutineContext().ensureActive()
            store.record(id, store.blob(blob))
        }

    override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
        if (records.isEmpty()) throw permanentFailure("invalid_batch_size")
        return serialized {
            val datasetId = establishedDatasetId()
            // The engine offers everything pending at once. Each bounded chunk is its own
            // compare-and-swapped commit; a failure after earlier chunks landed returns their
            // acceptances and a retryable rejection for the rest, never a whole-call throw.
            val results = ArrayList<SyncSubmitResult>(records.size)
            var cursor: SyncCursor? = null
            val queue = ArrayDeque(chunks(records))
            while (queue.isNotEmpty()) {
                val chunk = queue.removeFirst()
                try {
                    requireRunning()
                    cursor = healingCache { submitChunk(chunk, datasetId, results) }
                } catch (cancellation: CancellationException) {
                    throw cancellation
                } catch (error: Exception) {
                    val failure = gitTransportFailure(error)
                    if (failure == permanentFailure("git_push_too_large")) {
                        // The host (or a proxy in front of it) refused the request body. Halve
                        // the commit; a single record that still does not fit is refused on its own.
                        if (chunk.size > 1) {
                            val middle = chunk.size / 2
                            queue.addFirst(chunk.subList(middle, chunk.size))
                            queue.addFirst(chunk.subList(0, middle))
                        } else {
                            results.add(rejected(chunk[0], SyncRejection.Permanent("git_push_too_large")))
                        }
                        continue
                    }
                    // Once anything landed, report it: the rest gets a rejection the engine
                    // retries (or reviews) instead of a whole-call throw that would discard
                    // acknowledgements for pushed commits.
                    if (results.isEmpty()) throw failure
                    val rejection = rejectionForUnsubmitted(failure)
                    records.subList(results.size, records.size).mapTo(results) { rejected(it, rejection) }
                    break
                }
            }
            SyncSubmission(results, cursor, accountIdentity, datasetIdentity(datasetId))
        }
    }

    /** Commits one chunk, adds an outcome for each of its records to `results` and returns the position after it. */
    private suspend fun submitChunk(
        chunk: List<WireRecord>,
        datasetId: UUID,
        results: MutableList<SyncSubmitResult>,
    ): SyncCursor {
        val commit = pushingOnHead { head ->
            val plan = GitCommitPlanner(store, plain).plan(chunk, head)
            val count = plan.acceptedCount
            val message = if (count == 1) "Sync 1 record" else "Sync $count records"
            // Null when nothing was accepted or every accepted record already held identical bytes.
            val commit = if (plan.edits.isEmpty()) null else newCommit(head, plan.edits, plan.blobs, message)
            Proposal(commit) { results.addAll(plan.results) }
        }
        return GitSyncCursor(datasetId, commit).cursor
    }

    // MARK: Plain-text libraries

    private suspend fun fetchPlain(head: GitSnapshot, since: SyncCursor?, datasetId: UUID): SyncFetch {
        plain.requireCodec()
        val position = since?.let(GitSyncCursor::parse)?.takeIf { it.datasetId == datasetId }
        if (position != null && position.commit == head.commit && plain.pendingDeletions.isEmpty()) {
            store.pin(listOf(head.commit to head.tree))
            return page(emptyList(), since, datasetId)
        }
        val base = position?.let { store.snapshotOrNull(it.commit) }?.takeIf { it.manifest.datasetId == datasetId }
        val headLocations = plain.locations(head)
        val baseLocations = base?.let(plain::locations).orEmpty()

        val records = LinkedHashMap<UUID, WireRecord>()
        val rewrites = LinkedHashMap<UUID, GitPlainLibrary.NormalizedFile>()
        for ((id, location) in headLocations) {
            if (base != null && baseLocations[id]?.blob == location.blob) continue
            currentCoroutineContext().ensureActive()
            val outcome = plain.read(id, location)
            records[id] = outcome.record
            outcome.normalized?.let { rewrites[id] = it }
        }
        // Earlier deletions still unrecorded: drop the ones resolved since (a tombstone
        // landed, or the id is back), retry the rest.
        val deletions = LinkedHashMap<UUID, WireRecord>()
        for ((id, location) in baseLocations) {
            if (id in headLocations) continue
            // Ciphertext is never removed by the apps: remote data loss.
            if (location !is GitRecordLocation.Markdown) throw SyncTransportFailure.RemoteDataReset("git_record_removed")
            // A Markdown file deleted by hand deletes the snippet, through the same
            // unexplained-deletion safety as any deletion without the in-app marker.
            plain.handDeletion(id, location)?.let { deletions[id] = it }
        }
        records += deletions
        plain.pendingDeletions.keys.removeAll { it in headLocations }
        plain.pendingDeletions += deletions

        // Rewrite hand-edited files with fresh `sync` metadata (and record hand deletions as
        // tombstones), so the next edit of the same file orders after this one. Every device
        // derives the same bytes, so racing devices converge; one that cannot push still
        // syncs the edits and leaves the rewrite to another.
        val recording = LinkedHashMap(plain.pendingDeletions)
        val versions = LinkedHashMap<UUID, SyncRecordVersion>()
        val normalized = normalize(head, rewrites, recording, versions)
        if (normalized != null) {
            plain.pendingDeletions.keys.removeAll(recording.keys)
            for ((id, version) in versions) {
                // Earlier deletions recorded now are delivered again with their version, so
                // the engine's next edit of that id is not one conflict round behind.
                val record = recording[id] ?: records.getValue(id)
                records[id] = record.copy(recordVersion = version)
            }
        }

        val pins = ArrayList<Pair<GitObjectId, GitObjectId>>(3)
        if (normalized != null) store.retainedTree(normalized)?.let { pins.add(normalized to it) }
        pins.add(head.commit to head.tree)
        if (base != null) pins.add(base.commit to base.tree)
        store.pin(pins)
        return page(
            records.values.sortedWith { a, b -> SnippetDisplayOrder.compareUuidStrings(a.id, b.id) },
            GitSyncCursor(datasetId, normalized ?: head.commit).cursor,
            datasetId,
            isFullResync = base == null,
            replacesPriorPages = base == null && since != null,
        )
    }

    /**
     * One best-effort commit replacing edited files with their normalized form and adding
     * tombstones for files deleted by hand. Returns the commit and fills `versions`, or
     * returns null when there is nothing to do, the branch moved, or this device cannot push.
     */
    private suspend fun normalize(
        head: GitSnapshot,
        rewrites: Map<UUID, GitPlainLibrary.NormalizedFile>,
        deletions: Map<UUID, WireRecord>,
        versions: MutableMap<UUID, SyncRecordVersion>,
    ): GitObjectId? {
        if (rewrites.isEmpty() && deletions.isEmpty() || isShutDown) return null
        if (normalizationPausedUntil?.hasPassedNow() == false) return null
        return try {
            val blobs = ArrayList<GitObject>()
            val edits = LinkedHashMap<List<String>, GitObjectId?>()
            fun write(id: UUID, content: ByteArray, at: (GitObjectId) -> GitRecordLocation) {
                val blob = GitObject(GitObjectType.BLOB, content)
                val location = at(blob.id)
                blobs.add(blob)
                edits[location.path] = blob.id
                versions[id] = location.version
            }
            for ((id, file) in rewrites) write(id, file.content) { GitRecordLocation.Markdown(file.name, it) }
            for ((id, tombstone) in deletions) {
                write(id, GitRecordFile.encode(tombstone)) { GitRecordLocation.Record(id, it) }
            }
            val message = "Normalize ${versions.size} file(s) edited outside Snippets"
            val commit = newCommit(head, edits, blobs, message) ?: return null
            val advertisement = client.discover(GitService.RECEIVE_PACK)
            if (advertisement.refs[remote.refName] != head.commit) return null
            if (push(head.commit, commit, advertisement) == GitPushResult.UPDATED) commit.id else null
        } catch (cancellation: CancellationException) {
            throw cancellation
        } catch (error: Exception) {
            val rejection = (gitTransportFailure(error) as? SyncTransportFailure.Rejected)?.rejection
            if (rejection is SyncRejection.AuthenticationRequired) {
                // Probably read-only access: try again in an hour, not on every poll.
                normalizationPausedUntil = timeSource.markNow() + NORMALIZATION_PAUSE
            }
            null
        }
    }

    // MARK: Commits

    /** The commit to push on a head (null: that head already says it all), and what to do once it holds. */
    private class Proposal(val commit: NewCommit?, val onCommitted: () -> Unit)

    /**
     * Compare-and-swap on the branch: makes a commit for the current head and pushes it,
     * starting over from the new head when another writer was first. Returns the head that
     * holds the proposal.
     */
    private suspend fun pushingOnHead(propose: (GitSnapshot) -> Proposal): GitObjectId {
        var rejectedHead: GitObjectId? = null
        repeat(MAXIMUM_PUSH_ATTEMPTS) {
            requireRunning()
            val advertisement = client.discover(GitService.RECEIVE_PACK)
            val headId = advertisement.refs[remote.refName] ?: throw notInitialized()
            // A rejection that did not move the branch is not a race: a protected branch, a
            // hook, or missing permission. Retrying cannot help.
            if (rejectedHead == headId) throw permanentFailure("git_push_rejected")
            val head = snapshotAt(headId)
            validateDataset(head.manifest)
            val proposal = propose(head)
            if (proposal.commit == null || push(headId, proposal.commit, advertisement) == GitPushResult.UPDATED) {
                proposal.onCommitted()
                return proposal.commit?.id ?: headId
            }
            rejectedHead = headId
        }
        throw tooManyRaces()
    }

    /** A commit of `edits` on `parent` (null: the first one), or null when they change nothing. */
    private fun newCommit(
        parent: GitSnapshot?,
        edits: GitTreeEdits,
        blobs: Collection<GitObject>,
        message: String,
    ): NewCommit? {
        val objects = ArrayList(blobs)
        val root = store.edit(parent?.tree, edits, objects)
        if (root == null || root == parent?.tree) return null
        val content = GitCommit.serialize(root, listOfNotNull(parent?.commit), now(), message)
        val commit = GitObject(GitObjectType.COMMIT, content)
        objects.add(commit)
        return NewCommit(commit.id, objects.distinctBy { it.id })
    }

    private suspend fun push(old: GitObjectId, commit: NewCommit, advertisement: GitRefAdvertisement): GitPushResult {
        val result = client.push(old, commit.id, GitPack.build(commit.objects), advertisement)
        if (result == GitPushResult.UPDATED) {
            try {
                store.install(commit.id, commit.objects.associateBy { it.id })
            } catch (_: IOException) {
                // The push landed; a local cache problem must not turn it into a failure.
            }
        }
        return result
    }

    /**
     * What a library with no records consists of: its manifest, the README of its storage
     * mode and its files under `keys/`.
     */
    private fun libraryFiles(manifest: GitSyncManifest, keys: Map<List<String>, ByteArray>): Map<List<String>, GitObject> {
        val files = LinkedHashMap<List<String>, ByteArray>()
        files[listOf(GitSyncLayout.MANIFEST_NAME)] = manifest.encoded()
        files[listOf(GitSyncLayout.README_NAME)] = GitSyncLayout.readme(manifest.mode).toByteArray(Charsets.UTF_8)
        files += keys
        return files.mapValues { GitObject(GitObjectType.BLOB, it.value) }
    }

    // MARK: Snapshots

    private suspend fun establishedDatasetId(): UUID =
        pinnedDatasetId ?: currentSnapshot().manifest.datasetId.also { pinnedDatasetId = it }

    private suspend fun currentSnapshot(reusingPreflight: Boolean = false): GitSnapshot {
        val reusable = preflightDiscovery?.takeIf {
            reusingPreflight && it.sequence == operationSequence - 1 && it.at.elapsedNow() < PREFLIGHT_REUSE_WINDOW
        }
        preflightDiscovery = null
        val advertisement = reusable?.advertisement
            ?: client.discover(GitService.UPLOAD_PACK).also { uploadPackAdvertisement = it }
        val head = advertisement.refs[remote.refName] ?: throw notInitialized()
        val snapshot = snapshotAt(head)
        validateConnection(snapshot.manifest)
        return snapshot
    }

    /** A library or mode other than the one this device agreed to stops sync until it is reconnected. */
    private fun validateConnection(manifest: GitSyncManifest) {
        val expectedId = configuration.expectedDatasetId
        if (expectedId != null && manifest.datasetId != expectedId) throw permanentFailure("git_library_replaced")
        val expectedMode = configuration.expectedMode
        if (expectedMode != null && manifest.mode != expectedMode) throw permanentFailure("git_library_mode_changed")
    }

    /** The data-plane check: also, a change of the pinned dataset is a reviewed reset. */
    private fun validateDataset(manifest: GitSyncManifest) {
        validateConnection(manifest)
        val pinned = pinnedDatasetId
        if (pinned != null && manifest.datasetId != pinned) throw datasetReset()
    }

    /** The library at `head`, or null when the branch holds something else. */
    private suspend fun libraryOrNull(head: GitObjectId): GitSnapshot? = try {
        snapshotAt(head)
    } catch (failure: GitSyncLayoutException) {
        if (failure.kind != GitSyncLayoutException.Kind.NOT_A_LIBRARY) throw failure
        null
    }

    /** A complete local snapshot of `commit`, downloading only what the cache lacks. */
    private suspend fun snapshotAt(commit: GitObjectId): GitSnapshot {
        store.snapshotOrNull(commit)?.let { return it }
        // Any upload-pack advertisement of this transport will do: only its capabilities and
        // service address are used, and asking again would cost a request.
        val advertisement = uploadPackAdvertisement
            ?: client.discover(GitService.UPLOAD_PACK).also { uploadPackAdvertisement = it }
        val held = store.commits
        // With no haves the second attempt asks for the tip alone.
        for (haves in if (held.isEmpty()) listOf(held) else listOf(held, emptyList())) {
            val pack = try {
                client.fetchPack(commit, haves, advertisement)
            } catch (failure: GitRemoteFailure.ResponseTooLarge) {
                // Catching up through a long history can exceed the limit; the tip may not.
                if (haves.isEmpty()) throw failure
                continue
            }
            val objects = try {
                GitPack.parse(pack, externalBase = store::objectOrNull)
            } catch (_: GitFormatException) {
                throw SyncTransportFailure.Unreachable("git_pack_invalid")
            }
            if (store.install(commit, objects)) return store.snapshot(commit)
            // The server assumed history this device does not keep; ask for everything.
        }
        throw SyncTransportFailure.Unreachable("git_snapshot_incomplete")
    }

    private fun datasetIdentity(datasetId: UUID): SyncDatasetIdentity =
        GitSyncIdentities.dataset(remote.canonicalLocation, remote.refName, datasetId)

    // MARK: Serialization

    /** Runs one operation at a time and reports what goes wrong in it as a closed failure. */
    private suspend fun <T> serialized(operation: suspend () -> T): T = withContext(ioDispatcher) {
        gate.withLock {
            operationSequence += 1
            requireRunning()
            try {
                operation()
            } catch (cancellation: CancellationException) {
                throw cancellation
            } catch (error: Exception) {
                throw gitTransportFailure(error)
            }
        }
    }

    /**
     * The cache is only an optimization. If an object a retained snapshot needs has gone
     * missing or failed its hash check, forget every snapshot and run the operation once
     * more against a fresh download.
     */
    private suspend fun <T> healingCache(operation: suspend () -> T): T = try {
        operation()
    } catch (failure: GitSyncLayoutException) {
        if (failure.kind != GitSyncLayoutException.Kind.MISSING_OBJECT) throw failure
        store.clear()
        operation()
    }

    private fun requireRunning() {
        if (isShutDown) throw SyncTransportFailure.Unreachable("git_transport_shut_down")
    }

    companion object {
        const val MAXIMUM_BATCH_RECORDS = 50
        const val MAXIMUM_COMMIT_BLOB_BYTES = 24 * 1024 * 1024
        const val MAXIMUM_PUSH_ATTEMPTS = 5

        /**
         * Seconds of quiet after the last local edit before Git syncs it. Every Git round
         * that carries a change is a commit and three or four requests; thirty seconds covers
         * the pauses within editing one snippet, and other devices poll once a minute anyway.
         */
        const val LOCAL_CHANGE_DEBOUNCE = 30.0

        /** Continuous editing still reaches the repository at least this often, in seconds. */
        const val LOCAL_CHANGE_MAXIMUM_WAIT = 120.0

        /** Coming back to the app within this many seconds of a successful round starts no other. */
        const val ACTIVATION_REFRESH_INTERVAL = 30.0

        private val PREFLIGHT_REUSE_WINDOW = 3.seconds
        private val NORMALIZATION_PAUSE = 1.hours

        /** The commit a cursor of `datasetId` names: what the engine last fetched. */
        fun commitOf(cursor: SyncCursor, datasetId: UUID): GitObjectId? =
            GitSyncCursor.parse(cursor)?.takeIf { it.datasetId == datasetId }?.commit

        /** At most [MAXIMUM_BATCH_RECORDS] records and about 24 MiB of ciphertext per commit. */
        private fun chunks(records: List<WireRecord>): List<List<WireRecord>> {
            val chunks = ArrayList<List<WireRecord>>()
            var start = 0
            var bytes = 0L
            for (index in records.indices) {
                val size = records[index].blobByteCount
                if (index > start && (index - start >= MAXIMUM_BATCH_RECORDS || bytes + size > MAXIMUM_COMMIT_BLOB_BYTES)) {
                    chunks.add(records.subList(start, index))
                    start = index
                    bytes = 0
                }
                bytes += size
            }
            chunks.add(records.subList(start, records.size))
            return chunks
        }

        private fun rejected(record: WireRecord, rejection: SyncRejection) =
            SyncSubmitResult(record.id, SyncSubmitOutcome.Rejected(rejection))

        /**
         * A reset or an account change is rediscovered on the next round, which then halts
         * for review before anything else is sent.
         */
        private fun rejectionForUnsubmitted(failure: SyncTransportFailure): SyncRejection =
            (failure as? SyncTransportFailure.Rejected)?.rejection ?: SyncRejection.RateLimited(RETRY_DELAY)

        private const val RETRY_DELAY = 5.0
        private fun tooManyRaces() = SyncTransportFailure.Rejected(SyncRejection.RateLimited(RETRY_DELAY))
        private fun notInitialized() = permanentFailure("git_repository_not_initialized")
        private fun datasetReset() = SyncTransportFailure.RemoteDataReset("dataset_reset")

        private fun auxiliaryPaths(files: Map<String, ByteArray>): Map<List<String>, ByteArray> =
            files.entries.associate { auxiliaryPath(it.key) to it.value.copyOf() }

        /** `keys/` plus one to three plain, non-hidden components. */
        private fun auxiliaryPath(path: String): List<String> {
            val components = path.split('/')
            val isValid = components.size in 2..4 && components[0] == GitSyncLayout.KEYS_NAME && components.all { name ->
                name.length in 1..128 && !name.startsWith(".") && name.all {
                    it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '-' || it == '_' || it == '.'
                }
            }
            if (!isValid) throw permanentFailure("git_invalid_path")
            return components
        }
    }
}
