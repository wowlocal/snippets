package com.khm.snippets.core.sync.engine

import com.khm.snippets.core.clock.AppleTime
import com.khm.snippets.core.crypto.Base64Std
import com.khm.snippets.core.icloud.CloudKitSchema
import com.khm.snippets.core.icloud.testing.FakeCloudKit
import com.khm.snippets.core.icloud.testing.ICloudPhone
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeFixtures.hex
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.projection.InteropCases
import com.khm.snippets.core.projection.InteropCases.bytes
import com.khm.snippets.core.projection.InteropCases.envelopes
import com.khm.snippets.core.projection.InteropCases.snippets
import com.khm.snippets.core.projection.InteropCases.text
import com.khm.snippets.core.projection.InteropCases.textOrNull
import com.khm.snippets.core.projection.InteropCases.vault
import com.khm.snippets.core.projection.LibrarySnapshot
import com.khm.snippets.core.projection.SwiftDeviceTool
import com.khm.snippets.core.projection.TestVault
import com.khm.snippets.core.sync.testing.InMemoryTransport
import com.khm.snippets.core.sync.transport.SyncCursor
import com.khm.snippets.core.sync.transport.SyncFetch
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.sync.transport.SyncRejection
import com.khm.snippets.core.sync.transport.SyncSubmission
import com.khm.snippets.core.sync.transport.SyncSubmitOutcome
import com.khm.snippets.core.sync.transport.SyncSubmitResult
import com.khm.snippets.core.sync.transport.SyncTransport
import com.khm.snippets.core.sync.transport.SyncTransportEvent
import com.khm.snippets.core.sync.transport.SyncTransportFailure
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireCodec
import com.khm.snippets.core.wire.WireRecord
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.Closeable
import java.io.File
import java.util.TreeMap
import java.util.UUID
import java.util.concurrent.Executors
import kotlin.test.assertEquals

/**
 * This engine and the shipping Swift engine, over the in-memory backend and over one zone
 * of [FakeCloudKit]. Live only; `tools/swift-interop/checks/projection-interop/run.sh`
 * builds the Swift side and sets the environment.
 *
 * - **Shared library**: Kotlin and Swift devices with real files, vaults and engines share
 *   one library, with conflicts, moves into and out of the vault, locked vaults, and
 *   Kotlin processes that die in the middle of a round. Nothing a user wrote may be lost,
 *   and all must end with the same library and the same readable bodies.
 * - **Differential**: one script of edits, deletions, faults and rounds runs twice, once on
 *   devices of each kind, and after every round both must have sent, stored and remembered
 *   the same bytes.
 */
class SwiftEngineInteropTest {

    private val material = ByteArray(SyncKeyMaterial.MATERIAL_BYTE_COUNT) { 0x5A }
    private val sealer = SyncKeyMaterial.sealer(material)

    // Running

    private fun environment(name: String): String? = System.getenv("PROJECTION_INTEROP_$name")

    private fun work(): File {
        val directory = environment("DIR")
        assumeTrue("set PROJECTION_INTEROP_TOOL and PROJECTION_INTEROP_DIR", directory != null && environment("TOOL") != null)
        return File(directory!!, "engine").apply { mkdirs() }
    }

    private class Case(val tool: SwiftDeviceTool, val folder: File, val random: MergeRandom, val log: MutableList<String>, val events: MutableList<String>)

    /** Runs [count] cases on several tools, and writes what happened in them to `engine-[name]-report.txt`. */
    private fun live(name: String, count: Int, required: List<String>, case: (Int, Case) -> Unit) {
        val work = work()
        val seed = environment("SEED")?.toLong() ?: 0x0E1_61E5
        val only = environment("CASE")?.toInt()
        val tally = TreeMap<String, Int>()
        val pool = Executors.newFixedThreadPool(TOOLS)
        val failures = try {
            (0 until TOOLS).map { part ->
                pool.submit<List<String>> {
                    val folder = File(work, "$name-$part").apply { mkdirs() }
                    SwiftDeviceTool(File(environment("TOOL")!!), folder).use { tool ->
                        (part until count step TOOLS).filter { only == null || it == only }.mapNotNull { index ->
                            val log = ArrayList<String>()
                            val events = ArrayList<String>()
                            val failure = try {
                                case(index, Case(tool, File(folder, "case-$index"), MergeRandom(seed + index * 7919L), log, events))
                                null
                            } catch (failure: Throwable) {
                                "$name $index: $failure\n${log.joinToString("\n")}"
                            }
                            synchronized(tally) { events.forEach { tally.merge(it, 1, Int::plus) } }
                            failure
                        }
                    }
                }
            }.flatMap { it.get() }
        } finally {
            pool.shutdown()
        }
        File(work.parentFile, "engine-$name-report.txt").writeText(
            "engine, $name\n" + tally.entries.joinToString("\n") { "${it.value.toString().padStart(6)}  ${it.key}" } +
                "\n$count cases, ${failures.size} failures\n" + failures.joinToString("\n\n"),
        )
        assertEquals(0, failures.size, failures.take(2).joinToString("\n\n") { it.take(6_000) })
        if (only == null && count >= 300) assertEquals(emptyList(), required.filterNot(tally::containsKey), "never happened")
    }

    private fun count(name: String, default: Int) = environment(name)?.toInt() ?: default

    private fun useKey(tool: SwiftDeviceTool) =
        tool.call("backend", "key" to material.copyOf(32), "salt" to material.copyOfRange(32, 64))

    // The shared library

    /** Where all devices of a library meet. */
    private abstract class Meeting : Closeable {
        /** A Kotlin device's way there; a new one for every launch. */
        abstract fun connect(device: String): SyncTransport

        /** What a Swift device needs to get there. */
        open val swift: List<Pair<String, Any?>> get() = emptyList()

        /** How many records were sent so far, by everybody. */
        abstract val submitted: Int
        override fun close() = Unit
    }

    /** The backend inside the Swift tool. */
    private class ToolMeeting(private val tool: SwiftDeviceTool) : Meeting() {
        override fun connect(device: String): SyncTransport = ToolTransport(tool)
        override val submitted: Int get() = tool.call("fetch").text("submitted").toInt()
    }

    private class ICloudMeeting(private val folder: File, pageLimit: Int) : Meeting() {
        private val fake = FakeCloudKit().also {
            it.pageLimit = pageLimit
            it.createZone(CloudKitSchema.LIBRARY_ZONE)
        }
        private val phones = HashMap<String, ICloudPhone>()
        private val sealer = SyncKeyMaterial.sealer(ByteArray(SyncKeyMaterial.MATERIAL_BYTE_COUNT) { 0x5A })
        override fun connect(device: String): SyncTransport =
            phones.getOrPut(device) { ICloudPhone(fake, File(folder, device)) }.transport(sealer)
        override val swift get() = listOf("iCloudOrigin" to fake.origin, "iCloudUser" to FakeCloudKit.DEVICE_USER)
        override val submitted: Int
            get() = saves().size

        private fun saves(): List<JsonObject> = fake.calls.filter { it.path.endsWith("records/modify") }
            .flatMap { it.body!!.getValue("operations").jsonArray }.map { it.jsonObject.getValue("record").jsonObject }

        /** Every record that was sent, in order. */
        fun sent(): List<String> = saves().map { record ->
            fun field(name: String) = record.getValue("fields").jsonObject.getValue(name).jsonObject.text("value")
            val sealed = WireRecord(
                UUID.fromString(record.text("recordName")), field("rev"), field("deleted") == "1", Base64Std.decodeCanonical(field("blob"))!!, null,
            )
            hex(WireCodec.open(sealed, sealer).canonicalBytes()) + if ("recordChangeTag" in record) "" else "@new"
        }

        override fun close() {
            phones.values.forEach { it.close() }
            fake.close()
        }
    }

    /** The tool's in-memory backend as a transport of this side. */
    private class ToolTransport(private val tool: SwiftDeviceTool) : SyncTransport {
        override val identifier = "memory"
        override val supportsPush = true
        override val pollInterval = 30.0
        override val events: Flow<SyncTransportEvent> = emptyFlow()

        private fun record(json: JsonObject) = WireRecord(
            UUID.fromString(json.text("id")), json.text("rev"), json.flag("deleted"), json.bytes("blob"),
            SyncRecordVersion(json.bytes("version")),
        )

        override suspend fun fetchChanges(since: SyncCursor?): SyncFetch {
            val page = tool.call("transportFetch", "cursor" to since?.rawValue)
            return SyncFetch(
                page.getValue("records").jsonArray.map { record(it.jsonObject) }, page.textOrNull("cursor")?.let(::SyncCursor),
                hasMore = page.flag("hasMore"), isFullResync = page.flag("isFullResync"), replacesPriorPages = page.flag("replacesPriorPages"),
            )
        }

        override suspend fun submit(records: List<WireRecord>, at: SyncCursor?): SyncSubmission {
            val answer = tool.call(
                "transportSubmit",
                "records" to records.map {
                    InteropCases.obj("id" to it.id, "rev" to it.rev, "deleted" to it.deleted, "blob" to it.blob, "version" to it.recordVersion?.data)
                },
            )
            return SyncSubmission(
                answer.getValue("results").jsonArray.map { it.jsonObject }.map { result ->
                    val outcome = when {
                        "version" in result -> SyncSubmitOutcome.Accepted(result.text("rev"), SyncRecordVersion(result.bytes("version")))
                        "conflict" in result ->
                            SyncSubmitOutcome.Rejected(SyncRejection.Conflict((result["conflict"] as? JsonObject)?.let(::record)))
                        else -> SyncSubmitOutcome.Rejected(SyncRejection.Permanent("refused"))
                    }
                    SyncSubmitResult(UUID.fromString(result.text("id")), outcome)
                },
                at,
            )
        }
    }

    /** One device that shares the library, and what its user can do. */
    private interface Member {
        val name: String
        val side: String
        var isUnlocked: Boolean
        suspend fun sync(): String
        suspend fun restart()

        /** What the user sees. The bodies of secure records only while the vault is open. */
        fun bodies(): Map<UUID, String>
        fun secureIds(): Set<UUID>
        suspend fun add(name: String, keyword: String, body: String, secure: Boolean): UUID
        suspend fun edit(kind: String, id: UUID, text: String = "")
        fun envelopes(): List<String>
    }

    private inner class SwiftMember(override val name: String, private val tool: SwiftDeviceTool, meeting: Meeting) : Member {
        override val side = "swift"
        private val device = "device" to name

        init {
            tool.call(
                "open", device, "deviceID" to name, "library" to InteropCases.library(emptyList()),
                "vault" to VaultFile.encode(TestVault.SHARED.document()), "key" to TestVault.SHARED.libraryKey, *meeting.swift.toTypedArray(),
            )
            tool.call("unlock", device)
        }

        override var isUnlocked = true
            set(value) {
                if (value != field) tool.call(if (value) "unlock" else "lock", device)
                field = value
            }

        override suspend fun sync(): String =
            tool.call("sync", device).let { it.text("state") + it.textOrNull("detail")?.let { detail -> " ($detail)" }.orEmpty() }
        override suspend fun restart() {
            tool.call("restart", device)
        }

        override fun bodies(): Map<UUID, String> {
            val files = tool.call("read", device)
            return files.snippets().associate { it.id to it.content } + if (!isUnlocked) emptyMap() else files.vault()!!.records.associate {
                it.id to String(tool.call("reveal", device, "id" to it.id).bytes("text"))
            }
        }

        override fun secureIds(): Set<UUID> = tool.call("read", device).vault()!!.records.mapTo(HashSet()) { it.id }

        override suspend fun add(name: String, keyword: String, body: String, secure: Boolean): UUID = UUID.fromString(
            tool.call(
                "edit", device, "kind" to if (secure) "addSecure" else "add",
                "name" to name.toByteArray(), "keyword" to keyword.toByteArray(), "text" to body.toByteArray(),
            ).text("id"),
        )

        override suspend fun edit(kind: String, id: UUID, text: String) {
            tool.call("edit", device, "kind" to kind, "id" to id, "text" to text.toByteArray())
        }

        override fun envelopes(): List<String> =
            tool.call("snapshot", device, "agreed" to emptyList<SyncEnvelope>()).envelopes("envelopes").map(MergeFixtures::canonical)
    }

    /** A known defect of the shipping engine ends the case. */
    private class SwiftGivesUp(val what: String) : Exception()

    /** What goes wrong in one round of a Kotlin device. */
    private class RoundFaults(val dieAt: Int? = null, val dieAfter: Boolean = false, val loseReply: Boolean = false, val offline: Boolean = false) {
        override fun toString() = "dieAt=$dieAt after=$dieAfter loseReply=$loseReply offline=$offline"
    }

    private inner class KotlinMember(
        override val name: String,
        private val meeting: Meeting,
        dispatcher: CoroutineDispatcher,
        private val nextId: () -> UUID,
        private val note: (String) -> Unit,
    ) : Member {
        override val side = "kotlin"
        private val vault = TestVault.SHARED
        private val device: SimpleFileDevice = TestDevice(name, connected(TestDisk()), sealer, dispatcher) { disk, _ ->
            FileLibrary(disk, name, vault, AppleTime::now) { known() }
        }
        val library get() = device.library
        private var engine: SyncEngine? = null
        private var faults = RoundFaults()

        /** How many batches this device has sent. */
        var batchesSent = 0
            private set

        private fun known() = if (device.hasBase) device.journal.projectionKnowledge(device.base).envelopes else emptyMap()

        private fun connected(disk: TestDisk) = HookedTransport(meeting.connect(name)).apply {
            fun reach() {
                if (faults.offline) throw SyncTransportFailure.Unreachable("offline")
            }
            beforeSubmit = { records, _ ->
                reach()
                batchesSent += 1
                note("  $name submits ${records.joinToString(transform = ::shown)}")
                for (record in records) assertSwiftTakes(WireCodec.open(record, sealer))
                disk.step("submit") {}
            }
            afterSubmit = { reply ->
                disk.step("submitted") {}
                if (faults.loseReply) throw SyncTransportFailure.Unreachable("the reply was lost")
                reply
            }
            beforeFetch = {
                reach()
                disk.step("fetch") {}
            }
            afterFetch = { page -> page.also { note("  $name fetches ${it.records.joinToString(transform = ::shown)}") } }
        }

        private fun shown(record: WireRecord): String {
            val envelope = WireCodec.open(record, sealer)
            val id = envelope.id.toString().takeLast(4)
            val fields = envelope.fields ?: return "$id:deleted@${envelope.hlc}"
            val text = contentOf(envelope)!!
            val body = if (envelope.secure) "(${vault.reveal(vault.record(envelope.id, "").copy(sealed = text))})" else text
            val carriers = envelope.x.keys.count(ConflictCopies::isContentConflictExtension)
            return "$id:$body/${fields.name}@${envelope.hlc}" + if (carriers == 0) "" else "+$carriers"
        }

        override var isUnlocked: Boolean by library::isUnlocked

        /** @return the state, or `died`. */
        suspend fun sync(faults: RoundFaults): String {
            this.faults = faults
            return try {
                device.clock.time = AppleTime.now()
                val running = engine ?: device.engine(SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS, connected(device.disk)).also { engine = it }
                faults.dieAt?.let { device.disk.dieAt(it, faults.dieAfter) }
                kind(running.sync(bypassingBackoff = true))
            } catch (_: ProcessDeath) {
                launchAgain()
                "died"
            } finally {
                device.disk.revive()
                this.faults = RoundFaults()
                assertEquals(emptyList(), device.events.unexpected)
            }
        }

        private fun launchAgain() {
            engine = null
            device.owners = com.khm.snippets.core.state.RecoveryClaimOwners(UUID.randomUUID())
        }

        override suspend fun sync(): String = sync(RoundFaults())
        override suspend fun restart() = launchAgain()

        override fun bodies() = library.liveIds.filter { isUnlocked || !library.isSecure(it) }.associateWith(library::body)
        override fun secureIds() = library.liveIds.filterTo(HashSet(), library::isSecure)

        override suspend fun add(name: String, keyword: String, body: String, secure: Boolean): UUID =
            nextId().also { library.add(it, body, name, keyword, secure = secure) }

        override suspend fun edit(kind: String, id: UUID, text: String) {
            when (kind) {
                "content" -> library.edit(id, body = text)
                "name" -> library.edit(id, name = text)
                "toggle" -> library.edit(id, isPinned = !library.snippet(id).isPinned)
                "promote" -> library.promote(id)
                "demote" -> library.demote(id)
                "delete" -> {
                    library.delete(id)
                    engine?.noteUserDeletions(setOf(id))
                }
            }
        }

        override fun envelopes(): List<String> =
            InteropCases.sorted(library.project(emptyMap()).envelopes.values).map(MergeFixtures::canonical)

        fun assertSettled() = assertEquals(true, device.journal.isEmpty, "$name still has ${device.journal}")
    }

    private inner class SharedLife(private val case: Case, private val meeting: Meeting, dispatcher: CoroutineDispatcher) {
        private val random = case.random
        private var written = 0
        private var ids = 0
        private val members: List<Member> = List(1 + random.int(2)) {
            KotlinMember(
                "aaaaaaa${it + 1}", meeting, dispatcher, { UUID.fromString("00000000-0000-4000-8000-%012x".format(++ids)) }, ::note,
            )
        } + List(1 + random.int(2)) { SwiftMember("bbbbbbb${it + 1}", case.tool, meeting) }

        /** Bodies that were written, and which of them somebody who saw them replaced or deleted since. */
        private val bodies = HashSet<String>()
        private val removed = HashSet<String>()

        private fun note(line: String) {
            case.log += line
        }

        private fun text(prefix: String) = "$prefix ${++written} ${random.pick(listOf("", "Пароль ☕", "👨‍👩‍👧‍👦", "line\nbreak", "é"))}"

        suspend fun live() = try {
            play()
        } catch (known: SwiftGivesUp) {
            // The others have not converged, and still nothing may be gone.
            val everywhere = members.flatMapTo(HashSet()) { it.isUnlocked = true; it.bodies().values }
            val lost = bodies - removed - everywhere
            check(lost.isEmpty()) { "lost: $lost" }
            case.events += known.what
        }

        private suspend fun play() {
            repeat(1 + random.int(3)) { add(random.pick(members)) }
            settle()
            repeat(3 + random.int(4)) {
                val locked = random.pick(members).takeIf { random.oneIn(4) }
                locked?.isUnlocked = false
                locked?.let {
                    note("${it.name} is locked")
                    case.events += "${it.side} locked"
                }
                val expected = step()
                if (locked != null) {
                    settle(compare = false)
                    locked.isUnlocked = true
                }
                settle(expected = expected.takeIf { locked == null })
            }
        }

        private suspend fun add(member: Member) {
            val secure = random.bool() && member.isUnlocked
            val body = text("new")
            val id = member.add(random.pick(listOf("Router", "Café", "", "👨‍👩‍👧 family")), "kw-${++written}", body, secure)
            bodies += body
            note("${member.name} adds $id${if (secure) " secure" else ""}: $body")
            case.events += "${member.side} adds ${if (secure) "secure" else "ordinary"}"
        }

        /** @return what a single edit must leave everybody with; `null` after several. */
        private suspend fun step(): Map<UUID, String>? {
            val shared = members[0].bodies().keys + members[0].secureIds()
            val count = if (random.bool()) 1 else 2 + random.int(2)
            val target = shared.sorted().let { if (it.isEmpty()) null else random.pick(it) }
            var last = members[0]
            repeat(count) {
                last = if (count == 1) random.pick(members) else members[(it + random.int(members.size)) % members.size]
                // Mostly the same record, so that the edits meet.
                if (target == null || random.oneIn(6)) add(last) else edit(last, target)
                if (count > 1 && random.oneIn(4)) sync(last)
            }
            if (count > 1) case.events += "concurrent edits"
            val expected = last.takeIf { count == 1 && it.isUnlocked }?.bodies()
            if (random.oneIn(3)) random.pick(members).let {
                note("${it.name} restarts")
                it.restart()
            }
            repeat(random.int(3)) { faultyRound(random.pick(members.filterIsInstance<KotlinMember>())) }
            return expected
        }

        private suspend fun faultyRound(member: KotlinMember) {
            val faults = when (random.int(6)) {
                0 -> RoundFaults(offline = true)
                1 -> RoundFaults(loseReply = true)
                else -> RoundFaults(dieAt = 1 + random.int(25), dieAfter = random.bool())
            }
            val state = member.sync(faults)
            note("${member.name} syncs with $faults: $state")
            case.events += if (state == "died") "kotlin died" else if (faults.offline) "kotlin offline" else if (faults.loseReply) "kotlin lost a reply" else "kotlin round"
        }

        private suspend fun sync(member: Member): String = member.sync().also { note("${member.name} syncs: $it") }

        private suspend fun edit(member: Member, id: UUID) {
            val secure = id in member.secureIds()
            val seen = member.bodies()
            if (!secure && id !in seen) return add(member)
            val isReadable = id in seen
            val kind = when (random.int(10)) {
                0 -> "name"
                1 -> "toggle"
                2, 3 -> if (isReadable) "delete" else "toggle"
                4, 5 -> if (!member.isUnlocked) "name" else if (secure) "demote" else "promote"
                else -> if (isReadable) "content" else "name"
            }
            val text = if (kind == "content") text("edit") else if (kind == "name") text("name") else ""
            if (kind == "content" || kind == "delete") removed += seen.getValue(id)
            if (kind == "content") bodies += text
            member.edit(kind, id, text)
            note("${member.name} $kind $id $text${seen[id]?.let { " (was $it)" }.orEmpty()}")
            case.events += "${member.side} ${if (secure) "secure" else "ordinary"} $kind"
        }

        private suspend fun settle(compare: Boolean = true, expected: Map<UUID, String>? = null) {
            var quiet = 0
            val kotlin = members.filterIsInstance<KotlinMember>()
            var sentHere = 0
            repeat(40) {
                if (it == 25) sentHere = kotlin.sumOf(KotlinMember::batchesSent)
                val before = meeting.submitted
                for (member in members) {
                    val state = sync(member)
                    if (SWIFT_REFUSES_ITSELF in state) throw SwiftGivesUp("ended where Swift stops at its own evidence of a conflict copy")
                    if (SWIFT_MISTAKES_A_COPY in state) throw SwiftGivesUp("ended where Swift takes an owed copy for a malformed conflict")
                    check(state == "idle" || !compare && state == "waitingForVault") { "${member.name} is $state" }
                }
                // While a vault is locked, its device goes on offering what it cannot merge yet.
                quiet = if (meeting.submitted == before || !compare && it >= 6) quiet + 1 else 0
                if (quiet == 2) return if (compare) compare(expected) else Unit
            }
            // Known, and the reason for `refreshed` in `ConflictOrdering.kt`: two Swift devices can go
            // on replacing each other's version of a conflict copy for ever, while all others watch.
            if (compare && members.size - kotlin.size > 1 && kotlin.sumOf(KotlinMember::batchesSent) == sentHere) throw SwiftGivesUp(SWIFT_NEVER_SETTLES)
            error("the devices never settle")
        }

        private fun compare(expected: Map<UUID, String>?) {
            val library = members[0].envelopes()
            val texts = members[0].bodies()
            for (member in members.drop(1)) {
                assertEquals(library, member.envelopes(), "${members[0].name} and ${member.name} differ")
                assertEquals(texts, member.bodies(), "${members[0].name} and ${member.name} read different bodies")
            }
            members.filterIsInstance<KotlinMember>().forEach(KotlinMember::assertSettled)
            val lost = bodies - removed - texts.values.toSet()
            check(lost.isEmpty()) { "lost: $lost" }
            if (expected != null) assertEquals(expected, texts, "after a single edit")
            // A body that came back in a conflict is somebody's again.
            removed -= texts.values.toSet()
            bodies.retainAll(texts.values.toSet())
            if (library.any { ConflictCopies.PLAIN_CONFLICT_COPY_EXTENSION_KEY in it }) case.events += "a conflict copy"
            case.events += "settled with ${members.size} devices"
            note("-- settled: $texts")
        }
    }

    private val happens: List<String> = listOf("kotlin", "swift").flatMap { side ->
        listOf(
            "adds secure", "adds ordinary", "secure content", "secure name", "secure toggle", "secure delete", "secure demote",
            "ordinary promote", "ordinary content", "ordinary delete", "locked",
        ).map { "$side $it" }
    } + listOf("concurrent edits", "kotlin died", "kotlin lost a reply", "kotlin offline", "a conflict copy", "settled with 4 devices")

    private fun live(case: Case, meeting: (File) -> Meeting) = engineTest(seconds = 300) {
        useKey(case.tool)
        meeting(case.folder).use { SharedLife(case, it, dispatcher).live() }
    }

    @Test fun liveSharedLibrary() =
        live("library", count("LIBRARIES", 300), happens) { _, case -> live(case) { ToolMeeting(case.tool) } }

    @Test fun liveSharedLibraryThroughICloud() =
        live("icloud-library", count("LIBRARIES", 300), happens) { index, case -> live(case) { ICloudMeeting(it, pageLimit = 1 + index % 5) } }

    // The same script on both

    /** Everything one engine left behind after a round. */
    private data class Traces(
        val state: String,
        val library: List<String>,
        val base: List<String>,
        val cursor: String?,
        val desired: List<String>,
        val edges: List<String>,
        val pending: List<String>,
    ) {
        fun named(): Map<String, Any?> = mapOf(
            "state" to state, "library" to library.map(::brief), "base" to base.map(::brief), "cursor" to cursor,
            "desired" to desired.map(::brief), "edges" to edges, "pending" to pending.map(::brief),
        )
    }

    /** What the backend holds in the order of its feed, and every batch it was sent. */
    private data class Backend(val held: List<String>, val sent: List<List<String>>)

    private data class Faults(
        val offline: Boolean = false,
        val acceptAtMost: Int? = null,
        val duplicatePages: Boolean = false,
        val invalidateCursor: Boolean = false,
        val refuse: List<UUID> = emptyList(),
    )

    private class Round(val traces: Traces, val backend: Backend)

    private interface World : Closeable {
        fun put(device: String, envelope: SyncEnvelope)
        suspend fun remove(device: String, id: UUID, noted: Boolean)
        fun restart(device: String)
        suspend fun sync(device: String, now: Double, faults: Faults): Round
    }

    private fun line(envelope: SyncEnvelope, version: String) = hex(envelope.canonicalBytes()) + "@" + version

    private fun line(record: WireRecord) =
        line(WireCodec.open(record, sealer), record.recordVersion?.let { String(it.data, Charsets.UTF_8) } ?: "new")

    private inner class KotlinWorld(
        private val dispatcher: CoroutineDispatcher,
        /** `null`: every device has a way of its own, from [connect]. */
        private val memory: InMemoryTransport?,
        private val connect: (String) -> SyncTransport,
    ) : World {
        private val devices = HashMap<String, TestDevice<ValueLibrary>>()
        private val engines = HashMap<String, SyncEngine>()

        fun library(device: String): Map<UUID, SyncEnvelope> = device(device).library.envelopes

        private fun device(name: String) =
            devices.getOrPut(name) { TestDevice(name, memory ?: connect(name), sealer, dispatcher) { disk, _ -> ValueLibrary(disk) } }

        override fun put(device: String, envelope: SyncEnvelope) {
            device(device).library.put(envelope)
            engines[device]?.cancelUserDeletions(setOf(envelope.id))
        }

        override suspend fun remove(device: String, id: UUID, noted: Boolean) {
            device(device).library.remove(id)
            if (noted) engine(device).noteUserDeletions(setOf(id))
        }

        override fun restart(device: String) {
            engines.remove(device)
        }

        private suspend fun engine(name: String): SyncEngine = engines.getOrPut(name) {
            val device = device(name)
            device.owners = com.khm.snippets.core.state.RecoveryClaimOwners(UUID.randomUUID())
            if (memory == null) device.engine(followUps(name), connect(name)) else device.engine(followUps(name))
        }

        override suspend fun sync(device: String, now: Double, faults: Faults): Round {
            memory?.configure {
                unreachable = faults.offline
                acceptAtMostPerBatch = faults.acceptAtMost
                deliverPagesTimes = if (faults.duplicatePages) 2 else 1
                invalidateCursorOnNextFetch = faults.invalidateCursor
                rejectRecords = faults.refuse.associateWithTo(LinkedHashMap()) { SyncRejection.Permanent("refused") }
            }
            val here = device(device)
            here.clock.time = now
            val state = kind(engine(device).sync(bypassingBackoff = true))
            assertEquals(emptyList(), here.events.unexpected)
            val base = here.base
            val journal = here.journal
            fun lines(envelopes: Collection<SyncEnvelope>) = InteropCases.sorted(envelopes).map { hex(it.canonicalBytes()) }
            return Round(
                Traces(
                    state, lines(here.library.envelopes.values),
                    InteropCases.sorted(base.envelopes.values).map {
                        line(it, base.recordVersion(it.id)?.let { version -> String(version.data, Charsets.UTF_8) } ?: "none")
                    },
                    base.cursor?.rawValue, lines(journal.entries.values.map { it.desired }),
                    journal.conflictDependencies.keys.sortedWith(ConflictCopies.idOrder).map(UUID::toString), lines(journal.pending(base)),
                ),
                memory?.let { Backend(it.snapshot.map(::line), it.submittedBatches.map { batch -> batch.map(::line) }) } ?: Backend(emptyList(), emptyList()),
            )
        }

        override fun close() = Unit
    }

    private inner class SwiftWorld(private val tool: SwiftDeviceTool, pageSize: Int, vararg where: Pair<String, Any?>) : World {
        init {
            useKey(tool)
            tool.call("world", "pageSize" to JsonPrimitive(pageSize), *where)
        }

        override fun put(device: String, envelope: SyncEnvelope) {
            tool.call("enginePut", "device" to device, "envelope" to envelope)
        }

        override suspend fun remove(device: String, id: UUID, noted: Boolean) {
            tool.call("engineRemove", "device" to device, "id" to id, "noted" to noted)
        }

        override fun restart(device: String) {
            tool.call("engineRestart", "device" to device)
        }

        override suspend fun sync(device: String, now: Double, faults: Faults): Round {
            tool.call(
                "engineFaults", "offline" to faults.offline, "acceptAtMost" to faults.acceptAtMost?.let { JsonPrimitive(it) },
                "duplicatePages" to faults.duplicatePages, "invalidateCursor" to faults.invalidateCursor, "refuse" to faults.refuse,
            )
            val dump = tool.call("engineSync", "device" to device, "now" to JsonPrimitive(now), "followUps" to JsonPrimitive(followUps(device)))
            fun list(key: String) = dump[key]?.jsonArray?.map { it.jsonPrimitive.content }.orEmpty()
            val backend = tool.call("engineBackend")
            return Round(
                Traces(dump.text("state"), list("library"), list("base"), dump.textOrNull("cursor"), list("desired"), list("edges"), list("pending")),
                Backend(
                    backend.getValue("held").jsonArray.map { it.jsonPrimitive.content },
                    backend.getValue("sent").jsonArray.map { batch -> batch.jsonArray.map { it.jsonPrimitive.content } },
                ),
            )
        }

        override fun close() = Unit
    }

    /** Edits, deletions and rounds of two or three devices, played on [ours] and [theirs] at the same time. */
    private suspend fun play(case: Case, ours: KotlinWorld, theirs: World, faulty: Boolean, invalidates: Boolean, sent: (World, Round) -> List<String>, compare: (World, Round) -> Map<String, Any?>) {
        val random = case.random
        val names = List(2 + random.int(2)) { "aaaaaaa${it + 1}" }
        val worlds = listOf(ours, theirs)
        var ms = 1_790_000_000_000
        var written = 0
        /** @return whether the script goes on. */
        suspend fun round(device: String, faults: Faults): Boolean {
            ms += 1 + random.int(5_000)
            val results = worlds.map { it.sync(device, AppleTime.fromUnixMillis(ms), faults) }.toMutableList()
            if (faults.acceptAtMost != null && saysWhatWasPutOff(results[0].traces, results[1].traces)) {
                case.events += SWIFT_SAYS_SYNCED
                results[1] = Round(results[1].traces.copy(state = results[0].traces.state), results[1].backend)
            }
            case.log += "$device syncs, $faults: ${results[0].traces.state}"
            case.events += "${results[0].traces.state}${if (faults == Faults()) "" else " with a fault"}"
            if (results[0].traces.edges.isNotEmpty()) case.events += "an open conflict"
            val (mine, swift) = worlds.zip(results, compare)
            if (mine != swift) {
                val (ourSends, theirSends) = worlds.zip(results, sent)
                if (ordersAKnownPairAgain(results[0].traces, results[1].traces, ourSends, theirSends, isPartial = faults.acceptAtMost != null)) {
                    case.events += SWIFT_RESENDS
                    return false
                }
            }
            if (mine != swift && mine.keys.all { it == "pending" || mine[it] == swift[it] } && bringsBackADeletion(results[0].traces, results[1].traces)) {
                case.events += SWIFT_BRINGS_BACK
                return false
            }
            if (mine != swift) error("they differ:" + mine.keys.filter { mine[it] != swift[it] }.joinToString("") { difference(it, mine[it], swift[it]) })
            return true
        }
        repeat(8 + random.int(25)) {
            val device = random.pick(names)
            val library = ours.library(device)
            ms += 1 + random.int(5_000)
            when (random.int(10)) {
                0, 1, 2, 3 -> {
                    val old = if (library.isEmpty() || random.oneIn(4)) null else random.pick(InteropCases.sorted(library.values))
                    val id = old?.id ?: UUID.fromString("00000000-0000-4000-8000-%012x".format(1 + written))
                    val new = MergeFixtures.plainEnvelope(
                        id, ms, device, if (old == null || random.int(3) > 0) "body ${++written}" else contentOf(old)!!,
                        name = if (old == null || random.oneIn(3)) "name ${++written}" else old.fields!!.name,
                        updatedAt = AppleTime.fromUnixMillis(ms), x = old?.x.orEmpty(),
                    )
                    case.log += "$device ${if (old == null) "creates" else "edits"} $id: ${contentOf(new)}, ${new.fields!!.name}"
                    worlds.forEach { it.put(device, new) }
                }
                4 -> if (library.isNotEmpty()) {
                    val id = random.pick(library.keys.sorted())
                    val noted = random.bool()
                    case.log += "$device deletes $id${if (noted) ", noted" else ""}"
                    worlds.forEach { it.remove(device, id, noted) }
                    case.events += "a deletion"
                }
                5 -> {
                    case.log += "$device restarts"
                    worlds.forEach { it.restart(device) }
                }
                else -> if (!round(
                    device,
                    if (!faulty || random.bool()) Faults() else when (random.int(5)) {
                        0 -> Faults(offline = true)
                        1 -> Faults(acceptAtMost = random.int(2))
                        2 -> Faults(duplicatePages = true)
                        3 -> Faults(invalidateCursor = invalidates)
                        else -> Faults(refuse = library.keys.sorted().take(1))
                    },
                )) return
            }
        }
        case.log += "-- everything settles"
        repeat(5) { for (device in names) if (!round(device, Faults())) return }
        val libraries = names.map(ours::library)
        if (libraries.any { library -> library.keys.any { it.toString()[14] == '5' } }) case.events += "a conflict copy"
        case.events += "scripts to the end"
    }

    /**
     * A known difference (`SyncEngine.end`): the backend put off a part of the batch. Swift says
     * "synced" all the same; this side says that it is not, and tries again. Nothing else differs.
     */
    private fun saysWhatWasPutOff(ours: Traces, theirs: Traces): Boolean =
        ours.state == "offline" && theirs.state == "idle" && ours.pending.isNotEmpty()

    /**
     * Another one (`refreshed` and `reconcileEdges` in `ConflictOrdering.kt`): the backend
     * already has a live version of a conflict copy. Swift publishes the pair in order once more,
     * the first version of the copy included; this side sends what has changed. Only what was
     * sent of such a pair may differ, and with it a clock; never what a library shows.
     */
    private fun ordersAKnownPairAgain(
        ours: Traces,
        theirs: Traces,
        ourSends: List<String>,
        theirSends: List<String>,
        /** The backend took only the first few of a batch, so the order in it decided about other records as well. */
        isPartial: Boolean,
    ): Boolean {
        fun envelope(line: String) = SyncEnvelope.parse(MergeFixtures.unhex(line.substringBefore('@')))
        fun shown(library: List<String>) = library.map(::envelope).map { Triple(it.id, contentOf(it), it.fields!!.name) }
        if (shown(ours.library) != shown(theirs.library) || ours.state != theirs.state) return false
        val pairs = (ours.base + ours.library + ours.desired).map(::envelope).filter { !it.deleted && ConflictCopies.hasValidConflictCopyIdentity(it) }
            .flatMapTo(HashSet()) { listOf(it.id, ConflictCopies.conflictCopyProvenance(it)!!.sourceId) }
        fun others(lines: List<String>) = lines.map { it.substringBefore('@') }.filter { envelope(it).id !in pairs }
        fun otherEdges(traces: Traces) = traces.edges.filter { UUID.fromString(it) !in pairs }
        if (isPartial) return ours.edges != theirs.edges && pairs.containsAll((ours.edges + theirs.edges).map(UUID::fromString))
        return pairs.isNotEmpty() && others(ourSends) == others(theirSends) && others(ours.pending) == others(theirs.pending) &&
            others(ours.base) == others(theirs.base) && others(ours.desired) == others(theirs.desired) && otherEdges(ours) == otherEdges(theirs)
    }

    /**
     * A third (`sourceRelease` in `JournalIntent.kt`): the source of an open
     * conflict was deleted elsewhere before its release. Swift publishes the frozen live
     * version over that deletion; this side confirms the deletion.
     */
    private fun bringsBackADeletion(ours: Traces, theirs: Traces): Boolean {
        val deleted = ours.base.map { it.substringBefore('@') }.toSet()
        val different = (ours.pending - theirs.pending.toSet()).map { it to SyncEnvelope.parse(MergeFixtures.unhex(it)) }
        val missing = (theirs.pending - ours.pending.toSet()).map { SyncEnvelope.parse(MergeFixtures.unhex(it)) }
        return different.isNotEmpty() && different.all { (line, envelope) -> envelope.deleted && line in deleted && envelope.id.toString() in ours.edges } &&
            missing.map { it.id } == different.map { it.second.id } && missing.none { it.deleted }
    }

    @Test fun liveDifferential() = live(
        "differential", count("SCRIPTS", 400),
        listOf("idle", "offline with a fault", SWIFT_SAYS_SYNCED, "needsAttention with a fault", "an open conflict", "a conflict copy", "a deletion"),
    ) { index, case ->
        engineTest(seconds = 120) {
            // The fakes mark only the first page of a snapshot as one, and an engine stops at that; so no paged ones here.
            val pageSize = listOf(2, 5, 100)[index % 3]
            val memory = InMemoryTransport(pageSize = pageSize)
            play(
                case, KotlinWorld(dispatcher, memory) { memory }, SwiftWorld(case.tool, pageSize), faulty = true,
                invalidates = pageSize == 100, sent = { _, round -> round.backend.sent.flatten() },
            ) { _, round ->
                round.traces.named() + mapOf("held" to round.backend.held.map(::brief), "sent" to round.backend.sent.map { it.map(::brief) })
            }
        }
    }

    /** Each kind of device on an iCloud account of its own. Change tags and tokens differ, so versions and cursors are left out. */
    @Test fun liveDifferentialThroughICloud() = live(
        "icloud-differential", count("SCRIPTS", 400), listOf("idle", "a conflict copy", "a deletion"),
    ) { index, case ->
        engineTest(seconds = 120) {
            val limit = 1 + index % 5
            ICloudMeeting(File(case.folder, "kotlin"), limit).use { ours ->
                ICloudMeeting(File(case.folder, "swift"), limit).use { theirs ->
                    play(
                        case, KotlinWorld(dispatcher, null, ours::connect), SwiftWorld(case.tool, limit, *theirs.swift.toTypedArray()),
                        faulty = false, invalidates = false, sent = { world, _ -> (if (world is KotlinWorld) ours else theirs).sent() },
                    ) { world, round ->
                        round.traces.copy(cursor = null, base = round.traces.base.map { it.substringBefore('@') }).named() +
                            ("sent" to (if (world is KotlinWorld) ours else theirs).sent().map(::brief))
                    }
                }
            }
        }
    }

    private companion object {
        const val TOOLS = 4

        fun JsonObject.flag(key: String): Boolean = getValue(key).jsonPrimitive.boolean

        /** Two lists without what they have in common at the start. */
        fun difference(name: String, ours: Any?, theirs: Any?): String {
            val same = if (ours is List<*> && theirs is List<*>) ours.zip(theirs).takeWhile { it.first == it.second }.size else 0
            fun rest(value: Any?) = if (value is List<*>) value.drop(same) else value
            return "\n$name, after $same alike\n  kotlin ${rest(ours)}\n  swift  ${rest(theirs)}"
        }

        /** A line in words, with a hash of all its bytes. */
        fun brief(line: String): String {
            val envelope = SyncEnvelope.parse(MergeFixtures.unhex(line.substringBefore('@')))
            val what = envelope.fields?.let { "${contentOf(envelope)}/${it.name}/updated ${it.updatedAt}" } ?: "deleted"
            return "${envelope.id.toString().takeLast(4)}:$what clock ${envelope.hlc} by ${envelope.origin} " +
                "x=${envelope.x.keys.map { it.take(30) }}${line.substringAfter('@', "").let { if (it.isEmpty()) "" else "@$it" }} #${line.hashCode()}"
        }

        /**
         * It froze a version of the copy its user had edited or restored, and compares that with the
         * losing version. (`aLosingVersionThatComesBackToARestoredCopyStopsNothing` is the same here.)
         */
        const val SWIFT_REFUSES_ITSELF = "prepared conflict-copy evidence was malformed or unauthenticated"
        /**
         * It still owes the copy of an earlier conflict, a plain one or a secure one whose losing
         * version has left the source, when a new secure edit of the same snippet conflicts. Swift
         * hands its library both copies, which finds no losing version for the earlier one. Swift
         * devices alone do the same. Each record sent from here was checked (`assertSwiftTakes`),
         * so none of them is what it calls malformed.
         */
        const val SWIFT_MISTAKES_A_COPY = "an incoming secure conflict snapshot was malformed"
        const val SWIFT_NEVER_SETTLES = "ended where two Swift devices overwrite each other for ever"
        const val SWIFT_SAYS_SYNCED = "Swift says synced with a part put off"
        const val SWIFT_RESENDS = "ended where Swift orders a conflict pair again that the backend has"
        const val SWIFT_BRINGS_BACK = "ended where Swift brings back a deleted source"

        /** One device in three does a single round at a time, so that the others meet its half-finished work. */
        fun followUps(device: String): Int = if (device.endsWith("2")) 0 else SyncEngine.PRODUCTION_FOLLOW_UP_ROUNDS

        /** The state in the tool's words. */
        fun kind(state: SyncEngineState): String = when (state) {
            is SyncEngineState.Idle -> "idle"
            is SyncEngineState.Halted -> "halted.${state.reason.rawValue}"
            is SyncEngineState.WaitingForVault -> "waitingForVault"
            is SyncEngineState.Disabled -> "disabled"
            is SyncEngineState.Syncing -> "syncing"
            is SyncEngineState.Offline -> "offline"
            is SyncEngineState.NeedsAuthentication -> "needsAuthentication"
            is SyncEngineState.NeedsAttention -> "needsAttention"
        }
    }
}
