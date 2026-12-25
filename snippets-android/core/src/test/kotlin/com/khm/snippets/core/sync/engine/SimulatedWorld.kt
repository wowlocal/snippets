package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.io.StorageLocations
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.state.RecoveryClaimOwners
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalCodec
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
 */
internal class SimulatedWorld(
    private val random: MergeRandom,
    deviceNames: List<String>,
    private val options: Options,
    private val dispatcher: CoroutineDispatcher,
    private val connect: (SimulatedWorld, String) -> SyncTransport = { world, _ -> world.memory },
) {
    class Options(
        val secure: Boolean = false,
        /** The devices edit tags too. Two devices that change one tag list need not ever agree (`docs/PLAN.md`). */
        val tags: Boolean = false,
        val faults: Boolean = true,
        /** Only one device is used at a time, and everything settles in between: then the outcome is exact. */
        val sequential: Boolean = false,
        val maximumRecords: Int = 5,
    )

    val log = ArrayList<String>()
    val memory = InMemoryTransport(pageSize = 3)
    val sealer: BlobSealer = testSealer()
    private var timeMs = 1_790_000_000_000L
    private var texts = 0
    private var records = 0

    // The oracle

    private class Removal(val device: Device, val text: String, val id: UUID, val event: Int, val known: Set<Int>, val description: String)

    private var events = 0
    private val typed = LinkedHashSet<String>()
    private val removals = ArrayList<Removal>()

    /** What the maker of a version knew, by record and envelope hash. */
    private val knowledge = HashMap<Pair<UUID, String>, Set<Int>>()

    /** See [Device.forgetUnrecorded]. */
    private val adopted = HashSet<UUID>()

    val devices = deviceNames.mapIndexed { index, name -> Device(name, skewMs = (index - 1) * 40_000L) }

    inner class Device(val name: String, private val skewMs: Long) {
        val disk = TestDisk()
        private val storage = StorageLocations(File("/nowhere/snippets-simulation/${UUID.randomUUID()}"))
        private val provider = storage.protocolLocations("0123456789abcdef0123456789abcdef")!!
        val library = FileLibrary(disk, name, if (options.secure) TestVault.SHARED else null, ::now, { agreed() })
        private val transport = DeviceTransport(this, connect(this@SimulatedWorld, name))
        private var engine: SyncEngine? = null
        private var owners = RecoveryClaimOwners(UUID.randomUUID())
        val reported = RecordingEvents()
        val lastDeleted = ArrayList<Triple<UUID, FileLibrary.Deleted, Int>>()

        /** The events behind each record as this device has it. */
        val known = HashMap<UUID, Set<Int>>()

        /** [known] when the library was last read by a round. */
        private var knownAtReading: Map<UUID, Set<Int>> = emptyMap()

        /** Records changed in the library, or accepted, by the round that is running, until the base says so. */
        private val unrecorded = HashSet<UUID>()
        private val freshCopies = HashSet<UUID>()

        init {
            library.onApplied = { envelopes -> for (envelope in envelopes) takeIn(envelope) }
            disk.beforeStep = { step ->
                if (step == "write:base.json") unrecorded.clear()
                // From here the library remembers that it had them.
                if (step == "library:sidecar") unrecorded.removeAll(freshCopies)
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
            if (source != null) freshCopies.add(id)
        }

        /** What the versions this round fetched knew. */
        private val fetchedKnowledge = HashMap<UUID, Set<Int>>()

        fun fetched(records: List<WireRecord>) {
            for (envelope in records.map { WireCodec.open(it, sealer) }) {
                fetchedKnowledge.merge(envelope.id, knowledge[envelope.id to envelope.envelopeHash()].orEmpty()) { a, b -> a + b }
            }
        }

        fun readLibrary(reading: SyncLibrarySnapshot) {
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

        private fun agreed(): Map<UUID, SyncEnvelope> {
            val base = base ?: return emptyMap()
            return (journal ?: SyncJournal.EMPTY).projectionKnowledge(base).envelopes
        }

        private suspend fun engine(): SyncEngine = engine ?: SyncEngine.open(
            transport, ReadingLibrary(library, ::readLibrary), sealer, SyncEngineFiles(storage, provider, disk, lockTimeoutMillis = 5), name,
            owners, SyncEngineDispatchers(dispatcher, dispatcher), reported, followUpRounds = 2, now = ::now,
        ).also { engine = it }

        /**
         * The round is over. What it took in, or got accepted, and did not write down counts as
         * this device's own unsent change from now on, and an edit beats a deletion.
         */
        private fun forgetUnrecorded() {
            // What came unchanged is known not to be a change of this device. Only a deletion
            // made here right after may still lose: nothing tells that the record had arrived.
            val arrived = journal?.arrivals.orEmpty().keys
            for (id in unrecorded) (if (id in arrived) arrivedUnrecorded else adopted).add(id)
            unrecorded.clear()
        }

        val arrivedUnrecorded = HashSet<UUID>()

        fun accepted(ids: List<UUID>) = unrecorded.addAll(ids)

        fun kill() {
            forgetUnrecorded()
            fetchedKnowledge.clear()
            engine = null
            owners = RecoveryClaimOwners(UUID.randomUUID())
            disk.revive()
        }

        suspend fun round(faults: Faults = Faults()): SyncEngineState? {
            disk.revive()
            fetchedKnowledge.clear()
            transport.begin(faults)
            library.beforeApply = { if (faults.typeBeforeApply) user(this) }
            faults.dieAt?.let { disk.dieAt(it, faults.dieAfter) }
            return try {
                val running = engine()
                if (faults.cancelAtCall == null) running.sync(bypassingBackoff = true) else cancelled(running)
            } catch (death: ProcessDeath) {
                log("$name dies in it, after ${disk.log.takeLast(3)}")
                kill()
                null
            } finally {
                forgetUnrecorded()
                transport.begin(Faults())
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

        fun noteDeletion(id: UUID) {
            engine?.noteUserDeletions(setOf(id))
        }

        fun cancelDeletion(id: UUID) {
            engine?.cancelUserDeletions(setOf(id))
        }

        val state: SyncEngineState? get() = engine?.state?.value
    }

    /** Tells the oracle when the engine reads the library. */
    private class ReadingLibrary(private val inner: SyncLibraryAccess, private val onRead: (SyncLibrarySnapshot) -> Unit) : SyncLibraryAccess by inner {
        override val supportsSecureConflictMaterialization get() = inner.supportsSecureConflictMaterialization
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
            device.offers(records)
            if (inner === memory) memory.configure { acceptAtMostPerBatch = faults.acceptAtMost }
            val submission = inner.submit(records, at)
            if (inner === memory) memory.configure { acceptAtMostPerBatch = null }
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
            if (inner === memory) {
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

    private fun brief(envelope: SyncEnvelope): String {
        val id = envelope.id.toString().takeLast(4)
        if (envelope.deleted) return "$id:deleted"
        val text = if (envelope.secure) "sealed" else contentOf(envelope)
        return "$id:$text@${envelope.hlc.wallMs % 100_000}" + if (ConflictCopies.hasUnresolvedContentConflict(envelope)) "+carrier" else ""
    }

    // Users

    private fun event(device: Device, id: UUID): Int {
        timeMs += 1 + random.int(5_000)
        val event = ++events
        device.known[id] = device.knows(id) + event
        return event
    }

    private fun remove(device: Device, id: UUID, text: String, known: Set<Int>, event: Int, what: String) {
        removals.add(Removal(device, text, id, event, known, "$what of $text on ${device.name}"))
    }

    /** What a sequential world must end with: text and name by record. */
    val expected = HashMap<UUID, Pair<String, String>>()

    fun user(device: Device) {
        val ids = device.library.liveIds.sortedWith(ConflictCopies.idOrder)
        when (random.int(12)) {
            in 0..4 -> if (ids.isEmpty()) create(device) else editBody(device, random.pick(ids))
            5 -> create(device)
            6, 7 -> if (ids.isNotEmpty()) delete(device, random.pick(ids))
            8 -> undo(device)
            9 -> if (ids.isNotEmpty()) move(device, random.pick(ids))
            else -> if (ids.isNotEmpty()) editDetails(device, random.pick(ids))
        }
    }

    private fun text(device: Device) = "${device.name.take(1)}${++texts}".also(typed::add)

    private fun create(device: Device) {
        if (records >= options.maximumRecords) return
        val id = MergeFixtures.id(++records)
        val text = text(device)
        val secure = options.secure && random.bool() && device.library.isUnlocked
        event(device, id)
        log("${device.name} creates ${id.toString().takeLast(4)}: $text${if (secure) " (secure)" else ""}")
        device.library.add(id, text, name = "Record $records", keyword = "kw$records", secure = secure)
        expected[id] = text to "Record $records"
    }

    private fun editBody(device: Device, id: UUID) {
        if (device.library.isSecure(id) && !device.library.isUnlocked) return editDetails(device, id)
        val old = device.library.body(id)
        val known = device.knows(id)
        val text = text(device)
        val event = event(device, id)
        log("${device.name} edits ${id.toString().takeLast(4)}: $old -> $text")
        remove(device, id, old, known, event, "replacement")
        device.library.edit(id, body = text)
        expected[id] = text to device.library.snippet(id).name
    }

    private fun editDetails(device: Device, id: UUID) {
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
            expected[id] = expected[id]?.copy(second = name) ?: (device.library.body(id) to name)
        } else {
            log("${device.name} pins ${id.toString().takeLast(4)}")
            device.library.edit(id, isPinned = !device.library.snippet(id).isPinned)
        }
    }

    private fun move(device: Device, id: UUID) {
        if (!options.secure || !device.library.isUnlocked) return editDetails(device, id)
        event(device, id)
        val wasSecure = device.library.isSecure(id)
        log("${device.name} ${if (wasSecure) "demotes" else "promotes"} ${id.toString().takeLast(4)}")
        if (wasSecure) device.library.demote(id) else device.library.promote(id)
    }

    private fun delete(device: Device, id: UUID) {
        val text = device.library.body(id)
        val known = device.knows(id)
        val event = event(device, id)
        val inApp = random.bool()
        log("${device.name} deletes ${id.toString().takeLast(4)}: $text")
        remove(device, id, text, known, event, "deletion")
        device.lastDeleted.add(Triple(id, device.library.delete(id), event))
        if (inApp) device.noteDeletion(id)
        expected.remove(id)
    }

    private fun undo(device: Device) {
        val (id, deleted, deletion) = device.lastDeleted.removeLastOrNull() ?: return
        if (id in device.library.liveIds) return
        event(device, id)
        device.library.restore(deleted)
        // Exactly the version that was there may go on, which knows of neither.
        removals.removeAll { it.event == deletion }
        device.cancelDeletion(id)
        log("${device.name} undoes the deletion of ${id.toString().takeLast(4)}: ${device.library.body(id)}")
        expected[id] = device.library.body(id) to device.library.snippet(id).name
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

    suspend fun play(steps: Int) {
        repeat(steps) {
            val device = random.pick(devices)
            if (options.sequential) {
                user(device)
                repeat(random.int(4)) { faultyRound(random.pick(devices)) }
                settle()
            } else {
                when (random.int(10)) {
                    in 0..4 -> user(device)
                    5 -> if (options.secure) {
                        device.library.isUnlocked = !device.library.isUnlocked
                        log("${device.name} ${if (device.library.isUnlocked) "unlocks" else "locks"} its vault")
                    }
                    else -> faultyRound(device)
                }
            }
        }
    }

    private suspend fun faultyRound(device: Device) {
        timeMs += 1 + random.int(500)
        val faults = randomFaults()
        log("${device.name} syncs, $faults".replace(", dieAt=null, dieAfter=false", "").replace(Regex(", \\w+=(false|null)"), ""))
        val state = device.round(faults)
        check(state !is SyncEngineState.Halted) { "${device.name} stopped: $state ${(state as SyncEngineState.Halted).detail.arguments}" }
        check(device.reported.unexpected.isEmpty()) { "unexpected: ${device.reported.unexpected.map { it.stackTraceToString() }}" }
        if (options.faults && random.oneIn(8)) {
            log("${device.name} restarts")
            device.kill()
        }
    }

    /** Faultless rounds until nobody has anything to send. */
    suspend fun settle(limit: Int = 40) {
        log("-- everything settles")
        for (device in devices) device.library.isUnlocked = true
        repeat(limit) {
            var isQuiet = true
            for (device in devices) {
                timeMs += 1
                val before = device.reported.reports.size
                val state = device.round()
                check(state is SyncEngineState.Idle) { "${device.name} is $state" }
                val report = device.reported.reports.drop(before).single()
                if (report.uploaded > 0 || report.merged > 0 || device.journal?.isEmpty != true) isQuiet = false
            }
            if (isQuiet) return
        }
        error("the devices never settle: ${devices.map { "${it.name} ${it.journal}" }}")
    }

    fun held(): Map<UUID, SyncEnvelope> = memory.snapshot.associate { it.id to WireCodec.open(it, sealer) }

    fun verify(expectConvergence: Boolean = true, held: Map<UUID, SyncEnvelope> = held()) {
        val live = held.filterValues { !it.deleted }
        if (expectConvergence) {
            val expected = live.mapValues { MergeFixtures.canonical(it.value) }
            for (device in devices) {
                val base = device.base!!
                val shown = device.library.project(base.envelopes).envelopes.mapValues { MergeFixtures.canonical(it.value) }
                check(shown == expected) { "${device.name} and the backend differ in ${(shown.keys + expected.keys).filter { shown[it] != expected[it] }}" }
                check(device.library.sidecar!!.envelopes.values.none { ConflictCopies.hasUnresolvedContentConflict(it) })
            }
            check(live.values.none(ConflictCopies::hasUnresolvedContentConflict)) { "a losing body is still inside its record" }
        }
        val bodies = devices[0].library.bodies()
        val removed = removals.mapTo(HashSet()) { it.text }
        val lost = typed - removed - bodies.values.toSet()
        check(lost.isEmpty()) { "lost: $lost" }

        for ((id, text) in bodies) {
            val known = devices[0].knows(id)
            for (removal in removals) {
                if (removal.text != text || removal.id != id) continue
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
}
