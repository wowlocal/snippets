package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalCodec
import com.khm.snippets.core.sync.journal.samePayload
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncAccountIdentity
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncDatasetIdentity
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncScopePreflight
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.wire.BlobSealer
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import java.io.File
import java.util.UUID

/**
 * Several devices, one backend and their users, with everything that can go wrong between
 * two durable writes, and an oracle for what must come out.
 *
 * ## The oracle
 *
 * Every body anybody types is a text of its own. A user *removes* a text by replacing or
 * deleting it where it is shown. At the end, when everything has settled:
 *
 * - **nothing is lost**: a text nobody removed is in a live record;
 * - **nothing comes back**: a removed text may be there only if somebody else had changed
 *   that record without knowing of the removal. Who knew what is tracked with the versions
 *   themselves: every user action is an event, a version is made knowing certain events, and
 *   whoever takes a version in learns them;
 * - all devices and the backend hold the same bytes, and nobody has anything left to send.
 *
 * Before the end some users have to help. What is in different vaults leaves them, because no
 * device could compare it otherwise. What is too large to send is made smaller or deleted; until
 * then the engine has to name it, and everything else must be the same everywhere.
 */
internal class SimulatedWorld(
    private val random: MergeRandom,
    deviceNames: List<String>,
    val options: Options,
    val dispatcher: CoroutineDispatcher,
    private val makeLibrary: SimulatedWorld.(Device, StorageLocations) -> UserLibrary = { device, _ -> fileLibrary(device) },
    private val connect: (SimulatedWorld, String) -> SyncTransport = { world, _ -> world.MemoryConnection() },
) {
    class Options(
        val secure: Boolean = false,
        /** The devices edit tags too. Two devices that change one tag list need not ever agree (`docs/PLAN.md`). */
        val tags: Boolean = false,
        val faults: Boolean = true,
        /** The account, the remote library, the checkpoint, the transport key or the local library file changes now and then. */
        val resets: Boolean = false,
        /**
         * The local library file is lost at any moment, also in the middle of a conflict, and the
         * user puts back an older one, a part of it, or none.
         */
        val restores: Boolean = false,
        /** Only one device is used at a time, and everything settles in between: then the outcome is exact. */
        val sequential: Boolean = false,
        val maximumRecords: Int = 5,
        /** Another app publishes records with old losing versions attached again, as the shipping Swift app does. */
        val reattaches: Boolean = false,
        /** The vault of each device, or `null` for a device without one. By default all have the same if [secure]. */
        val vaults: List<TestVault?>? = null,
        /** Now and then somebody types a text that is close to the size limit, or above it. */
        val large: Boolean = false,
    )

    val log = ArrayList<String>()

    /** The backend of the account everybody is signed in to. */
    var memory = InMemoryTransport(pageSize = 3)
        private set
    private var account = 1
    private var dataset = 1

    /** A connection to [memory] that says whose it is. */
    inner class MemoryConnection : SyncTransport by memory {
        private val accountNow get() = SyncAccountIdentity(byteArrayOf(account.toByte()))
        private val datasetNow get() = SyncDatasetIdentity(byteArrayOf(dataset.toByte()))

        /** The next fetch finds the scheduler damaged, until it was reviewed. */
        var isDamaged = false

        override suspend fun preflightScope() = SyncScopePreflight(accountNow, datasetNow)

        private fun reset(expectedAccount: SyncAccountIdentity?, expectedDataset: SyncDatasetIdentity?) {
            if (expectedAccount != accountNow) throw SyncTransportFailure.AccountChanged()
            if (expectedDataset != datasetNow) throw SyncTransportFailure.RemoteDataReset("replaced")
            isDamaged = false
        }

        override suspend fun resetAfterAccountReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset(expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetAfterCheckpointReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset(expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetAfterRemoteDataResetReview(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset(expectedIdentity, expectedDatasetIdentity)

        override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) =
            reset(expectedIdentity, expectedDatasetIdentity)

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission =
            memory.submit(records, at).copy(accountIdentity = accountNow, datasetIdentity = datasetNow)

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            if (isDamaged) throw SyncTransportFailure.CheckpointUnreadable("damaged")
            return memory.fetchChanges(since).copy(accountIdentity = accountNow, datasetIdentity = datasetNow)
        }
    }

    val sealer: BlobSealer = testSealer()
    private var timeMs = 1_790_000_000_000L
    private var texts = 0
    private var records = 0

    // The oracle

    private class Removal(val device: Device, val text: String, val id: UUID, val event: Int, val known: Set<Int>, val description: String, var isProvable: Boolean)

    private var events = 0
    private val typed = LinkedHashSet<String>()
    private val removals = ArrayList<Removal>()

    /** Texts that were in a lost library file and nowhere else. No sync can bring those back. */
    private val lostWithFile = HashSet<String>()

    /** What the maker of a version knew, by record and envelope hash. */
    private val knowledge = HashMap<Pair<UUID, String>, Set<Int>>()

    /** See [Device.forgetUnrecorded]. */
    private val adopted = HashSet<UUID>()

    /** The library of the engine's own tests. */
    fun fileLibrary(device: Device): UserLibrary =
        FileLibrary(device.disk, device.name, device.vault, device::now) { device.agreed() }

    val devices = deviceNames.mapIndexed { index, name -> Device(name, skewMs = (index - 1) * 40_000L, options.vaults?.get(index) ?: TestVault.SHARED.takeIf { options.vaults == null && options.secure })
    }

    inner class Device(val name: String, private val skewMs: Long, val vault: TestVault?) {
        val disk = TestDisk()
        private val storage = StorageLocations(File("/nowhere/snippets-simulation/${UUID.randomUUID()}"))
        private val provider = storage.protocolLocations("0123456789abcdef0123456789abcdef")!!
        val library: UserLibrary = makeLibrary(this, storage)
        private val connection = connect(this@SimulatedWorld, name)
        private val transport = DeviceTransport(this, connection)
        private var engine: SyncEngine? = null
        private var owners = RecoveryClaimOwners(UUID.randomUUID())
        val reported = RecordingEvents()
        val lastDeleted = ArrayList<Triple<UUID, Any, Int>>()

        /** What `snippets.json` has held after each thing the user did. */
        private val olderFiles = ArrayList<List<Snippet>>()

        fun keepFile() {
            olderFiles.add(library.ordinary)
        }

        /** The events behind each record as this device has it. */
        val known = HashMap<UUID, Set<Int>>()

        /** [known] when the library was last read by a round. */
        private var knownAtReading: Map<UUID, Set<Int>> = emptyMap()

        /** Records changed in the library, or accepted, by the round that is running, until the base says so. */
        private val unrecorded = HashSet<UUID>()
        private val freshCopies = HashSet<UUID>()

        init {
            library.onApplied = { envelopes -> for (envelope in envelopes) takeIn(envelope) }
            disk.afterStep = { step ->
                if (step == "write:base.json") {
                    unrecorded.clear()
                    unrecordedAcceptances.clear()
                }
                // From here the library remembers that it had them.
                if (step == "library:sidecar" || step == "write:library-metadata.json") {
                    unrecorded.removeAll(freshCopies)
                    unrecorded.removeAll(journal?.arrivals.orEmpty().keys)
                }
            }
        }

        fun now(): Double = AppleTime.fromUnixMillis(timeMs + skewMs)

        fun knows(id: UUID): Set<Int> = known[id].orEmpty()

        private fun takeIn(envelope: SyncEnvelope) {
            val id = envelope.id
            // A conflict copy made here starts with what its source knows.
            val source = if (id in known || id in fetchedKnowledge) null else ConflictCopies.conflictCopyProvenance(envelope)?.sourceId
            known[id] = knows(source ?: id) + fetchedKnowledge[source ?: id].orEmpty()
            unrecorded.add(id)
            if (source != null) {
                freshCopies.add(id)
                // It goes out as it was made, also when the user changes it before anybody reads it.
                knowledge.getOrPut(id to envelope.envelopeHash()) { knows(id) }
            }
        }

        /** What the versions this round fetched knew. */
        private val fetchedKnowledge = HashMap<UUID, Set<Int>>()

        fun fetched(records: List<WireRecord>) {
            for (envelope in records.map { WireCodec.open(it, sealer) }) {
                fetchedKnowledge.merge(envelope.id, knowledge[envelope.id to envelope.envelopeHash()].orEmpty()) { a, b -> a + b }
            }
        }

        fun readLibrary(reading: SyncLibrarySnapshot) {
            if (options.reattaches) for (envelope in reading.envelopes.values) {
                for (variant in ConflictCopies.secureContentConflictVariants(envelope)) {
                    losingVersions.getOrPut(envelope.id) { LinkedHashMap() }[variant.extensionKey] = envelope.x.getValue(variant.extensionKey)
                }
            }
            knownAtReading = HashMap(known)
            for (envelope in reading.envelopes.values) learn(envelope)
        }

        private fun learn(envelope: SyncEnvelope) {
            knowledge.getOrPut(envelope.id to envelope.envelopeHash()) { knownAtReading[envelope.id].orEmpty() }
        }

        /** A version nobody has read was made from the last reading: a deletion, or a new clock. */
        fun offers(records: List<WireRecord>) {
            for (record in records) learn(WireCodec.open(record, sealer))
        }

        val base: SyncBase? get() = disk.bytes(provider.baseFile)?.let(SyncBaseCodec::decode)
        val journal: SyncJournal? get() = disk.bytes(provider.journalFile)?.let(SyncJournalCodec::decode)

        fun agreed(): Map<UUID, SyncEnvelope> {
            val base = base ?: return emptyMap()
            return (journal ?: SyncJournal.EMPTY).projectionKnowledge(base).envelopes
        }

        fun knowsAsSecure(id: UUID): Boolean =
            listOf(agreed()[id], base?.envelope(id), library.sidecar?.envelopes?.get(id)).any { it?.secure == true }

        private suspend fun engine(): SyncEngine = engine ?: SyncEngine.open(
            transport, ReadingLibrary(library, options.vaults != null, ::readLibrary), sealer, SyncEngineFiles(storage, provider, disk, lockTimeoutMillis = 5), name,
            owners, SyncEngineDispatchers(dispatcher, dispatcher), reported, followUpRounds = 2, now = ::now,
        ).also {
            engine = it
            library.attach(it)
            reported.onConsumed = library::deletionsConsumed
        }

        /**
         * The round is over. What it took in, or got accepted, and did not write down counts as
         * this device's own unsent change from now on, and an edit beats a deletion.
         */
        private fun forgetUnrecorded() {
            // What came unchanged is known not to be a change of this device. Only a deletion
            // made here right after may still lose, if the process died before the library
            // remembered the version: nothing tells that the record had arrived.
            val arrived = journal?.arrivals.orEmpty().keys
            for (id in unrecorded) (if (id in arrived) arrivedUnrecorded else adopted).add(id)
            unrecorded.clear()
            freshCopies.clear()
            adopted.addAll(unrecordedAcceptances)
            unrecordedAcceptances.clear()
        }

        /**
         * A second death, between the reading that finds an arrival changed and the journal that says
         * so: the sidecar has forgotten the arrival, and nothing has taken its place.
         */
        private fun forgetProofs() {
            if (disk.log.lastOrNull() !in setOf("library:sidecar", "write:library-metadata.json")) return
            val here = shown()
            for ((id, arrival) in journal?.arrivals.orEmpty()) {
                if (here[id]?.let { samePayload(it, arrival) } != true) arrivedUnrecorded.add(id)
            }
        }

        val arrivedUnrecorded = HashSet<UUID>()

        fun accepted(ids: List<UUID>) = unrecordedAcceptances.addAll(ids)

        private val unrecordedAcceptances = HashSet<UUID>()

        suspend fun kill() {
            forgetUnrecorded()
            fetchedKnowledge.clear()
            engine = null
            owners = RecoveryClaimOwners(UUID.randomUUID())
            disk.revive()
            forgetProofs()
            library.restart()
        }

        suspend fun round(faults: Faults = Faults()): SyncEngineState? {
            disk.revive()
            fetchedKnowledge.clear()
            transport.begin(faults)
            library.beforeApply = { if (faults.typeBeforeApply) user(this) }
            faults.dieAt?.let { disk.dieAt(it, faults.dieAfter) }
            return try {
                val running = engine()
                val state = if (faults.cancelAtCall == null) running.sync(bypassingBackoff = true) else cancelled(running)
                // Whatever the faults: "synced" is said only when everything is, except what is named.
                val wasTyping = faults.typeDuringSubmit || faults.typeDuringFetch || faults.typeBeforeApply
                if (state is SyncEngineState.Idle && !wasTyping) check(!running.hasUnsentChanges()) { "$name says synced and has $journal" }
                state
            } catch (death: ProcessDeath) {
                log("$name dies in it, after ${disk.log.takeLast(3)}")
                kill()
                null
            } finally {
                forgetUnrecorded()
                transport.begin(Faults())
                disk.revive()
                library.beforeApply = {}
            }
        }

        /** A round whose caller is cancelled at one of its calls. */
        private suspend fun cancelled(running: SyncEngine): SyncEngineState? {
            var result: Result<SyncEngineState>? = null
            coroutineScope {
                val caller = launch(start = CoroutineStart.LAZY) { result = runCatching { running.sync(bypassingBackoff = true) } }
                transport.cancelRound = { caller.cancel() }
                caller.start()
            }
            return result?.getOrElse { if (it is CancellationException) null else throw it }
        }

        /** Everything a round can change for good. */
        fun durable(): List<Any?> = listOf(
            library.files, library.sidecar, disk.bytes(provider.baseFile)?.contentHashCode(), disk.bytes(provider.journalFile)?.contentHashCode(),
        )

        /** What the engine says it could not send. */
        val held: Map<UUID, SyncHoldReason> get() = engine?.heldRecords?.value.orEmpty()

        /** Every record as this device would send it. */
        fun shown(): Map<UUID, SyncEnvelope> = library.projected(agreed())

        fun noteDeletion(id: UUID) {
            engine?.noteUserDeletions(setOf(id))
        }

        fun cancelDeletion(id: UUID) {
            engine?.cancelUserDeletions(setOf(id))
        }

        /** The user does whatever the stop asks for. The process may die at that too. */
        suspend fun review(dieAt: Int? = null): SyncEngineState? = try {
            val running = engine()
            dieAt?.let { disk.dieAt(it, after = random.bool()) }
            repeat(2) { running.recoveryAction?.let { running.performRecovery(it) } }
            disk.revive()
            running.state.value
        } catch (death: ProcessDeath) {
            kill()
            null
        }

        val isQuarantined: Boolean get() = LibraryQuarantineMarker(storage, disk).exists()

        /** A library file was replaced, and the full merge that brings back what it lacks has not happened yet. */
        val isRecovering: Boolean get() = isQuarantined ||
            base?.let { it.requiresNonDestructiveLibraryMerge || it.cursor == null } == true

        // What the coordinator does around the engine

        fun damageCheckpoint() {
            (connection as MemoryConnection).isDamaged = true
        }

        /** The payload key changed: everything confirmed is staged to be sealed again. */
        suspend fun changeTransportKey() {
            val base = base ?: return
            if (base.requiresNonDestructiveLibraryMerge || base.requiresTransportFullResync) return
            engine?.close()
            engine = null
            val snapshot = library.snapshot((journal ?: SyncJournal.EMPTY).projectionKnowledge(base))
            val reading = snapshot.envelopes
            readLibrary(snapshot)
            val staged = (journal ?: SyncJournal.EMPTY).notingChangedArrivals(reading, snapshot.lastSeen, base, name, now())
                .reconcileDependencies(reading, base).reconcile(reading, base, name, now())
                .prepareForTransportRekey(reading, base)
            disk.put(provider.journalFile, SyncJournalCodec.encode(staged))
            disk.put(provider.baseFile, SyncBaseCodec.encode(base.stagingTransportRekey()))
        }

        /** `snippets.json` cannot be read, and the user puts back a copy that lacks some records. */
        suspend fun loseLibraryFile() {
            engine?.close()
            engine = null
            val marker = LibraryQuarantineMarker(storage, disk)
            marker.write()
            val kept = library.ordinary.filter { random.int(3) > 0 }
            log("$name recovers its library without ${library.ordinary.size - kept.size} records")
            library.replaceSnippets(kept)
        }

        /**
         * The user takes [id] back into a library that replaced a lost one, before it was reviewed.
         * It is what the user has there now; an unsent text of the lost file was only in the journal.
         */
        fun replaceUnsent(id: UUID) {
            val unsent = journal?.entry(id) ?: return
            val elsewhere = (held().values + devices.filter { it !== this }.flatMap { it.shown().values }).filter { !it.deleted }
            fun text(envelope: SyncEnvelope) = textOf(if (envelope.secure) revealed(envelope) else contentOf(envelope)!!)
            val texts = elsewhere.mapTo(HashSet(), ::text)
            listOfNotNull(unsent.desired, unsent.offered?.envelope).filter { !it.deleted }.map(::text).filterTo(lostWithFile) { it !in texts }
        }

        /** The same at any moment, and what is put back may be older. */
        suspend fun restoreLibraryFile() {
            engine?.close()
            engine = null
            LibraryQuarantineMarker(storage, disk).write()
            val before = library.ordinary
            val secure = library.liveIds.filterTo(HashSet(), library::isSecure)
            val restored = when (random.int(4)) {
                0 -> emptyList()
                1 -> before.filter { random.int(3) > 0 }
                else -> olderFiles.lastOrNull()?.let { olderFiles[random.int(olderFiles.size)] }.orEmpty().filter { it.id !in secure }
            }
            log("$name puts back a library with ${restored.map { "${it.id.toString().takeLast(4)}:${textOf(it.content)}" }}")
            library.replaceSnippets(restored)

            // Everything somebody else has, or the journal has for a record that is not in the
            // library now, has to be there in the end. For the others the user chose the older one.
            val ids = restored.mapTo(HashSet()) { it.id }
            val journal = journal
            val written = journal?.entries.orEmpty().values.flatMap { listOfNotNull(it.desired, it.offered?.envelope) } +
                journal?.conflictDependencies.orEmpty().values.flatMap { edge -> edge.requirements.values.mapNotNull { it.snapshot } }
            val safe = held().values + written.filter { it.id !in ids } + devices.filter { it !== this }.flatMap { it.shown().values }
            val texts = safe.filter { !it.deleted }.mapTo(HashSet()) { textOf(if (it.secure) revealed(it) else contentOf(it)!!) }
            val here = restored.mapTo(HashSet()) { textOf(it.content) }
            // The undo of a deletion that is written down was in the file only as well.
            val deleted = (written + held().values).filter { it.deleted }.mapTo(HashSet()) { it.id }
            before.filter { it.id in deleted || textOf(it.content) !in texts }.map { textOf(it.content) }.filterTo(lostWithFile) { it !in here }
            // The user wants these again. Somebody else who has replaced one may still have done so.
            removals.removeAll { it.text in here && it.device === this }
            lostWithFile.removeAll(here)
        }
    }

    /** Tells the oracle when the engine reads the library. */
    private class ReadingLibrary(
        private val inner: SyncLibraryAccess,
        /** As the app: it says yes also while it has no vault. */
        private val alwaysSupportsCopies: Boolean,
        private val onRead: (SyncLibrarySnapshot) -> Unit,
    ) : SyncLibraryAccess by inner {
        override val supportsSecureConflictMaterialization get() = alwaysSupportsCopies || inner.supportsSecureConflictMaterialization
        override suspend fun snapshot(agreedBase: SyncBase): SyncLibrarySnapshot = inner.snapshot(agreedBase).also(onRead)

        override suspend fun reviewRecoveredLibrary(agreedBase: SyncBase) = inner.reviewRecoveredLibrary(agreedBase)
        override suspend fun finalizeRecoveredLibraryReview() = inner.finalizeRecoveredLibraryReview()
        override suspend fun prepareConflictCopyEvidence(envelopes: List<SyncEnvelope>) = inner.prepareConflictCopyEvidence(envelopes)
        override suspend fun resolveConflictCarriers(resolutions: List<SyncJournal.ConflictCarrierResolution>) =
            inner.resolveConflictCarriers(resolutions)

        override suspend fun materializeConflictPrerequisites(recovery: SyncJournal.ConflictPrerequisiteRecovery) =
            inner.materializeConflictPrerequisites(recovery)

        override suspend fun retainConflictPrerequisiteInstallReceipts(ids: Set<UUID>) =
            inner.retainConflictPrerequisiteInstallReceipts(ids)
    }

    /** What goes wrong in one round. */
    data class Faults(
        val dieAt: Int? = null,
        val dieAfter: Boolean = false,
        val loseReply: Boolean = false,
        val offline: Boolean = false,
        val acceptAtMost: Int? = null,
        val duplicatePages: Boolean = false,
        val invalidateCursor: Boolean = false,
        val dropCursor: Boolean = false,
        val cancelAtCall: Int? = null,
        val typeDuringSubmit: Boolean = false,
        val typeDuringFetch: Boolean = false,
        val typeBeforeApply: Boolean = false,
    )

    /** The way to the backend of one device, with its faults. Every call is a step a process can die at. */
    private inner class DeviceTransport(private val device: Device, private val inner: SyncTransport) : SyncTransport by inner {
        private var faults = Faults()
        var cancelRound: () -> Unit = {}

        fun begin(faults: Faults) {
            this.faults = faults
            cancelRound = {}
            isInSnapshot = false
        }

        private var calls = 0
        private var isInSnapshot = false

        private suspend fun called() {
            calls += 1
            if (faults.cancelAtCall?.let { calls % 4 == it % 4 } == true) cancelRound()
            if (faults.offline) throw SyncTransportFailure.Unreachable("simulated")
        }

        override val roundPacing get() = inner.roundPacing
        override suspend fun resolveAccountIdentity(): SyncAccountIdentity? = inner.resolveAccountIdentity()
        override suspend fun preflightScope(): SyncScopePreflight = inner.preflightScope().also { device.disk.step("preflight") {} }
        override suspend fun acknowledgeFetched(through: SyncCursor?) {
            device.disk.step("acknowledge") {}
            inner.acknowledgeFetched(through)
        }

        override suspend fun resetForLocalFullResync(expectedIdentity: SyncAccountIdentity?, expectedDatasetIdentity: SyncDatasetIdentity?) {
            called()
            device.disk.step("reset") {}
            inner.resetForLocalFullResync(expectedIdentity, expectedDatasetIdentity)
        }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            called()
            device.disk.step("submit") {}
            for (record in records) assertSwiftTakes(WireCodec.open(record, sealer))
            device.offers(records)
            if (inner is MemoryConnection) memory.configure { acceptAtMostPerBatch = faults.acceptAtMost }
            val submission = inner.submit(records, at)
            if (inner is MemoryConnection) memory.configure { acceptAtMostPerBatch = null }
            val accepted = submission.results.filter { it.outcome is SyncSubmitOutcome.Accepted }.map { it.id }
            log("  ${device.name} submits ${records.joinToString { brief(it) + if (it.id in accepted) "" else " refused" }}")
            device.accepted(accepted)
            if (faults.typeDuringSubmit) user(device)
            device.disk.step("submitted") {}
            if (faults.loseReply) throw SyncTransportFailure.Unreachable("simulated lost reply")
            device.fetched(submission.rejections.mapNotNull { (it.rejection as? SyncRejection.Conflict)?.remote })
            return submission
        }

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            called()
            device.disk.step("fetch") {}
            if (inner is MemoryConnection) {
                memory.configure {
                    deliverPagesTimes = if (faults.duplicatePages) 2 else 1
                    if (faults.invalidateCursor) invalidateCursorOnNextFetch = true
                    if (faults.dropCursor) dropCursorOnNextFetch = true
                }
                faults = faults.copy(invalidateCursor = false, dropCursor = false)
            }
            var page = inner.fetchChanges(since)
            // The fake says so on the first page of a snapshot only; a real backend has to say it on every one.
            if (isInSnapshot && !page.isFullResync) page = page.copy(isFullResync = true)
            isInSnapshot = page.isFullResync && page.hasMore
            if (page.records.isNotEmpty()) log("  ${device.name} fetches ${page.records.joinToString(transform = ::brief)}")
            device.fetched(page.records)
            if (faults.typeDuringFetch) user(device)
            return page
        }
    }

    fun log(line: String) {
        log += line
    }

    private fun brief(record: WireRecord): String = brief(WireCodec.open(record, sealer))

    private fun revealed(envelope: SyncEnvelope): String {
        val vault = if (envelope.x[SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY]?.textOrNull == TestVault.RIVAL.kid) TestVault.RIVAL else TestVault.SHARED
        return vault.reveal(vault.record(envelope.id, "").copy(sealed = contentOf(envelope)!!))
    }

    private fun brief(envelope: SyncEnvelope): String {
        val id = envelope.id.toString().takeLast(4)
        if (envelope.deleted) return "$id:deleted"
        val body = if (envelope.secure) revealed(envelope) else contentOf(envelope)!!
        val text = textOf(body).let { if (envelope.secure) "($it)" else it } + if (body.length > 1_000) "[${body.length}]" else ""
        return "$id:$text@${envelope.hlc.wallMs % 100_000}" + if (ConflictCopies.hasUnresolvedContentConflict(envelope)) "+carrier" else ""
    }

    // Users

    private fun event(device: Device, id: UUID): Int {
        timeMs += 1 + random.int(5_000)
        val event = ++events
        device.known[id] = device.knows(id) + event
        return event
    }

    /** Deletions that proved nothing and were undone. */
    private val undoneWithoutProof = HashSet<Triple<Device, UUID, String>>()

    private fun remove(device: Device, id: UUID, text: String, known: Set<Int>, event: Int, what: String) {
        // A recovered library keeps what it has until it was compared with everybody else's.
        // And a deletion that was undone and done again may be, for the engine, still the first one.
        val isProvable = !isProofLost && devices.none { it.isRecovering } && Triple(device, id, text) !in undoneWithoutProof
        removals.add(Removal(device, text, id, event, known, "$what of $text on ${device.name}", isProvable))
    }

    /** What a sequential world must end with: text and name by record. */
    val expected = HashMap<UUID, Pair<String, String>>()

    suspend fun user(device: Device) {
        if (device.isQuarantined && device.library !is FileLibrary) return
        val ids = device.library.liveIds.sortedWith(ConflictCopies.idOrder)
        when (random.int(12)) {
            in 0..4 -> if (ids.isEmpty()) create(device) else editBody(device, random.pick(ids))
            5 -> create(device)
            6, 7 -> if (ids.isNotEmpty()) delete(device, random.pick(ids))
            8 -> undo(device)
            9 -> if (ids.isNotEmpty()) move(device, random.pick(ids))
            else -> if (ids.isNotEmpty()) editDetails(device, random.pick(ids))
        }
        if (options.restores) device.keepFile()
    }

    private fun text(device: Device) = "${device.name.take(1)}${++texts}".also(typed::add)

    /** What somebody types: a [text] of its own and, now and then, very much after it. */
    private fun body(text: String, secure: Boolean): String {
        if (!options.large || !random.oneIn(3)) return text
        // Sealed, a text takes a third more.
        val limit = ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES - RECORD_OVERHEAD
        val size = when (random.int(4)) {
            0 -> limit + 1_000
            1 -> ConflictCopies.MAXIMUM_CONTENT_CONFLICT_VARIANT_BYTES - 2_000 + random.int(4_000)
            else -> limit - random.int(600)
        }
        return text + LARGE_MARK + "x".repeat(if (secure) size / 4 * 3 else size)
    }

    private fun textOf(body: String): String = body.substringBefore(LARGE_MARK)

    private fun textOn(device: Device, id: UUID): String = textOf(device.library.body(id))

    private suspend fun create(device: Device) {
        if (records >= options.maximumRecords) return
        val id = MergeFixtures.id(++records)
        val text = text(device)
        val secure = device.library.vault != null && random.bool() && device.library.isUnlocked
        event(device, id)
        log("${device.name} creates ${id.toString().takeLast(4)}: $text${if (secure) " (secure)" else ""}")
        device.library.add(id, body(text, secure), name = "Record $records", keyword = "kw$records", secure = secure)
        expected[id] = text to "Record $records"
    }

    private suspend fun editBody(device: Device, id: UUID, maySurprise: Boolean = true) {
        if (device.library.isSecure(id) && !device.library.isUnlocked) return editDetails(device, id)
        val old = textOn(device, id)
        val known = device.knows(id)
        val text = text(device)
        val event = event(device, id)
        log("${device.name} edits ${id.toString().takeLast(4)}: $old -> $text")
        remove(device, id, old, known, event, "replacement")
        device.library.edit(id, body = if (maySurprise) body(text, device.library.isSecure(id)) else text)
        expected[id] = text to device.library.snippet(id).name
    }

    private suspend fun editDetails(device: Device, id: UUID) {
        event(device, id)
        if (options.tags && random.bool()) {
            val tags = device.library.snippet(id).tags
            val changed = if (tags.isNotEmpty() && random.oneIn(3)) tags.drop(1) else tags + "tag${random.int(6)}"
            log("${device.name} tags ${id.toString().takeLast(4)}: $changed")
            device.library.edit(id, tags = changed)
        } else if (random.bool()) {
            val name = "Name ${events}"
            log("${device.name} renames ${id.toString().takeLast(4)}: $name")
            device.library.edit(id, name = name)
            expected[id] = expected[id]?.copy(second = name) ?: (textOn(device, id) to name)
        } else {
            log("${device.name} pins ${id.toString().takeLast(4)}")
            device.library.edit(id, isPinned = !device.library.snippet(id).isPinned)
        }
    }

    private suspend fun move(device: Device, id: UUID) {
        if (device.library.vault == null || !device.library.isUnlocked) return editDetails(device, id)
        event(device, id)
        val wasSecure = device.library.isSecure(id)
        log("${device.name} ${if (wasSecure) "demotes" else "promotes"} ${id.toString().takeLast(4)}")
        if (wasSecure) device.library.demote(id) else device.library.promote(id)
    }

    private suspend fun delete(device: Device, id: UUID) {
        // What a recovered library lacks before the review is not a deletion, and the app does not let anybody edit it.
        if (device.isQuarantined) return
        // The deletion of a record the others know as sealed names its vault, and a device with
        // another vault refuses it for good, as in Swift. So it leaves the vault first, and is sent.
        if (options.vaults != null) {
            if (device.library.isSecure(id)) return move(device, id)
            if (device.knowsAsSecure(id)) return
        }
        val text = textOn(device, id)
        val known = device.knows(id)
        val event = event(device, id)
        val inApp = random.bool()
        log("${device.name} deletes ${id.toString().takeLast(4)}: $text")
        remove(device, id, text, known, event, "deletion")
        device.library.delete(id)?.let { device.lastDeleted.add(Triple(id, it, event)) }
        if (inApp) device.noteDeletion(id)
        expected.remove(id)
    }

    private suspend fun undo(device: Device) {
        val (id, deleted, deletion) = device.lastDeleted.removeLastOrNull() ?: return
        if (id in device.library.liveIds) return
        if (!device.library.restore(deleted)) return
        if (device.isRecovering) {
            // As in [remove]: it is part of the recovered library now, which keeps what it has. No
            // deletion from before that, on any device, is proof against it.
            val text = textOn(device, id)
            removals.filter { it.id == id && it.text == text }.forEach { it.isProvable = false }
            device.replaceUnsent(id)
        }
        event(device, id)
        // Exactly the version that was there may go on, which knows of neither.
        removals.filter { it.event == deletion && !it.isProvable }.mapTo(undoneWithoutProof) { Triple(it.device, it.id, it.text) }
        removals.removeAll { it.event == deletion }
        device.cancelDeletion(id)
        log("${device.name} undoes the deletion of ${id.toString().takeLast(4)}: ${textOn(device, id)}")
        expected[id] = textOn(device, id) to device.library.snippet(id).name
    }

    // Playing

    private fun randomFaults(): Faults {
        if (!options.faults || random.oneIn(3)) return Faults(typeDuringFetch = !options.sequential && random.oneIn(6))
        val typing = !options.sequential
        return when (random.int(9)) {
            0, 1, 2 -> Faults(dieAt = 1 + random.int(30), dieAfter = random.bool(), typeDuringSubmit = typing && random.oneIn(4))
            3 -> Faults(loseReply = true, typeDuringSubmit = typing && random.oneIn(3))
            4 -> Faults(offline = true)
            5 -> Faults(acceptAtMost = random.int(3))
            6 -> Faults(duplicatePages = random.bool(), invalidateCursor = random.bool(), dropCursor = random.bool())
            7 -> Faults(cancelAtCall = random.int(4), typeDuringFetch = typing && random.oneIn(3))
            else -> Faults(typeBeforeApply = typing, typeDuringSubmit = typing && random.bool())
        }
    }

    /** Every losing version that was ever inside a record of somebody's library, by record. */
    private val losingVersions = HashMap<UUID, LinkedHashMap<String, JsonValue>>()

    /** The current version of a record, with losing versions it had before. Nobody has edited anything. */
    private fun reattach() {
        val held = held()
        val candidates = losingVersions.keys.filter { held[it]?.deleted == false }.sorted()
        if (candidates.isEmpty()) return
        val current = held.getValue(random.pick(candidates))
        val again = losingVersions.getValue(current.id).entries.fold(current) { envelope, (key, value) -> envelope.withExtension(key, value) }
        knowledge[again.id to again.envelopeHash()] = knowledge[current.id to current.envelopeHash()].orEmpty()
        memory.seed(listOf(WireCodec.seal(again, sealer)))
        log("another app publishes ${brief(again)}")
    }

    suspend fun play(steps: Int) {
        repeat(steps) {
            if (options.reattaches && random.oneIn(6)) reattach()
            val device = random.pick(devices)
            if (options.restores && random.oneIn(10) && devices.none { it.isRecovering }) {
                device.restoreLibraryFile()
                // What was deleted before may be in the older file, or was deleted in the lost one only.
                forgetProofs()
                return@repeat
            }
            if (options.sequential) {
                user(device)
                repeat(random.int(4)) { faultyRound(random.pick(devices)) }
                settle()
            } else {
                when (random.int(if (options.resets) 11 else 10)) {
                    10 -> change(device)
                    in 0..4 -> user(device)
                    5 -> if (device.library.vault == null) {
                        if (options.vaults != null && random.oneIn(4)) {
                            device.library.join(TestVault.SHARED)
                            log("${device.name} gets the vault")
                        }
                    } else {
                        device.library.isUnlocked = !device.library.isUnlocked
                        log("${device.name} ${if (device.library.isUnlocked) "unlocks" else "locks"} its vault")
                    }
                    else -> faultyRound(device)
                }
            }
        }
    }

    /** Something bigger than an edit happens. */
    private suspend fun change(device: Device) {
        // What a damaged library lacks is only in the old remote library until the first full fetch.
        if (devices.any { it.isRecovering }) return
        when (random.int(5)) {
            0 -> {
                account += 1
                memory = InMemoryTransport(pageSize = 3)
                log("everybody is signed in to account $account")
                forgetProofs()
            }
            1 -> {
                dataset += 1
                memory = InMemoryTransport(pageSize = 3)
                log("the remote library is replaced by an empty one")
                forgetProofs()
            }
            2 -> {
                log("the checkpoint of ${device.name} is damaged")
                device.damageCheckpoint()
            }
            3 -> {
                log("${device.name} gets another transport key")
                device.changeTransportKey()
            }
            else -> {
                // What was typed since the last round was in the lost file only.
                settle()
                device.loseLibraryFile()
            }
        }
    }

    /** Another remote library: nobody can tell what was deleted from this one, until it has taken in every device. */
    private fun forgetProofs() {
        isProofLost = true
        for (removal in removals) removal.isProvable = false
    }

    private var isProofLost = false

    private suspend fun faultyRound(device: Device) {
        timeMs += 1 + random.int(500)
        val faults = randomFaults()
        log("${device.name} syncs, $faults".replace(", dieAt=null, dieAfter=false", "").replace(Regex(", \\w+=(false|null)"), ""))
        val state = device.round(faults)
        if (state is SyncEngineState.Halted && (options.resets || options.restores || isExpected(state))) {
            if (random.bool()) log("${device.name} reviews ${state.detail.code}: ${device.review(dieAt = 1 + random.int(8))}")
            return
        }
        check(state !is SyncEngineState.Halted) { "${device.name} stopped: $state ${(state as SyncEngineState.Halted).detail.arguments}" }
        check(device.reported.unexpected.isEmpty()) { "unexpected: ${device.reported.unexpected.map { it.stackTraceToString() }}" }
        if (options.faults && random.oneIn(8)) {
            log("${device.name} restarts")
            device.kill()
        }
    }

    private fun isExpected(stop: SyncEngineState.Halted) = options.vaults != null && stop.reason == HaltReason.VAULT_UNREADABLE

    /** Rounds without faults, until none of them does anything. Not everybody has to be able to finish. */
    private suspend fun calm() {
        repeat(30) {
            var isQuiet = true
            for (device in devices) {
                timeMs += 1
                val before = device.durable()
                var state = device.round()
                if (state is SyncEngineState.Halted && isExpected(state)) {
                    // The review only lifts the stop. Whether anything has changed shows in the next round.
                    device.review()
                    state = device.round()
                }
                if (state is SyncEngineState.Halted) {
                    check(options.resets || options.restores || isExpected(state)) { "${device.name} stopped: $state ${state.detail.arguments}" }
                    if (!isExpected(state)) {
                        device.review()
                        isQuiet = false
                    }
                } else {
                    check(state is SyncEngineState.Idle || state is SyncEngineState.WaitingForVault) { "${device.name} is $state" }
                }
                // A record that waits makes the feed start before it each time, so numbers say nothing.
                if (device.durable() != before) isQuiet = false
            }
            if (isQuiet) return
        }
        error("the devices never come to rest: ${devices.map { "${it.name} ${it.journal}" }}")
    }

    /** Everybody takes everything out of the vaults. */
    private suspend fun leaveVaults() {
        repeat(12) {
            calm()
            val sealed = devices.flatMap { device -> device.library.liveIds.filter(device.library::isSecure).map { device to it } }
            if (sealed.isEmpty()) return
            for ((device, id) in sealed.distinctBy { it.second }) move(device, id)
        }
        error("something never leaves the vaults")
    }

    /** What is held back is named, all the rest is everywhere, and then the users make it smaller. */
    private suspend fun resolveHeld() {
        repeat(20) {
            calm()
            val held = held()
            val everywhere = devices.flatMap { device -> device.library.liveIds.map { textOn(device, it) } } +
                held.values.filter { !it.deleted }.map { textOf(if (it.secure) revealed(it) else contentOf(it)!!) }
            val lost = typed - removals.mapTo(HashSet()) { it.text } - everywhere.toSet()
            check(lost.isEmpty()) { "lost while something is held back: $lost" }
            for (device in devices) {
                val unsent = device.shown().filter { (id, envelope) -> held[id]?.envelopeHash() != envelope.envelopeHash() }.keys
                check(device.held.keys.containsAll(unsent)) { "${device.name} does not say that it keeps back ${unsent - device.held.keys}" }
                val shown = device.library.liveIds
                // Deleted here, but it was the copy of a conflict, and the rest of that has to go out first.
                val waiting = device.journal?.conflictDependencies.orEmpty()
                    .map { (sourceId, edge) -> edge.requirements.values.map { it.copyId } + sourceId }
                    .filter { ids -> ids.any { it in device.held } }.flatten()
                    .filter { device.journal?.entry(it)?.desired?.deleted == true }
                val gone = held.filterValues { !it.deleted }.keys - shown - device.held.keys - waiting.toSet()
                check(gone.isEmpty()) {
                    val journal = device.journal
                    "${device.name} lacks $gone; it holds back ${device.held}, wants ${gone.map { journal?.entry(it) }}, " +
                        "waits ${journal?.conflictDependencies?.map { (id, edge) -> id to edge.requirements.values.map { it.copyId } }}"
                }
            }
            val stuck = devices.filter { it.held.isNotEmpty() }
            if (stuck.isEmpty()) return
            for (device in stuck) for ((id, reason) in device.held) {
                if (id !in device.library.liveIds) continue
                log("${device.name} cannot send ${id.toString().takeLast(4)}: $reason")
                val waitsForCopy = device.journal!!.dependency(id)?.requirements.orEmpty().values.any { it.copyId in device.held }
                when {
                    reason == SyncHoldReason.RECORD_TOO_LARGE -> if (random.oneIn(3)) delete(device, id) else editBody(device, id, maySurprise = false)
                    // The other version is too large to be kept beside this one, whatever this one is.
                    !waitsForCopy -> delete(device, id)
                }
            }
        }
        error("something is always held back: ${devices.map { "${it.name} ${it.held}" }}")
    }

    /** Faultless rounds until nobody has anything to send. */
    suspend fun settle(limit: Int = 40) {
        log("-- everything settles")
        for (device in devices) device.library.isUnlocked = true
        if (options.vaults != null) leaveVaults()
        if (options.large) resolveHeld()
        repeat(limit) {
            var isQuiet = true
            for (device in devices) {
                timeMs += 1
                val before = device.reported.reports.size
                val state = device.round()
                if ((options.resets || options.restores) && state is SyncEngineState.Halted) {
                    log("${device.name} reviews ${state.detail.code}: ${device.review()}")
                    isQuiet = false
                    continue
                }
                check(state is SyncEngineState.Idle) { "${device.name} is $state ${(state as? SyncEngineState.Halted)?.detail?.arguments}" }
                val report = device.reported.reports.drop(before).single()
                if (report.uploaded > 0 || report.merged > 0 || device.journal?.isEmpty != true) isQuiet = false
            }
            if (isQuiet) {
                isProofLost = false
                return
            }
        }
        error("the devices never settle: ${devices.map { "${it.name} ${it.journal}" }}")
    }

    /** Faultless rounds that need not lead anywhere, as long as each of them ends. */
    suspend fun runFor(rounds: Int) {
        for (device in devices) device.library.isUnlocked = true
        repeat(rounds) {
            for (device in devices) {
                timeMs += 1
                check(device.round() is SyncEngineState.Idle)
                check(device.reported.reports.last().rounds <= 4) { "one sync ran ${device.reported.reports.last().rounds} rounds" }
            }
        }
    }

    fun held(): Map<UUID, SyncEnvelope> = memory.snapshot.associate { it.id to WireCodec.open(it, sealer) }

    fun verify(expectConvergence: Boolean = true, held: Map<UUID, SyncEnvelope> = held()) {
        val live = held.filterValues { !it.deleted }
        if (expectConvergence) {
            // What another app attached again may stay on the backend. No device here shows it.
            fun SyncEnvelope.cleaned() = if (options.reattaches) copy(x = x.filterKeys { !ConflictCopies.isContentConflictV1Extension(it) }) else this
            val expected = live.mapValues { MergeFixtures.canonical(it.value.cleaned()) }
            for (device in devices) {
                val base = device.base!!
                val shown = device.library.projected(base.envelopes).mapValues { MergeFixtures.canonical(it.value) }
                check(shown == expected) { "${device.name} and the backend differ in ${(shown.keys + expected.keys).filter { shown[it] != expected[it] }}" }
                check(device.library.sidecar!!.envelopes.values.none { ConflictCopies.hasUnresolvedContentConflict(it) })
            }
            check(live.values.none { ConflictCopies.hasUnresolvedContentConflict(it.cleaned()) }) { "a losing body is still inside its record" }
        }
        val bodies = devices[0].library.bodies().mapValues { textOf(it.value) }
        val removed = removals.mapTo(HashSet()) { it.text }
        val lost = typed - removed - lostWithFile - bodies.values.toSet()
        check(lost.isEmpty()) { "lost: $lost" }

        for ((id, text) in bodies) {
            val known = devices[0].knows(id)
            for (removal in removals) {
                if (removal.text != text || removal.id != id || !removal.isProvable) continue
                if (id in adopted || id in removal.device.arrivedUnrecorded) continue
                check(known.any { it != removal.event && it !in removal.known }) {
                    "came back in ${id.toString().takeLast(4)}: ${removal.description}"
                }
            }
        }
        if (options.sequential) {
            val shown = bodies.mapValues { (id, text) -> text to devices[0].library.snippet(id).name }
            check(shown == expected) { "expected $expected, got $shown" }
        }
    }

    private companion object {
        const val LARGE_MARK = "~"

        /** About what a record takes besides its text. */
        const val RECORD_OVERHEAD = 560
    }
}
