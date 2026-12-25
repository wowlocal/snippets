package com.khm.snippets.core.review.sync

import com.khm.snippets.core.clock.Hlc
import com.khm.snippets.core.state.Halt
import com.khm.snippets.core.state.HaltDetail
import com.khm.snippets.core.state.HaltReason
import com.khm.snippets.core.state.HaltUpdateResult
import com.khm.snippets.core.state.SyncState
import com.khm.snippets.core.state.SyncStateCodec
import com.khm.snippets.core.state.SyncStateFile
import com.khm.snippets.core.state.TEST_DEVICE
import com.khm.snippets.core.state.sandbox
import com.khm.snippets.core.state.testEnvelope
import com.khm.snippets.core.sync.base.SyncBase
import com.khm.snippets.core.sync.base.SyncBaseCodec
import com.khm.snippets.core.sync.transport.SyncCursor
import org.junit.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

/** Attacks on `state.json` and `base.json`: values that do not read back, and locks that are not held. */
class StateAttackTest {

    private val byteOrderMark = "\uFEFF"

    /** Swift's `JSONDecoder` keeps a leading U+FEFF, so its halt equals itself after a relaunch. */
    @Test
    fun `a halt that was just written can be cleared by whoever wrote it`() = sandbox("bom-halt") { box ->
        val file = SyncStateFile(box.locations)
        val halt = Halt(
            HaltReason.REMOTE_DATA_RESET, HaltDetail.of("remote_data_reset", mapOf("detail" to "${byteOrderMark}gone")), 1.0,
        )
        val fresh = { SyncState.fresh(TEST_DEVICE) }
        assertEquals(HaltUpdateResult.Written(halt), file.updateHalt(1_000, halt, null, fresh))
        assertEquals(HaltUpdateResult.Written(null), file.updateHalt(1_000, null, halt, fresh))
    }

    @Test
    fun `an opaque cursor reads back as it was given`() {
        val base = SyncBase.EMPTY.adoptingCursor(SyncCursor("${byteOrderMark}token"), null)
        assertEquals(base.cursor, SyncBaseCodec.decode(SyncBaseCodec.encode(base)).cursor)
    }

    /** `Held` is documented as the proof that its bearer holds the guard. */
    @Test
    fun `a released lock is no proof while somebody else holds the guard`() = sandbox("stale-lock") { box ->
        val file = SyncStateFile(box.locations)
        val stale = box.locations.guard.acquire(1_000)!!
        stale.close()
        val other = box.locations.guard.acquire(1_000)!!
        try {
            assertFailsWith<IllegalArgumentException> { file.write(stale, SyncState.fresh(TEST_DEVICE)) }
        } finally {
            other.close()
        }
    }

    @Test
    fun `every halt and base this build makes reads back equal`() {
        for (text in listOf("", " ", "a\u0000b", "\u2028", "e\u0301", "\uD83D\uDC4D", "\uD800", "x".repeat(5_000), "\u001F\"\\/")) {
            for (at in listOf(0.0, -0.0, 1.0, 1e300, -5e-324, 812_742_226.219845)) {
                val halt = Halt(HaltReason.MASS_DELETION, HaltDetail.of("c", mapOf("d" to text)), at)
                val state = SyncState(TEST_DEVICE, halt = halt)
                assertEquals(state, SyncStateCodec.decode(SyncStateCodec.encode(state)))
            }
        }
        val base = SyncBase.EMPTY.recording((1..5).map { testEnvelope(it) }).adoptingCursor(SyncCursor("9\u2028\"\\"), null)
        assertEquals(base, SyncBaseCodec.decode(SyncBaseCodec.encode(base)))
        assertEquals(Hlc.of(1_001, 0, TEST_DEVICE), base.envelopes.values.minOf { it.hlc })
    }
}
