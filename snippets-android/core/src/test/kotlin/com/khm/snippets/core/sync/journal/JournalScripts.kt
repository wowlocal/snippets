package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.EnvelopeMerge
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.merge.MergeRandom
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.UUID

/** One generated operation script: envelopes, and operations that name them by index. The format is in the Swift tool's `main.swift`. */
internal class JournalScript(val pool: List<SyncEnvelope>, val ops: List<JsonObject>)

/**
 * Operation scripts for the Swift differential, reproducible from a seed.
 *
 * A script plays in a small world of records: ordinary ones, one with ordinary conflicts,
 * one with sealed conflicts, sometimes a conflict on a conflict copy, a member of a newer
 * format or an unrelated record at a reserved id. Most of it is what an engine does (whole
 * rounds, with partial acceptance, lost acknowledgements and local edits in between), and
 * some of it is single operations in no sensible order.
 */
internal class JournalScripts(seed: Long) {

    private val random = MergeRandom(seed)

    fun script(): JournalScript = Builder().build()

    private class Stage(val source: Int, val copies: List<Int>)

    private inner class Builder {
        private val pool = ArrayList<SyncEnvelope>()
        private val ops = ArrayList<JsonObject>()
        private val stages = ArrayList<Stage>()
        private val evidence = ArrayList<Int>()
        private var clock = 1_000
        private var versions = 0

        private fun add(envelope: SyncEnvelope): Int {
            pool.add(envelope)
            return pool.lastIndex
        }

        private fun op(name: String, vararg members: Pair<String, Any?>) {
            val all = linkedMapOf<String, JsonElement>("op" to JsonPrimitive(name))
            for ((key, value) in members) {
                all[key] = when (value) {
                    null -> continue
                    is Int -> JsonPrimitive(value)
                    is Boolean -> if (value) JsonPrimitive(true) else continue
                    is String -> JsonPrimitive(value)
                    is List<*> -> JsonArray(value.map { if (it is Int) JsonPrimitive(it) else JsonPrimitive(it.toString()) })
                    else -> error("unsupported operand")
                }
            }
            ops.add(JsonObject(all))
        }

        private fun now(): Int {
            clock += random.int(400)
            return clock
        }

        private fun version(): String = "v${++versions}"
        private fun anyIndex(): Int = random.int(pool.size)
        private fun mask(): Int = if (random.int(3) > 0) 0xFFFF else random.int(0x10000)
        private fun someIds(): List<UUID> = List(random.int(3)) { pool[anyIndex()].id }

        fun build(): JournalScript {
            ordinaryRecords()
            if (random.int(4) > 0) plainConflicts()
            if (random.int(4) > 0) secureConflicts()
            if (random.oneIn(25)) {
                val reserved = stages.flatMap { it.copies } + evidence
                if (reserved.isNotEmpty()) add(MergeFixtures.plainEnvelope(pool[random.pick(reserved)].id, 700, DEVICE_B, "unrelated"))
            }
            // Something both sides already agree on.
            repeat(random.int(4)) { op("fetch", "e" to anyIndex(), "version" to version()) }
            repeat(2 + random.int(4)) { putAny() }
            repeat(3 + random.int(4)) {
                when (random.int(12)) {
                    0, 1, 2, 3, 4 -> round()
                    5, 6 -> conflict()
                    7 -> local()
                    8, 9 -> repeat(1 + random.int(4)) { anything() }
                    10 -> reset()
                    else -> op("reload")
                }
            }
            repeat(random.int(3)) { round() }
            return JournalScript(pool, ops)
        }

        // The world

        private fun ordinaryRecords() {
            for (index in 1..2) {
                val id = MergeFixtures.id(index)
                for (revision in listOf(100L, 200L, 200L, 900L)) {
                    add(MergeFixtures.plainEnvelope(id, revision, if (random.bool()) DEVICE_A else DEVICE_B, "body ${random.int(4)}"))
                }
                add(SyncEnvelope.tombstone(id, false, Hlc.of(400L * (1 + random.int(3)), 0, DEVICE_B), DEVICE_B))
            }
            val named = MergeFixtures.plainEnvelope(MergeFixtures.id(1), 200, DEVICE_A, "same", name = "Café")
            add(named)
            add(named.copy(hlc = Hlc.of(250, 0, DEVICE_B), origin = DEVICE_B))
            add(MergeFixtures.plainEnvelope(MergeFixtures.id(1), 200, DEVICE_A, "same", name = "Cafe\u0301"))
            add(MergeFixtures.secureEnvelope(MergeFixtures.id(2), 300, DEVICE_A, sealed = "v1.promoted", contentHash = "promoted"))
        }

        private fun plainConflicts() {
            val conflict = PlainConflict()
            val source = add(conflict.source)
            val copy = add(conflict.copy)
            stages.add(Stage(source, listOf(copy)))
            for (envelope in listOf(
                conflict.ancestor, conflict.losing, conflict.editedSource("edited source", 500), conflict.editedCopy(),
                conflict.editedCopy("newest copy", 800), conflict.source.tombstoned(Hlc.of(600, 0, DEVICE_B), DEVICE_B),
                conflict.copy.tombstoned(Hlc.of(650, 0, DEVICE_A), DEVICE_A),
            )) {
                add(envelope)
            }
            if (random.oneIn(5)) {
                val second = PlainConflict(losingBody = "second losing edit", losingRevision = 250)
                stages.add(Stage(source, listOf(copy, add(second.copy))))
                stages.add(Stage(source, listOf(pool.lastIndex)))
            }
            if (random.oneIn(8)) {
                val outcome = EnvelopeMerge.merge(conflict.copy, conflict.editedCopy(), conflict.editedCopy("copy won", 500))
                stages.add(Stage(add(outcome.survivor!!), listOf(add(outcome.conflictCopies.single()))))
            }
        }

        private fun secureConflicts() {
            val first = SecureConflict()
            val source = add(first.source)
            stages.add(Stage(source, emptyList()))
            val sealed = sealedCopy(first)
            evidence.add(add(sealed))
            evidence.add(add(sealedCopy(first, "nonce-2")))
            for (envelope in listOf(
                first.release, first.ancestor, first.winning,
                first.source.at(Hlc.of(550, 0, DEVICE_B)), first.release.at(Hlc.of(560, 0, DEVICE_B)),
                sealed.at(Hlc.of(570, 0, DEVICE_B)), sealed.tombstoned(Hlc.of(580, 0, DEVICE_B), DEVICE_B),
                MergeFixtures.plainEnvelope(sealed.id, 590, DEVICE_A, "demoted copy", x = sealed.x.filterKeys { it.startsWith("conflictCopy") }),
                first.source.tombstoned(Hlc.of(600, 0, DEVICE_A), DEVICE_A),
            )) {
                add(envelope)
            }
            if (random.bool()) {
                val second = SecureConflict(losingBody = "second losing", losingRevision = 250, losingDevice = "ccccccc3")
                stages.add(Stage(add(second.source), emptyList()))
                stages.add(Stage(add(first.source.withExtension(second.variant.extensionKey, second.carrier)), emptyList()))
                evidence.add(add(sealedCopy(second)))
                add(second.release)
            }
            if (random.oneIn(6)) {
                val future = "contentConflict.v2." + "d".repeat(64)
                stages.add(Stage(add(first.source.withExtension(future, JsonValue.of("opaque"))), emptyList()))
                add(first.release.withExtension(future, JsonValue.of("opaque")))
            }
        }

        // What happens in it

        private fun putAny() {
            val index = anyIndex()
            // The library holds live records only; a tombstone means "gone".
            if (pool[index].deleted) op("drop", "ids" to listOf(pool[index].id)) else op("put", "e" to index)
        }

        private fun local() {
            repeat(1 + random.int(2)) {
                if (random.oneIn(3)) op("drop", "ids" to listOf(pool[anyIndex()].id)) else putAny()
            }
        }

        private fun intent() = op("intent", "now" to now(), "device" to DEVICE_A, "ids" to if (random.oneIn(4)) someIds() else null)

        private fun conflict() {
            if (stages.isEmpty()) return
            val stage = random.pick(stages)
            if (random.bool()) op("fetch", "e" to stage.source, "version" to version())
            op("stage", "e" to stage.source, "copies" to stage.copies)
            if (evidence.isNotEmpty() && random.int(3) > 0) {
                op("evidence", "copies" to listOf(random.pick(evidence)))
                if (random.bool()) op("hold")
            }
            // A crash may keep the merged records out of the library. Rarely: Swift and Kotlin part there.
            if (random.int(12) > 0) {
                op("put", "e" to stage.source)
                for (copy in stage.copies) op("put", "e" to copy)
                if (evidence.isNotEmpty() && random.int(6) > 0) op("put", "e" to evidence[0])
            }
        }

        private fun round() {
            if (random.bool()) {
                op("rebase")
                op("recover")
            }
            op("deps")
            intent()
            if (random.int(3) > 0) {
                op("clean", "apply" to (random.int(5) > 0))
                op("deps")
                intent()
            }
            op("offer", "mask" to mask())
            if (random.oneIn(4)) op("reload")
            if (random.oneIn(4)) local()
            if (random.oneIn(6)) return
            op("accept", "mask" to mask(), "version" to version())
            if (random.oneIn(6)) return
            op("ack")
            op("deps", "accepted" to true)
            intent()
            if (random.bool()) op("reject")
            if (random.oneIn(3)) op("fetch", "e" to anyIndex(), "version" to version())
        }

        private fun reset() {
            val name = random.pick(listOf("account", "library", "rekey", "review"))
            if (name == "review") {
                op("review", "prior" to random.bool(), "ids" to listOf(MergeFixtures.id(0x100 + random.int(4))))
                if (random.bool()) local()
                op("reviewed", "now" to now(), "device" to DEVICE_A)
                if (random.bool()) op("mark")
                if (random.bool()) op("reviewed", "now" to now(), "device" to DEVICE_A)
            } else {
                op(name, "now" to now(), "device" to DEVICE_A)
            }
        }

        private fun anything() {
            when (random.int(20)) {
                0 -> op("deps", "accepted" to random.bool(), "blind" to random.oneIn(4))
                1 -> intent()
                2 -> op("offer", "mask" to mask())
                3 -> op("accept", "mask" to mask(), "version" to version())
                4 -> op("ack")
                5 -> op("ackIDs", "ids" to someIds())
                6 -> op("reject")
                7 -> conflict()
                8 -> if (evidence.isNotEmpty()) op("evidence", "copies" to listOf(random.pick(evidence)))
                9 -> op("hold")
                10 -> op("clean", "apply" to random.bool())
                11 -> op("rebase")
                12 -> op("recover")
                13 -> op("absence", "now" to now(), "device" to DEVICE_A, "stale" to random.oneIn(4))
                14 -> op("mark")
                15 -> op("replace")
                16 -> op("forget", "ids" to someIds())
                17 -> op("fetch", "e" to anyIndex(), "version" to if (random.oneIn(5)) null else version())
                18 -> op("reload")
                else -> local()
            }
        }
    }
}
