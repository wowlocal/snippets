package com.khm.snippets.core.backup

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.testing.Growth.assertLinear
import com.khm.snippets.core.text.SeededRandom
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultRecord
import com.khm.snippets.core.vault.at
import com.khm.snippets.core.vault.clock
import com.khm.snippets.core.vault.document
import com.khm.snippets.core.vault.id
import com.khm.snippets.core.vault.record
import org.junit.Test
import java.util.UUID
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** [BackupMerge.plan] against [ScanningBackupMerge], and what it costs while the library guard is held. */
class BackupMergeDifferentialTest {

    private class Generator(seed: Long) {
        private val random = SeededRandom(seed)
        private val keywords = listOf("", "", "  ", "\\", "sig", "SIG", "\\sig", "caf\u00E9", "cafe", "\u212Aey", "key", "two words", "two-words", "addr")
        private val names = listOf("", " ", "Router", "Home", "Caf\u00E9")
        private val tags = listOf("work", "Work", " work ", "home", "")

        /** Few enough ids that the two sides meet, and that a damaged file repeats one now and then. */
        private fun anyId(): UUID = id(random.int(if (random.bool()) 6 else 30))

        /** Mostly free of keywords, so that some imports have no conflict and reach the merge. */
        private fun keyword(plain: Boolean): String = when (random.int(4)) {
            0 -> random.pick(keywords)
            1 -> "k${random.int(12)}${if (plain) "p" else "s"}"
            else -> ""
        }

        private fun plain() = Snippet(
            anyId(), random.pick(names), keyword(plain = true), "body ${random.int(4)}", listOf(random.pick(tags), random.pick(tags)),
            random.bool(), random.bool(), at(random.int(50).toDouble()), at(random.int(50).toDouble()),
        )

        private fun secure(shift: Int): VaultRecord = record(
            shift + random.int(12), name = random.pick(names), keyword = keyword(plain = false), sealed = "v1.${random.int(3)}",
            contentHash = "${random.int(3)}", updatedAt = random.int(50).toDouble(), x = emptyMap(),
        )

        private fun plains() = List(random.int(7)) { plain() }

        private fun vault(): VaultDocument? {
            if (random.int(4) == 0) return null
            // The secure ids mostly stay clear of the ordinary ones.
            val shift = if (random.int(4) == 0) 0 else 100
            val document = document(records = List(random.int(6)) { secure(shift) })
            return when (random.int(12)) {
                0 -> document.copy(vaultSalt = "another")
                1 -> document.copy(wrapRecovery = null)
                else -> document
            }
        }

        fun case(): Case {
            val incoming = vault()
            val clocks = incoming?.records.orEmpty().filter { random.int(5) != 0 }.associate { it.id to clock(9_000L + random.int(9)) }
            return Case(plains(), vault(), plains(), incoming, clocks, authoritative = random.int(6) == 0)
        }
    }

    private class Case(
        val currentSnippets: List<Snippet>, val currentVault: VaultDocument?,
        val incomingSnippets: List<Snippet>, val incomingVault: VaultDocument?,
        val clocks: Map<UUID, Hlc>, val authoritative: Boolean,
    )

    private fun described(run: () -> BackupMerge.Plan): String = try {
        val plan = run()
        fun fields(snippet: Snippet) =
            listOf(snippet.id, snippet.name, snippet.keyword, snippet.content, snippet.tags, snippet.isEnabled, snippet.isPinned, snippet.createdAt, snippet.updatedAt)
        fun fields(record: VaultRecord) = listOf(
            record.id, record.name, record.keyword, record.tags, record.isEnabled, record.isPinned, record.createdAt, record.updatedAt,
            record.hlc.string, record.contentHash, record.sealed, record.x,
        )
        "${plan.snippets.map(::fields)} ${plan.vault?.records?.map(::fields)} ${plan.vault?.copy(records = emptyList())?.let { listOf(it.kid, it.vaultSalt, it.wrapRecovery, it.x) }} " +
            "${plan.ordinaryCount} ${plan.secureCount}"
    } catch (failure: BackupImportFailure.Conflicts) {
        "conflicts " + failure.conflicts.map { it.javaClass.simpleName + it.text }
    } catch (failure: BackupImportFailure) {
        failure.javaClass.simpleName
    }

    @Test fun theIndexedPlanDecidesWhatTheScanningOneDecided() {
        val generator = Generator(41)
        var plans = 0
        var conflicts = 0
        repeat(40_000) { index ->
            val case = generator.case()
            fun call(plan: (List<Snippet>, VaultDocument?, List<Snippet>, VaultDocument?, Double, Map<UUID, Hlc>, Boolean) -> BackupMerge.Plan) =
                described { plan(case.currentSnippets, case.currentVault, case.incomingSnippets, case.incomingVault, at(30.0), case.clocks, case.authoritative) }
            val expected = call(ScanningBackupMerge::plan)
            assertEquals(expected, call(BackupMerge::plan), "case $index")
            if (expected.startsWith("conflicts")) conflicts += 1 else if (expected.startsWith("[")) plans += 1
        }
        assertTrue(plans > 5_000 && conflicts > 5_000, "plans=$plans conflicts=$conflicts")
    }

    @Test fun aLargeBackupIsPlannedInProportionToItsSize() = assertLinear("backup plan", 1_000) { count ->
        val ordinary = List(count) { Snippet(id(it), "n", "plain$it", "body", createdAt = 1.0, updatedAt = 2.0) }
        val arriving = List(count) { Snippet(id(it + count / 2), "n", "plain${it + count / 2}", "new", createdAt = 1.0, updatedAt = 2.0) }
        fun secure(index: Int, sealed: String) = record(0, keyword = "secure$index", sealed = sealed).copy(id = id(1_000_000 + index))
        val here = document(records = List(count) { secure(it, "v1.old") })
        val there = document(records = List(count) { secure(count / 2 + it, "v1.new") })
        val plan = BackupMerge.plan(ordinary, here, arriving, there, at(30.0), emptyMap())
        assertEquals(count + count / 2, plan.snippets.size)
        assertEquals(count + count / 2, plan.vault?.records?.size)
    }
}
