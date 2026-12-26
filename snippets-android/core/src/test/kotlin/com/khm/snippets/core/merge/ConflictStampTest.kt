package com.khm.snippets.core.merge

import com.khm.snippets.core.model.Snippet
import com.khm.snippets.core.vault.VaultTimestamp
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** The date in the name of a conflict copy, which is synced, so every device has to write the same one. */
class ConflictStampTest {

    /** Printed by `DateFormatter` in `en_US_POSIX` and UTC on macOS 27.2. */
    private val foundation = mapOf(
        VaultTimestamp.DISTANT_PAST to "0001-01-01 00:00 UTC",
        -63_114_076_800.0004 to "0001-01-01 00:00 UTC",
        -5e10 to "0416-07-24 07:06 UTC",
        -2e10 to "1367-03-16 12:26 UTC",
        252_423_993_599.9994 to "9999-12-31 23:59 UTC",
    )

    @Test fun everyFourDigitYearIsWrittenAsFoundationWritesIt() {
        for ((updatedAt, stamp) in foundation) assertEquals(stamp, ConflictCopies.conflictStamp(updatedAt))
        // The day before the first Gregorian one is 4 October.
        assertEquals("1582-10-04 23:59 UTC", ConflictCopies.conflictStamp(-13_197_600_000.001))
        assertEquals("1582-10-15 00:00 UTC", ConflictCopies.conflictStamp(-13_197_600_000.0))
        for (outside in listOf(-63_114_076_800.001, 252_423_993_599.9996, 1.7e12, 1e300, Double.NaN, Double.NEGATIVE_INFINITY)) {
            assertFailsWith<MergeFailure.UnrepresentableConflictDate> { ConflictCopies.conflictStamp(outside) }
        }
    }

    /** One record without a readable date used to stop sync, and the merge with the file, for good. */
    @Test fun anOrdinaryRecordWithoutADateIsPreservedLikeASecureOne() {
        val id = MergeFixtures.id(1)
        val undated = MergeFixtures.plainEnvelope(id, 100, "aaaaaaa1", "undated body", name = "Lost", updatedAt = VaultTimestamp.DISTANT_PAST)
        val newer = MergeFixtures.plainEnvelope(id, 200, "bbbbbbb2", "newer body", name = "Lost")
        val outcome = EnvelopeMerge.merge(null, undated, newer)
        val name = "Lost (conflict 0001-01-01 00:00 UTC)"
        assertEquals(name, outcome.conflictCopies.single().fields?.name)
        assertEquals(name, ConflictCopies.secureConflictName("Lost", VaultTimestamp.DISTANT_PAST))

        val mine = Snippet(id, "Lost", "", "undated body", createdAt = 1.0, updatedAt = VaultTimestamp.DISTANT_PAST)
        val theirs = mine.copy(content = "newer body", updatedAt = 5.0)
        assertEquals(name, LocalMerge.mergeLocal(emptyList(), listOf(mine), listOf(theirs)).conflictCopies.single().name)
    }
}
