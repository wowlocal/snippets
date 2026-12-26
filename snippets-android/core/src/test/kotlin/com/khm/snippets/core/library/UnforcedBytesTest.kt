package com.khm.snippets.core.library

import com.khm.snippets.core.crypto.PassphraseKdf
import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.state.FaultInjectingIo
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.HaltUpdateResult
import com.khm.snippets.core.state.LibraryQuarantineMarker
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.state.SyncStateUpdate
import com.khm.snippets.core.state.TEST_DEVICE
import com.khm.snippets.core.state.sandbox
import com.khm.snippets.core.state.seedState
import com.khm.snippets.core.state.testId
import com.khm.snippets.core.state.testSnippet
import com.khm.snippets.core.vault.VaultDocument
import com.khm.snippets.core.vault.VaultFile
import com.khm.snippets.core.vault.VaultKdfParameters
import com.khm.snippets.core.vault.VaultRecord
import org.junit.Test
import java.io.IOException
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * A write can fail after its rename: the bytes are in place and only the directory could
 * not be forced. The next attempt finds what it wants to write already there. It has to
 * force it before it says so, or a power loss takes back what was reported as saved.
 */
class UnforcedBytesTest {

    /** The next write of [name] lands and then fails, and nothing can be forced until [heal]. */
    private class HalfWorkingDisk(name: String) {
        val io = FaultInjectingIo()
        private var isBroken = true

        init {
            io.afterMutation = { kind, file -> if (isBroken && kind == "write" && file.name == name) throw IOException("the directory could not be forced") }
            io.failSynchronize = { isBroken && it.name == name }
        }

        fun heal() {
            isBroken = false
        }
    }

    private fun vaultDocument(vararg records: VaultRecord) = VaultDocument(
        kid = "k-test", vaultSalt = "AAAAAAAAAAAAAAAAAAAAAA", records = records.toList(),
        kdf = VaultKdfParameters(PassphraseKdf.ALGORITHM, PassphraseKdf.ITERATIONS, "AAAAAAAAAAAAAAAAAAAAAA"),
    )

    private val moving = testSnippet(1)
    private val moved = VaultRecord(
        id = moving.id, name = "n", keyword = "", createdAt = 1.0, updatedAt = 1.0,
        hlc = Hlc.of(1, 0, "aaaaaaa1"), contentHash = "00", sealed = "v1.AAAA.AAAA",
    )

    @Test fun theLibraryWriter() = sandbox("writer") { s ->
        val disk = HalfWorkingDisk("snippets.json")
        val writer = LibraryWriter(s.locations, disk.io)
        val wanted = listOf(testSnippet(1))
        repeat(2) { assertFailsWith<LibraryWriter.Failure.WriteFailed> { writer.update(1_000, null) { wanted } } }
        disk.heal()
        val outcome = writer.update(1_000, null) { wanted }
        assertFalse(outcome.wrote)
        assertEquals(listOf("snippets.json"), disk.io.forced)
        assertEquals(1, disk.io.log.count { it == "write:snippets.json" }, "the bytes were there: nothing is written twice")
    }

    @Test fun theExplicitRecovery() = sandbox("recovery") { s ->
        val disk = HalfWorkingDisk("snippets.json")
        val writer = LibraryWriter(s.locations, disk.io)
        val wanted = listOf(testSnippet(1))
        repeat(2) { assertFailsWith<LibraryWriter.Failure.WriteFailed> { writer.replaceQuarantinedPrimary(wanted, 1_000, null) } }
        disk.heal()
        assertFalse(writer.replaceQuarantinedPrimary(wanted, 1_000, null).wrote)
        assertEquals(listOf("snippets.json"), disk.io.forced)
    }

    @Test fun aTransactionThatChangesNothing() = sandbox("transaction") { s ->
        VaultFile(s.locations).write(vaultDocument(moved))
        val disk = HalfWorkingDisk("snippets.json")
        val transaction = LibraryTransaction(s.locations, disk.io, disk.io)
        val add = { contents: LibraryTransaction.Contents -> contents.change(snippets = listOf(testSnippet(2))) }
        repeat(2) {
            val failure = assertFailsWith<LibraryTransaction.Failure.WriteFailed> { transaction.perform(1_000, body = add) }
            assertEquals(LibraryTransaction.Failure.WriteFailed.Step.WRITE_LIBRARY, failure.step)
        }
        disk.heal()
        assertFalse(transaction.perform(1_000, body = add).wroteLibrary)
        assertEquals(setOf("snippets.json", "vault.json"), disk.io.forced.toSet())
    }

    /** The one that would lose a record: its destination is not durable and its source goes. */
    @Test fun aMoveFinishedByARetryForcesTheDestinationBeforeItRemovesTheSource() = sandbox("move") { s ->
        val disk = HalfWorkingDisk("vault.json")
        val transaction = LibraryTransaction(s.locations, disk.io, disk.io)
        LibraryWriter(s.locations).update(1_000, null) { listOf(moving) }
        val promote = { contents: LibraryTransaction.Contents ->
            contents.change(snippets = emptyList(), vault = vaultDocument(moved), marker = LibraryTransaction.CrashMarker.Promoting(moving.id))
        }
        repeat(2) {
            assertFailsWith<LibraryTransaction.Failure.WriteFailed> { transaction.perform(1_000, body = promote) }
            assertEquals(listOf(moving.id), LibraryWriter(s.locations).read().snippets.map { it.id }, "the source stays while the destination may vanish")
        }
        disk.heal()
        disk.io.beforeMutation = { _, file -> if (file.name == "snippets.json") assertTrue("vault.json" in disk.io.forced) }
        assertTrue(transaction.perform(1_000, body = promote).wroteLibrary)
        assertTrue(LibraryWriter(s.locations).read().snippets.isEmpty())
    }

    @Test fun aHaltAndEverythingElseInTheState() = sandbox("state") { s ->
        seedState(s, SyncState(TEST_DEVICE))
        val fresh = { SyncState(TEST_DEVICE) }
        val halt = Halt(HaltReason.MASS_DELETION, HaltDetail.of("c"), 1.0)
        val failed = HaltUpdateResult.Failed(HaltUpdateResult.Failed.Reason.WRITE_FAILED)
        val disk = HalfWorkingDisk("state.json")
        val file = SyncStateFile(s.locations, disk.io)

        assertEquals(failed, file.updateHalt(1_000, halt, null, fresh))
        assertEquals(failed, file.updateHalt(1_000, halt, halt, fresh), "the halt is there and may vanish")
        assertIs<SyncStateUpdate.WriteFailed>(file.update(1_000, null) { it })
        assertEquals(failed, file.updateHalt(1_000, null, halt, fresh))
        assertEquals(failed, file.updateHalt(1_000, null, halt, fresh), "so may its removal")
        disk.heal()
        assertEquals(HaltUpdateResult.Written(null), file.updateHalt(1_000, null, halt, fresh))
        assertIs<SyncStateUpdate.Unchanged>(file.update(1_000, null) { it })
        assertEquals(listOf("state.json", "state.json"), disk.io.forced)
    }

    @Test fun aStateThatWasNeverWrittenHasNothingToForce() = sandbox("no-state") { s ->
        val io = FaultInjectingIo()
        val file = SyncStateFile(s.locations, io)
        assertEquals(HaltUpdateResult.Written(null), file.updateHalt(1_000, null, null) { SyncState(TEST_DEVICE) })
        assertIs<SyncStateUpdate.Unchanged>(file.update(1_000, { SyncState(TEST_DEVICE) }) { it })
        assertTrue(io.forced.isEmpty() && io.log.isEmpty())
    }

    @Test fun theQuarantineMarker() = sandbox("marker") { s ->
        val disk = HalfWorkingDisk("library-quarantine")
        val marker = LibraryQuarantineMarker(s.locations, disk.io)
        repeat(2) { assertFailsWith<IOException> { marker.write(testId(7)) } }
        disk.heal()
        assertEquals(testId(7), marker.write(testId(8)))
        assertEquals(listOf("library-quarantine"), disk.io.forced)
    }
}
