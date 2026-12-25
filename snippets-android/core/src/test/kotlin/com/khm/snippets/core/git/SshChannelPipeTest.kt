package com.khm.snippets.core.git

import java.io.IOException
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SshChannelPipeTest {
    @Test fun bytesArriveInOrderHoweverTheyAreCut() {
        val pipe = SshChannelPipe(capacity = 1_000)
        val sent = Random(3).nextBytes(200_000)
        thread(isDaemon = true) {
            var offset = 0
            while (offset < sent.size) {
                val count = minOf(1 + Random.nextInt(3_000), sent.size - offset)
                pipe.sink.write(sent, offset, count)
                offset += count
            }
            pipe.sink.close()
        }
        assertContentEquals(sent, pipe.source.readBytes())
        assertEquals(-1, pipe.source.read())
    }

    /** What the reader has given up never blocks, or fails, the thread that serves every channel. */
    @Test fun aWriterIsReleasedWhenTheReaderLeaves() {
        val pipe = SshChannelPipe(capacity = 10)
        val written = CompletableFuture<Unit>()
        thread(isDaemon = true) {
            repeat(5) { pipe.sink.write(ByteArray(100)) }
            written.complete(Unit)
        }
        Thread.sleep(50)
        assertFalse(written.isDone, "the writer waits for the reader")
        pipe.source.close()
        written.get(2, TimeUnit.SECONDS)
        assertFailsWith<IOException> { pipe.source.read() }
    }

    @Test fun aReaderIsReleasedWhenTheChannelEndsOrIsClosed() {
        for (end in listOf<(SshChannelPipe) -> Unit>({ it.sink.close() }, { it.source.close() })) {
            val pipe = SshChannelPipe(capacity = 10)
            val read = CompletableFuture<Result<Int>>()
            thread(isDaemon = true) { read.complete(runCatching { pipe.source.read() }) }
            Thread.sleep(50)
            end(pipe)
            assertTrue(read.get(2, TimeUnit.SECONDS).getOrDefault(-1) == -1)
        }
    }

    @Test fun diagnosticsBeyondTheLimitAreDropped() {
        var closed = 0
        val pipe = SshChannelPipe(capacity = 10, dropsWhenFull = true) { closed += 1 }
        repeat(3) { pipe.sink.write("abcdefgh".toByteArray()) }
        pipe.sink.close()
        pipe.sink.close()
        assertEquals(1, closed)
        assertEquals("abcdefghab", pipe.source.readBytes().decodeToString())
    }
}
