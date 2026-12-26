package com.khm.snippets.core.review.merge

import com.khm.snippets.core.canonical.JsonValue
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.merge.ConflictCopies
import com.khm.snippets.core.merge.MergeDifferential
import com.khm.snippets.core.merge.MergeFixtures
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.util.UUID
import kotlin.test.assertEquals

/**
 * Exhaustive corners a random generator rarely lines up, for the Swift tool of
 * `tools/swift-interop/checks/merge-differential`: every combination of a record's
 * representation (ordinary, secure under one of two vaults, secure with a missing or
 * mistyped vault label, tombstones), odd reserved keys, restored conflict copies, and
 * envelopes one byte either side of each limit.
 *
 * With `MERGE_CORNERS_DIR` set, the first run writes `input.json` there; run the Swift
 * tool over it into `output.json`; the second run compares. Without it the test is skipped.
 */
class MergeCornerDifferentialTest {

    private val id: UUID = UUID.fromString("a11ce002-0000-4000-8000-000000000001")
    private val kidA = JsonValue.Text("11111111-2222-4333-8444-555555555555")
    private val kidB = JsonValue.Text("vault-other")
    private val hash = SyncEnvelope.VAULT_CONTENT_HASH_EXTENSION_KEY
    private val kid = SyncEnvelope.VAULT_KEY_ID_EXTENSION_KEY

    private fun live(
        secure: Boolean, body: String, wall: Long, x: Map<String, JsonValue>, name: String = "n", device: String = "aaaaaaa1",
        tags: List<String> = listOf("work"), at: Long = id.leastSignificantBits,
    ) = SyncEnvelope(
        id = UUID(id.mostSignificantBits, at), hlc = Hlc.of(wall, 0, device), origin = device, secure = secure, deleted = false,
        fields = SyncEnvelope.Fields(name, "kw", MergeFixtures.utf8(body), tags, true, false, 1.0, wall / 1000.0), x = x,
    )

    private fun representations(wall: Long, name: String): List<SyncEnvelope?> {
        val hashOne = JsonValue.Text("h1")
        val hashTwo = JsonValue.Text("h2")
        val unknown = "futureMember" to JsonValue.obj("k" to JsonValue.Integer(wall))
        val list = ArrayList<SyncEnvelope?>()
        list.add(null)
        list.add(live(false, "S1", wall, mapOf(unknown), name))
        list.add(live(false, "S2", wall, mapOf(kid to kidA, hash to hashOne), name))
        list.add(live(true, "S1", wall, mapOf(hash to hashOne, kid to kidA), name))
        list.add(live(true, "S2", wall, mapOf(hash to hashOne, kid to kidA, unknown), name))
        list.add(live(true, "S3", wall, mapOf(hash to hashTwo, kid to kidA), name))
        list.add(live(true, "S1", wall, mapOf(hash to hashOne, kid to kidB), name))
        list.add(live(true, "S1", wall, mapOf(hash to hashOne), name))
        list.add(live(true, "S1", wall, mapOf(kid to kidA), name))
        list.add(live(true, "S1", wall, emptyMap(), name))
        list.add(live(true, "S1", wall, mapOf(hash to JsonValue.Integer(1), kid to JsonValue.Null), name))
        list.add(live(true, "S1", wall, mapOf(hash to JsonValue.Text(""), kid to JsonValue.Text("")), name))
        list.add(SyncEnvelope.tombstone(id, true, Hlc.of(wall, 0, "aaaaaaa1"), "aaaaaaa1", mapOf(kid to kidA)))
        list.add(
            SyncEnvelope.tombstone(
                id, false, Hlc.of(wall, 0, "aaaaaaa1"), "aaaaaaa1",
                mapOf(SyncEnvelope.USER_INITIATED_DELETION_EXTENSION_KEY to JsonValue.array(JsonValue.Text("ab".repeat(32)))),
            ),
        )
        return list
    }

    private fun variantOf(body: String, wall: Long): Pair<String, JsonValue> =
        ConflictCopies.makeSecureContentConflictVariant(
            live(true, body, wall, mapOf(hash to JsonValue.Text("v-$body-$wall"), kid to kidA)),
        )

    /** An envelope whose canonical bytes are exactly [size]. */
    private fun padded(secure: Boolean, size: Int, wall: Long, x: Map<String, JsonValue>, fill: Char): SyncEnvelope {
        val small = live(secure, "", wall, x).canonicalBytes().size
        return live(secure, fill.toString().repeat(size - small), wall, x).also { assertEquals(size, it.canonicalBytes().size) }
    }

    private fun build(): JsonObject {
        val input = MergeDifferential.InputBuilder()

        val bases = representations(100, "n")
        for ((first, second) in listOf(200L to 300L, 300L to 200L, 200L to 200L)) {
            val locals = representations(first, "l")
            val remotes = representations(second, "n")
            for (base in bases) for (local in locals) for (remote in remotes) input.merge(base, local, remote)
        }

        // Reserved and nearly reserved members of x.
        val hex = "ab".repeat(32)
        val keys = listOf(
            "contentConflict", "contentConflict.", "contentConflictX.v1.$hex", "contentConflict.v0.$hex", "contentConflict.v999.$hex",
            "contentConflict.v1000.$hex", "contentConflict.v.$hex", "contentConflict.v2.${hex}00", "contentConflict.v2.${hex.uppercase()}",
            "contentConflict.\u0301v2.$hex", "contentConflict\u0301.v2.$hex", "contentConflict.v1\u0301.$hex", "contentConflict.v1.\u0301$hex",
            "contentConflict.v2.$hex\u0301", "contentConflict.v٢.$hex", "contentConflict.V2.$hex", "contentConflict.v2..$hex", "contentConflict.v2.$hex.",
            "contentConflictOpaque.v1.v1.$hex", "\u0301contentConflict.v2.$hex", "vault\u212AID", "vault\u212AIDs",
        )
        val base = live(false, "S1", 100, emptyMap())
        // The Kelvin spelling is the same key as `vaultKID`, so canonical JSON holds only one of them.
        fun secureX(key: String): Map<String, JsonValue> =
            if (key == "vault\u212AID") mapOf(hash to JsonValue.Text("h2"), key to kidB)
            else mapOf(hash to JsonValue.Text("h2"), kid to kidA, key to JsonValue.Text("R"))
        for (key in keys) {
            val left = live(false, "S2", 200, mapOf(key to JsonValue.Text("L")), "l")
            val right = live(true, "S3", 300, secureX(key))
            for (envelope in listOf(left, right)) input.inspect.add(MergeDifferential.envelopeHex(envelope))
            input.merge(base, left, right)
            input.merge(base, right, left)
            input.merge(null, left, right)
            input.merge(base, left, base.tombstoned(Hlc.of(400, 0, "bbbbbbb2"), "bbbbbbb2"))
            input.merge(left, left, base.tombstoned(Hlc.of(400, 0, "bbbbbbb2"), "bbbbbbb2"))
        }

        // Restored, edited, deleted and re-keyed conflict copies.
        val loser = live(false, "loser", 150, mapOf("futureMember" to JsonValue.Real(-0.0)))
        val copy = ConflictCopies.makePlainContentConflictCopy(loser)
        val copyFields = copy.fields!!
        fun edited(body: String, wall: Long, x: Map<String, JsonValue> = copy.x) = SyncEnvelope(
            copy.id, Hlc.of(wall, 0, "bbbbbbb2"), "bbbbbbb2", false, false, copyFields.copy(content = MergeFixtures.utf8(body)), x,
        )
        val stripped = edited("loser", 500, emptyMap())
        val deletedCopy = copy.tombstoned(Hlc.of(600, 0, "aaaaaaa1"), "aaaaaaa1")
        val remembered = ConflictCopies.retainedCopyIdentity(copy)!!
        val copies = listOf(null, copy, edited("one", 300), edited("two", 400), stripped, deletedCopy, remembered)
        for (a in copies) for (b in copies) for (c in copies) input.merge(a, b, c)
        for (envelope in copies) if (envelope != null) {
            input.inspect.add(MergeDifferential.envelopeHex(envelope))
            input.copy.add(MergeDifferential.envelopeHex(envelope))
        }

        // The wire budget, on the way in and on the way out.
        val limit = ConflictCopies.MAXIMUM_WIRE_CANONICAL_BYTES
        val vaultX = mapOf(hash to JsonValue.Text("h1"), kid to kidA)
        for (size in listOf(limit - 60, limit - 25, limit - 1, limit, limit + 1)) {
            val big = padded(false, size, 200, emptyMap(), 'a')
            input.inspect.add(MergeDifferential.envelopeHex(big))
            input.merge(null, big, live(false, "other", 300, emptyMap()))
            input.merge(null, big, live(false, "other", 100, emptyMap()))
            input.merge(big, big, big.tombstoned(Hlc.of(300, 0, "bbbbbbb2"), "bbbbbbb2"))
            input.merge(null, padded(true, size, 200, vaultX, 'b'), live(true, "other", 100, mapOf(hash to JsonValue.Text("h9"), kid to kidA)))
        }
        // The variants' own budget: 512 KiB of keys and values, and 128 members.
        fun members(count: Int, bytes: Int): Map<String, JsonValue> {
            val x = LinkedHashMap<String, JsonValue>()
            var left = bytes
            for (index in 0 until count) {
                val key = "contentConflict.v2.%064x".format(index)
                val share = if (index == count - 1) left else bytes / count
                x[key] = JsonValue.Text("z".repeat(maxOf(0, share - key.length - 2)))
                left -= share
            }
            return x
        }
        val variantLimit = ConflictCopies.MAXIMUM_CONTENT_CONFLICT_VARIANT_BYTES
        for ((count, bytes) in listOf(1 to variantLimit, 1 to variantLimit + 1, 128 to variantLimit, 128 to variantLimit + 1, 127 to 20_000, 128 to 20_000, 129 to 20_000)) {
            val carrier = live(true, "S1", 200, vaultX + members(count, bytes))
            input.inspect.add(MergeDifferential.envelopeHex(carrier))
            input.merge(null, carrier, live(true, "S3", 300, mapOf(hash to JsonValue.Text("h2"), kid to kidA)))
            input.merge(null, live(true, "S3", 300, mapOf(hash to JsonValue.Text("h2"), kid to kidA)), carrier)
        }
        // Real variants meeting each other, the ancestor and a deletion.
        val one = live(true, "S1", 200, vaultX + variantOf("x", 10))
        val two = live(true, "S1", 300, vaultX + variantOf("y", 20))
        val three = live(true, "S9", 300, mapOf(hash to JsonValue.Text("h9"), kid to kidB) + variantOf("y", 20))
        val demoted = live(false, "S9", 350, mapOf(variantOf("y", 20)))
        val gone = one.tombstoned(Hlc.of(900, 0, "bbbbbbb2"), "bbbbbbb2")
        val carriers = listOf(null, one, two, three, demoted, gone)
        for (a in carriers) for (b in carriers) for (c in carriers) input.merge(a, b, c)
        for (envelope in carriers) if (envelope != null) input.inspect.add(MergeDifferential.envelopeHex(envelope))
        return input.build()
    }

    @Test
    fun cornersAgreeWithSwift() {
        val directory = System.getenv("MERGE_CORNERS_DIR")
        assumeTrue(directory != null)
        val inputFile = File(directory, "input.json")
        val outputFile = File(directory, "output.json")
        if (!outputFile.exists()) {
            inputFile.writeText(build().toString())
            return
        }
        val report = MergeDifferential.compare(
            Json.parseToJsonElement(inputFile.readText()).jsonObject, Json.parseToJsonElement(outputFile.readText()).jsonObject,
        )
        File(directory, "report.txt").writeText(report.toString())
        assertEquals(emptyList(), report.disagreements.map { it.take(2_000) })
    }
}
