package com.khm.snippets.core.projection

import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.projection.InteropCases.bytes
import com.khm.snippets.core.projection.InteropCases.envelopes
import com.khm.snippets.core.projection.InteropCases.snippets
import com.khm.snippets.core.projection.InteropCases.text
import com.khm.snippets.core.projection.InteropCases.vault
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.wire.SyncEnvelope
import com.khm.snippets.core.wire.SyncKeyMaterial
import com.khm.snippets.core.wire.WireRecord
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** A [TestBackend] that a Swift device uses too. */
internal interface SharedBackend : TestBackend {
    /** How many records the Swift device has submitted so far. */
    val submittedBySwift: Int

    /** What the tool's `open` needs besides the library to put the Swift device on this backend. */
    val swiftDevice: List<Pair<String, Any?>> get() = emptyList()
}

/** The backend inside the Swift tool, the one its engine syncs with. */
internal class ToolBackend(private val tool: SwiftDeviceTool) : SharedBackend {
    override fun fetch(): List<WireRecord> = tool.call("fetch").getValue("records").jsonArray.map { element ->
        val record = element.jsonObject
        WireRecord(
            UUID.fromString(record.text("id")), record.text("rev"), record.getValue("deleted").jsonPrimitive.boolean,
            record.bytes("blob"), SyncRecordVersion(record.bytes("version")),
        )
    }

    override fun push(records: List<WireRecord>): Set<UUID> = tool.call(
        "push",
        "records" to records.map {
            InteropCases.obj("id" to it.id, "rev" to it.rev, "deleted" to it.deleted, "blob" to it.blob, "version" to it.recordVersion?.data)
        },
    ).getValue("accepted").jsonArray.mapTo(HashSet()) { UUID.fromString(it.jsonPrimitive.content) }

    override val submittedBySwift: Int get() = tool.call("fetch").text("submitted").toInt()
}

/**
 * One shared library lived in by a Kotlin device and a Swift device. Every edit goes
 * through the store of its side; every sync round of the Swift side is the shipping
 * engine over the shipping bridge.
 */
internal class SharedLibrary(
    private val tool: SwiftDeviceTool,
    private val backend: SharedBackend,
    private val random: MergeRandom,
    private val events: MutableList<String>,
) {
    private val vault = TestVault.SHARED
    private val material = ByteArray(SyncKeyMaterial.MATERIAL_BYTE_COUNT) { 0x5A }
    private val kotlin: KotlinDevice
    private val device = arrayOf<Pair<String, Any?>>("device" to "swift")
    private var written = 0
    private var swiftUnlocked: Boolean
    private var nextId = 1

    /** Bodies nobody deleted or knowingly replaced: each must still be readable at the end. */
    private val alive = HashMap<String, UUID>()

    init {
        tool.call("backend", "key" to material.copyOf(32), "salt" to material.copyOfRange(32, 64))
        val empty = LibrarySnapshot(emptyList(), vault.document())
        tool.call(
            "open", *device, "deviceID" to DEVICE_B, "library" to InteropCases.library(emptyList()),
            "vault" to VaultFile.encode(empty.vault!!), "key" to vault.libraryKey, *backend.swiftDevice.toTypedArray(),
        )
        tool.call("unlock", *device)
        swiftUnlocked = true
        kotlin = KotlinDevice(DEVICE_A, empty, vault, SyncKeyMaterial.sealer(material))
    }

    private fun count(what: String) = events.add(what)

    private fun swiftEdit(kind: String, id: UUID, text: String? = null) =
        tool.call("edit", *device, "kind" to kind, "id" to id, "text" to text?.toByteArray())

    private fun text(prefix: String) = "$prefix ${++written} ${random.pick(listOf("", "Пароль ☕", "👨‍👩‍👧‍👦", "line\nbreak", "é"))}"

    private fun swiftRecords(): Pair<List<Snippet>, List<VaultRecord>> =
        tool.call("read", *device).let { it.snippets() to it.vault()!!.records }

    fun live() {
        repeat(1 + random.int(3)) { add(onKotlin = random.bool(), secure = random.bool()) }
        settle()
        repeat(2 + random.int(3)) {
            // Now and then one side is locked while the other works, and catches up later.
            val lock = random.int(5)
            if (lock == 0) kotlin.unlocked = false
            if (lock == 1) {
                tool.call("lock", *device)
                swiftUnlocked = false
            }
            if (lock <= 1) count(if (lock == 0) "kotlin locked" else "swift locked")
            step()
            if (lock <= 1) {
                settle(compare = false)
                kotlin.unlocked = true
                if (!swiftUnlocked) tool.call("unlock", *device)
                swiftUnlocked = true
            }
            settle()
        }
    }

    private fun add(onKotlin: Boolean, secure: Boolean) {
        val body = text("new")
        val name = random.pick(listOf("Router", "Café", "", "👨‍👩‍👧 family"))
        val keyword = "kw-${++written}"
        val id = if (onKotlin) {
            UUID.fromString("00000000-0000-4000-8000-%012x".format(nextId++)).also {
                if (secure) kotlin.addSecure(it, name, keyword, body) else kotlin.add(it, name, keyword, body)
            }
        } else {
            UUID.fromString(
                tool.call(
                    "edit", *device, "kind" to if (secure) "addSecure" else "add",
                    "name" to name.toByteArray(), "keyword" to keyword.toByteArray(), "text" to body.toByteArray(),
                ).text("id"),
            )
        }
        alive[body] = id
        count("${side(onKotlin)} adds ${if (secure) "secure" else "ordinary"}")
    }

    private fun side(onKotlin: Boolean) = if (onKotlin) "kotlin" else "swift"

    /** One edit, or one on each side of the same record without a round in between. */
    private fun step() {
        val ids = kotlin.library.liveIds.sorted()
        if (ids.isEmpty() || random.oneIn(6)) {
            val onKotlin = random.bool()
            return add(onKotlin, secure = random.bool() && if (onKotlin) kotlin.unlocked else swiftUnlocked)
        }
        val id = random.pick(ids)
        if (random.bool()) {
            edit(id, onKotlin = random.bool(), concurrent = false)
        } else {
            val kind = if (kotlin.isSecure(id)) "secure" else "ordinary"
            val first = edit(id, onKotlin = true, concurrent = true)
            val second = edit(id, onKotlin = false, concurrent = true)
            count("$kind on both sides: ${listOf(first, second).sorted().joinToString(" and ")}")
        }
    }

    private fun edit(id: UUID, onKotlin: Boolean, concurrent: Boolean): String {
        val secure = if (onKotlin) kotlin.isSecure(id) else swiftRecords().second.any { it.id == id }
        val unlocked = if (onKotlin) kotlin.unlocked else swiftUnlocked
        val kind = when (random.int(10)) {
            0 -> "name"
            1 -> "toggle"
            2, 3 -> "delete"
            4, 5 -> if (!unlocked) "name" else if (secure) "demote" else "promote"
            else -> if (secure && !unlocked) "name" else "body"
        }
        when (kind) {
            "body" -> {
                val body = text("edit")
                val replaced = alive.filterValues { it == id }.keys.filterNot { it in concurrentBodies }
                replaced.forEach(alive::remove)
                alive[body] = id
                if (concurrent) concurrentBodies.add(body)
                if (onKotlin) kotlin.setBody(id, body) else swiftEdit("content", id, body)
            }
            "name" -> text("name").let { if (onKotlin) kotlin.setName(id, it) else swiftEdit("name", id, it) }
            "toggle" -> if (onKotlin) kotlin.toggle(id) else swiftEdit("toggle", id)
            "promote" -> if (onKotlin) kotlin.promote(id) else swiftEdit("promote", id)
            "demote" -> if (onKotlin) kotlin.demote(id) else swiftEdit("demote", id)
            "delete" -> {
                // An edit made meanwhile on the other side wins over the deletion, so its body stays.
                alive.filterValues { it == id }.keys.filterNot { concurrent && it in concurrentBodies }.forEach(alive::remove)
                if (onKotlin) kotlin.delete(id) else swiftEdit("delete", id)
            }
        }
        if (!concurrent) count("${side(onKotlin)} ${if (secure) "secure" else "ordinary"} $kind")
        return kind
    }

    /** Bodies written on both sides at once. Neither may be dropped for the other. */
    private val concurrentBodies = HashSet<String>()

    private fun settle(compare: Boolean = true) {
        var submitted = -1
        for (round in 0 until 14) {
            val state = tool.call("sync", *device).text("state")
            check(state == "idle" || !compare && state == "waitingForVault") { "the Swift engine is $state" }
            val pushed = kotlin.sync(backend)
            val now = backend.submittedBySwift
            if (pushed == 0 && now == submitted) return if (compare) compare() else Unit
            submitted = now
        }
        error(
            "the devices never settle; waiting here ${kotlin.waiting}, last pushed " +
                kotlin.lastPushed.map { "$it x=${it.x.keys.map { key -> key.take(24) }}" },
        )
    }

    private fun compare() {
        assertEquals(emptySet(), kotlin.waiting)
        val swift = tool.call("snapshot", *device, "agreed" to emptyList<SyncEnvelope>()).envelopes("envelopes")
        val ours = InteropCases.sorted(kotlin.project().envelopes.values)
        assertEquals(swift.map(MergeFixtures::canonical), ours.map(MergeFixtures::canonical), "the two libraries differ")

        // Every body opens on both sides and says the same.
        val (snippets, records) = swiftRecords()
        val bodies = HashMap<UUID, String>()
        for (snippet in snippets) bodies[snippet.id] = snippet.content
        for (record in records) {
            bodies[record.id] = String(tool.call("reveal", *device, "id" to record.id).bytes("text"))
            assertEquals(bodies[record.id], vault.reveal(record))
        }
        assertEquals(kotlin.library.liveIds.associateWith(kotlin::body), bodies)
        for (body in alive.keys) assertTrue(body in bodies.values, "a body was lost: $body")
        concurrentBodies.clear()
        // From here on the ids decide which body an edit replaces.
        alive.clear()
        for ((id, body) in bodies) alive[body] = id
        count("settled comparison")
    }
}
