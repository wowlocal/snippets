package com.khm.snippets.core.state

import com.khm.snippets.core.io.LibraryGuard
import com.khm.snippets.core.projection.ProjectionSidecar
import com.khm.snippets.core.projection.ProjectionSidecarFile
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseFile
import com.khm.snippets.core.sync.base.SyncBaseWrite
import com.khm.snippets.core.sync.journal.SyncJournal
import com.khm.snippets.core.sync.journal.SyncJournalFile
import com.khm.snippets.core.sync.journal.SyncJournalWrite
import org.junit.Test
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** A [LibraryGuard.Held] proves that its bearer holds this guard now, not that somebody does. */
class HeldLockTest {

    private fun writersOf(box: StateSandbox): List<Pair<String, (LibraryGuard.Held) -> Unit>> {
        val state = SyncStateFile(box.locations)
        val base = SyncBaseFile(box.root.resolve("base.json"), box.locations.guard, box.tmp)
        val journal = SyncJournalFile(box.root.resolve("journal.json"), box.locations.guard, box.tmp)
        val sidecar = ProjectionSidecarFile(box.locations)
        val fresh = { SyncState(TEST_DEVICE) }
        val halt = Halt(HaltReason.MASS_DELETION, HaltDetail.of("c"), 1.0)
        return listOf(
            "state" to { held -> state.write(held, fresh()) },
            "state update" to { held -> state.updateWhileHolding(held, fresh) { it.copy(generation = it.generation + 1) } },
            "halt" to { held -> state.updateHaltWhileHolding(held, halt, null, fresh) },
            "quarantine halt" to { held -> state.replaceHaltWhileHolding(held, halt, fresh) },
            "base" to { held -> assertIs<SyncBaseWrite.Written>(base.writeWhileHolding(held, SyncBase.EMPTY)) },
            "journal" to { held -> assertIs<SyncJournalWrite.Written>(journal.writeWhileHolding(held, SyncJournal.EMPTY)) },
            "sidecar" to { held -> assertIs<SyncBaseWrite.Written>(sidecar.writeWhileHolding(held, ProjectionSidecar.EMPTY)) },
        )
    }

    @Test fun onlyTheCurrentHolderOfThisGuardMayWrite() = sandbox("held") { box ->
        sandbox("other-root") { other ->
            val writers = writersOf(box)
            val released = box.locations.guard.acquire(1_000)!!
            assertTrue(released.isActive)
            released.close()
            assertFalse(released.isActive)
            val current = box.locations.guard.acquire(1_000)!!
            val elsewhere = other.locations.guard.acquire(1_000)!!
            try {
                for ((name, write) in writers) {
                    assertFailsWith<IllegalArgumentException>("$name, released") { write(released) }
                    assertFailsWith<IllegalArgumentException>("$name, another root") { write(elsewhere) }
                }
                for ((_, write) in writers) write(current)
            } finally {
                current.close()
                elsewhere.close()
            }
            for ((name, write) in writers) assertFailsWith<IllegalArgumentException>(name) { write(current) }
        }
    }
}
