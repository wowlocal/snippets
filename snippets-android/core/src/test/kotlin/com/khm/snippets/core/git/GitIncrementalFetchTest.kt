package com.khm.snippets.core.git

import com.khm.snippets.core.git.testing.GitFixture
import com.khm.snippets.core.git.testing.acceptedVersions
import com.khm.snippets.core.git.testing.benchmarkRecord
import com.khm.snippets.core.git.testing.sshTransport
import com.khm.snippets.core.git.testing.withGitFixture
import com.khm.snippets.core.sync.transport.SyncRecordVersion
import java.io.FilterInputStream
import java.io.InputStream
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Polling devices must download what changed, not the whole library again
 * (`Tests/Core/GitIncrementalFetchTests.swift`).
 */
class GitIncrementalFetchTest {
    /** Counts exchanges and the bytes the service sent. */
    private class Meter(private val inner: GitSshConnector) : GitSshConnector {
        private val received = AtomicLong()
        private val requests = AtomicInteger()

        val receivedBytes: Long get() = received.get()
        val requestCount: Int get() = requests.get()

        fun reset() {
            received.set(0)
            requests.set(0)
        }

        override suspend fun open(command: String, location: GitSshLocation): GitSshChannel {
            requests.incrementAndGet()
            val channel = inner.open(command, location)
            return object : GitSshChannel by channel {
                override val stdout: InputStream = object : FilterInputStream(channel.stdout) {
                    override fun read(): Int = super.read().also { if (it >= 0) received.incrementAndGet() }
                    override fun read(target: ByteArray, offset: Int, length: Int): Int =
                        super.read(target, offset, length).also { if (it > 0) received.addAndGet(it.toLong()) }
                }
            }
        }
    }

    @Test fun catchingUpDownloadsOnlyWhatChanged() = withGitFixture { fixture ->
        val meter = Meter(fixture.sshConnector)
        val a = fixture.sshTransport("a", meter)
        val b = fixture.sshTransport("b", meter)
        a.initializeRepository()
        val records = (0 until 200).map { benchmarkRecord(it, "r1") }
        val versions = HashMap<UUID, SyncRecordVersion>(a.submit(records, at = null).acceptedVersions())

        meter.reset()
        val full = b.fetchChanges(null)
        val fullBytes = meter.receivedBytes
        assertEquals(200, full.records.size)

        for ((round, count) in listOf(1 to 1, 2 to 20)) {
            for (offset in 0 until count) {
                val index = (if (round == 1) 100 else 150) + offset
                val id = records[index].id
                versions += a.submit(listOf(benchmarkRecord(index, "r${round + 1}", id, versions[id])), at = null).acceptedVersions()
            }
            meter.reset()
            val changes = b.fetchChanges(full.cursor)
            assertTrue(changes.records.size >= count)
            assertTrue(
                meter.receivedBytes < fullBytes / 4,
                "$count edit(s) re-downloaded ${meter.receivedBytes} of $fullBytes bytes",
            )
        }
    }

    /**
     * A poll that finds nothing new costs one request: the fetch reuses the view of the
     * branch its preflight just read. After this device pushes, it asks again.
     */
    @Test fun anIdleRoundIsOneRequestAndAPushIsNeverHiddenByReuse() = withGitFixture { fixture: GitFixture ->
        val meter = Meter(fixture.sshConnector)
        val a = fixture.sshTransport("a", meter)
        a.initializeRepository()
        val first = a.submit(listOf(benchmarkRecord(1, "r1")), at = null)
        a.preflightScope()
        val synced = a.fetchChanges(first.cursor)

        meter.reset()
        a.preflightScope()
        val idle = a.fetchChanges(synced.cursor)
        assertEquals(1, meter.requestCount)
        assertTrue(idle.records.isEmpty())

        // Preflight, then a push by this device, then the fetch: it must see the push.
        a.preflightScope()
        val pushed = a.submit(listOf(benchmarkRecord(2, "r1")), at = idle.cursor)
        val after = a.fetchChanges(idle.cursor)
        assertEquals(pushed.cursor, after.cursor)
    }
}
