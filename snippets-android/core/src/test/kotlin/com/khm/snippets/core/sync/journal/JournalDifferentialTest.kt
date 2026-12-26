package com.khm.snippets.core.sync.journal

import com.khm.snippets.core.crypto.Bytes
import com.khm.snippets.core.wire.SyncEnvelope
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * The journal against the shipping Swift journal, run by the Swift tool in
 * `tools/swift-interop/checks/journal-differential` (see `run.sh` there).
 *
 * - Always: `fixtures/journal/differential-sample.json`, some generated scripts with the
 *   states Swift reached, must still be what Kotlin reaches.
 * - With `JOURNAL_DIFFERENTIAL_DIR` set: the live run. Without an `output-1.json` in that
 *   directory the test writes `input.json` (seed and size from
 *   `JOURNAL_DIFFERENTIAL_SEED` and `JOURNAL_DIFFERENTIAL_COUNT`); with it, it compares
 *   every `output-*.json`, writes `report.txt`, `sample.json` and `mismatches.json`, and
 *   fails on any disagreement.
 *
 * Several Swift runs are compared because Swift iterates dictionaries in an order that
 * changes from process to process, and some results depend on it.
 */
class JournalDifferentialTest {

    /** How a script's comparison ended. Everything between [AGREES] and [DISAGREEMENT] is a known difference, tested on its own. */
    private enum class Verdict {
        /** Every step is the same. */
        AGREES,

        /**
         * Swift's journal can no longer be read back by Swift itself, and Kotlin's can.
         * The rest of the script has nothing to compare with.
         */
        SWIFT_UNREADABLE,

        /** Two copies of one source were found without an edge: Swift orders one, Kotlin all. */
        SEVERAL_COPIES,

        /** The source of an edge is deleted and confirmed, and the receipt was lost: Swift brings it back or gets stuck. */
        SWIFT_FORGETS_DELETION,

        /** The receipt of an accepted source was lost: Kotlin repeats that offer, Swift publishes something else. */
        SWIFT_SKIPS_RECEIPT,

        /** The backend has another live version of a conflict copy: Swift sends its own first, or the first one of all again; Kotlin does not. */
        SWIFT_RESENDS_COPY,

        /** A conflict copy that never reached the library: Swift records its deletion, Kotlin waits for it. */
        SWIFT_DELETES_UNSEEN,

        /**
         * Another library file takes the place of a lost one: Swift lets an older copy in it replace what was sent
         * last, and deletes what it lacks of an unfinished conflict (`RecoveredLibraryTest`).
         */
        SWIFT_LOSES_RECOVERED,

        /** The source of an edge is nowhere any more: Swift waits for it for ever, Kotlin lets go. */
        SWIFT_KEEPS_EDGE,

        /** The Swift runs differ among themselves, and Kotlin did what one of them did. */
        SWIFT_ORDER,

        DISAGREEMENT,
    }

    private class Comparison(val verdict: Verdict, val step: Int, val detail: String = "")

    /** How often the compared steps reached the interesting transitions; a report that reads zero compared nothing. */
    private val coverage = java.util.TreeMap<String, Int>()

    private fun count(before: SyncJournal, after: SyncJournal, error: String) {
        fun hit(name: String) = coverage.merge(name, 1, Int::plus)
        if (error != "-") hit("refused operation")
        for ((id, edge) in before.conflictDependencies) {
            val next = after.dependency(id)
            if (next == null) hit("edge finished or forgotten")
            if (next?.sourceOffered != null && edge.sourceOffered == null) hit("source offered after its copies")
            for ((fingerprint, requirement) in edge.requirements) {
                val changed = next?.requirements?.get(fingerprint) ?: continue
                if (changed.isAccepted && !requirement.isAccepted) hit("copy accepted")
                if (changed.carrierValue == null && requirement.carrierValue != null) hit("carrier removed")
                if (changed.carrierValue != null && requirement.carrierValue == null) hit("carrier came back")
            }
        }
        for ((id, entry) in before.entries) {
            val next = after.entry(id)
            if (next == null) hit("intent settled")
            if (next != null && next.desired.deleted && !entry.desired.deleted) hit("deletion recorded")
            if (next != null && !next.desired.deleted && entry.desired.deleted) hit("record recreated")
        }
    }

    private fun compare(script: JournalScript, runs: List<List<JournalStep>>, dump: Boolean = false): Comparison {
        val runner = JournalScriptRunner(script.pool)
        for ((index, op) in script.ops.withIndex()) {
            val severalCopies = runner.findsSeveralCopiesOfOneSource(op)
            val unseen = runner.meetsAnUnseenRecord(op)
            val preserved = runner.meetsAPreservedCopy(op)
            val recovers = runner.recoversAnOlderLibrary(op)
            val sourceless = runner.meetsAnEdgeWithoutSource(op)
            val before = runner.journal
            val mine = runner.step(op, dump)
            count(before, runner.journal, mine.error)
            val theirs = runs.map { it[index] }.distinct()
            if (mine.error == "-" && !mine.readable && op["blind"] == null && theirs.any { it.readable }) {
                return Comparison(Verdict.DISAGREEMENT, index, "Kotlin cannot read its own journal after $op")
            }
            if (theirs.size == 1 && theirs[0] == mine) continue
            if (theirs.none { it.readable } && mine.readable) return Comparison(Verdict.SWIFT_UNREADABLE, index)
            if (preserved || runner.acceptedALaterCopy(before)) return Comparison(Verdict.SWIFT_RESENDS_COPY, index)
            if (runner.releasesConfirmedTombstone) return Comparison(Verdict.SWIFT_FORGETS_DELETION, index)
            if (runner.waitsForSourceReceipt) return Comparison(Verdict.SWIFT_SKIPS_RECEIPT, index)
            if (unseen) return Comparison(Verdict.SWIFT_DELETES_UNSEEN, index)
            if (recovers) return Comparison(Verdict.SWIFT_LOSES_RECOVERED, index)
            if (sourceless) return Comparison(Verdict.SWIFT_KEEPS_EDGE, index)
            if (severalCopies) return Comparison(Verdict.SEVERAL_COPIES, index)
            if (theirs.size > 1 && mine in theirs) return Comparison(Verdict.SWIFT_ORDER, index)
            return Comparison(Verdict.DISAGREEMENT, index, "step $index $op\n--- kotlin\n$mine\n--- swift\n${theirs.joinToString("\n---\n")}")
        }
        return Comparison(Verdict.AGREES, script.ops.size)
    }

    private val json = Json

    // Documents: every distinct envelope once, and scripts whose pools are indexes into them.

    private fun document(
        scripts: List<JournalScript>,
        encode: (SyncEnvelope) -> String,
        extra: (Int) -> Map<String, JsonElement> = { emptyMap() },
    ): LinkedHashMap<String, JsonElement> {
        val envelopes = LinkedHashMap<String, Int>()
        val entries = scripts.mapIndexed { index, script ->
            val pool = script.pool.map { JsonPrimitive(envelopes.getOrPut(encode(it)) { envelopes.size }) }
            JsonObject(linkedMapOf("pool" to JsonArray(pool), "ops" to JsonArray(script.ops)) + extra(index))
        }
        return linkedMapOf("envelopes" to JsonArray(envelopes.keys.map(::JsonPrimitive)), "scripts" to JsonArray(entries))
    }

    private fun scripts(document: JsonObject, decode: (String) -> ByteArray): List<JournalScript> {
        val envelopes = document.getValue("envelopes").jsonArray.map { SyncEnvelope.parse(decode(it.jsonPrimitive.content)) }
        return document.getValue("scripts").jsonArray.map { it.jsonObject }.map { script ->
            JournalScript(
                script.getValue("pool").jsonArray.map { envelopes[it.jsonPrimitive.int] },
                script.getValue("ops").jsonArray.map { it.jsonObject },
            )
        }
    }

    private fun hex(envelope: SyncEnvelope): String = Bytes.toHex(envelope.canonicalBytes())

    private fun steps(value: JsonElement): List<JournalStep> = value.jsonArray.map { JournalStep.parse(it.jsonPrimitive.content) }

    @Test fun theCheckedInSwiftAnswersStillHold() {
        val text = javaClass.getResource("/fixtures/journal/differential-sample.json")?.readText()
            ?: error("fixtures/journal/differential-sample.json is missing")
        val sample = json.parseToJsonElement(text).jsonObject
        val entries = sample.getValue("scripts").jsonArray.map { it.jsonObject }
        val verdicts = scripts(sample) { it.toByteArray() }.zip(entries) { script, entry ->
            val comparison = compare(script, listOf(steps(entry.getValue("swift"))))
            assertEquals(entry.getValue("verdict").jsonPrimitive.content, comparison.verdict.name, comparison.detail)
            comparison.verdict
        }
        assertTrue(verdicts.count { it == Verdict.AGREES } >= 100, "the sample holds at least 100 scripts that agree to the end")
        assertTrue(Verdict.SWIFT_UNREADABLE in verdicts, "and the case where Swift cannot read its own journal")
    }

    @Test fun liveRunAgainstSwift() {
        val directory = System.getenv("JOURNAL_DIFFERENTIAL_DIR")
        assumeTrue("JOURNAL_DIFFERENTIAL_DIR is not set", !directory.isNullOrEmpty())
        val dir = File(directory!!)
        dir.mkdirs()
        val inputFile = File(dir, "input.json")
        val outputs = dir.listFiles { file -> file.name.matches(Regex("output-\\d+\\.json")) }!!.sorted()
        if (outputs.isEmpty()) {
            val generator = JournalScripts(System.getenv("JOURNAL_DIFFERENTIAL_SEED")?.toLong() ?: 0x10C4_0B1EL)
            val scripts = List(System.getenv("JOURNAL_DIFFERENTIAL_COUNT")?.toInt() ?: 3_000) { generator.script() }
            write(inputFile, scripts)
            return
        }
        val scripts = scripts(json.parseToJsonElement(inputFile.readText()).jsonObject) { Bytes.fromHex(it)!! }
        val runs = outputs.map { json.parseToJsonElement(it.readText()).jsonObject.getValue("scripts").jsonArray.map(::steps) }
        val dump = runs[0].any { steps -> steps.any { it.state.length != 16 } }
        val results = scripts.indices.map { index -> compare(scripts[index], runs.map { it[index] }, dump) }

        val report = StringBuilder("${scripts.size} scripts, ${scripts.sumOf { it.ops.size }} steps, ${runs.size} Swift runs\n")
        for (verdict in Verdict.entries) report.append("${verdict.name}: ${results.count { it.verdict == verdict }}\n")
        report.append("steps compared equal: ${results.sumOf { it.step }}\n")
        for ((name, hits) in coverage) report.append("  $name: $hits\n")
        for (verdict in Verdict.entries - Verdict.AGREES - Verdict.DISAGREEMENT) {
            val at = results.withIndex().filter { it.value.verdict == verdict }
                .groupingBy { scripts[it.index].ops[it.value.step].getValue("op").jsonPrimitive.content }.eachCount()
            report.append("  ${verdict.name} at $at\n")
        }
        val failures = results.withIndex().filter { it.value.verdict == Verdict.DISAGREEMENT }
        for ((index, failure) in failures.take(10)) report.append("\nscript $index: ${failure.detail}\n")
        File(dir, "report.txt").writeText(report.toString())
        write(File(dir, "mismatches.json"), failures.map { scripts[it.index] })
        if (!dump) File(dir, "sample.json").writeText(sample(scripts, results, runs[0]))
        assertEquals(0, failures.size, report.toString())
    }

    private fun write(file: File, scripts: List<JournalScript>) =
        file.writeText(json.encodeToString(JsonObject.serializer(), JsonObject(document(scripts, ::hex))))

    /** A slice of a live run: the first scripts that agree, and some that end in a stated difference. */
    private fun sample(scripts: List<JournalScript>, results: List<Comparison>, run: List<List<JournalStep>>): String {
        val wanted = mapOf(
            Verdict.AGREES to 120, Verdict.SWIFT_UNREADABLE to 6, Verdict.SWIFT_FORGETS_DELETION to 4,
            Verdict.SWIFT_DELETES_UNSEEN to 6, Verdict.SWIFT_SKIPS_RECEIPT to 4,
            Verdict.SWIFT_RESENDS_COPY to 6, Verdict.SWIFT_LOSES_RECOVERED to 6,
            Verdict.SWIFT_KEEPS_EDGE to 6,
        )
        // Only one run is kept, so its answers alone have to lead to the same verdict.
        val chosen = wanted.flatMap { (verdict, count) ->
            results.indices.asSequence().filter { results[it].verdict == verdict }
                .filter { compare(scripts[it], listOf(run[it])).verdict == verdict }.take(count).toList()
        }
        val document = document(chosen.map { scripts[it] }, { String(it.canonicalBytes()) }) { position ->
            mapOf(
                "verdict" to JsonPrimitive(results[chosen[position]].verdict.name),
                "swift" to JsonArray(run[chosen[position]].map { JsonPrimitive(it.toString()) }),
            )
        }
        val notes = "Operation scripts generated by JournalScripts and the state digests the Swift tool in " +
            "tools/swift-interop/checks/journal-differential reached after every step. A script's pool indexes " +
            "\"envelopes\" (canonical JSON text here, hex in the tool's input). Regenerate with run.sh --refresh-sample."
        val header = linkedMapOf<String, JsonElement>(
            "format" to JsonPrimitive("journal-differential-sample/1"), "notes" to JsonPrimitive(notes),
        )
        return json.encodeToString(JsonObject.serializer(), JsonObject(header + document))
    }
}
