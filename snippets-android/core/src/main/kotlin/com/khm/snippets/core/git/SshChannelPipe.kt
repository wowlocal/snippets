package com.khm.snippets.core.git

import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Carries what one SSH channel receives from the connection's reader thread ([sink]) to
 * the exchange ([source]).
 *
 * `java.io.PipedInputStream` will not do: it ties a stream to the life of a thread and
 * wakes its reader once a second. Here either side ends the other at once by closing, and
 * writing after the reader has gone drops the bytes instead of failing, because an
 * exception on the reader thread would end the connection for every other channel on it.
 *
 * @param capacity how much is held for the reader.
 * @param dropsWhenFull what happens beyond that: drop the rest, or make the writer wait
 *   (which holds the host back through the connection's flow control).
 */
internal class SshChannelPipe(
    private val capacity: Int,
    private val dropsWhenFull: Boolean = false,
    private val onSinkClosed: () -> Unit = {},
) {
    private val lock = ReentrantLock()
    private val changed = lock.newCondition()
    private val chunks = ArrayDeque<ByteArray>()
    private var headOffset = 0
    private var held = 0
    private var ended = false
    private var abandoned = false

    val source: InputStream = object : InputStream() {
        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(target: ByteArray, offset: Int, length: Int): Int {
            if (length == 0) return 0
            lock.withLock {
                while (held == 0 && !ended && !abandoned) changed.awaitUninterruptibly()
                if (abandoned) throw IOException("closed")
                if (held == 0) return -1
                val first = chunks.first()
                val count = minOf(length, first.size - headOffset)
                first.copyInto(target, offset, headOffset, headOffset + count)
                headOffset += count
                held -= count
                if (headOffset == first.size) {
                    chunks.removeFirst()
                    headOffset = 0
                }
                changed.signalAll()
                return count
            }
        }

        override fun close() = lock.withLock {
            abandoned = true
            chunks.clear()
            held = 0
            changed.signalAll()
        }
    }

    val sink: OutputStream = object : OutputStream() {
        override fun write(value: Int) = write(byteArrayOf(value.toByte()), 0, 1)

        override fun write(bytes: ByteArray, offset: Int, length: Int) = lock.withLock {
            if (!dropsWhenFull) while (held >= capacity && !ended && !abandoned) changed.awaitUninterruptibly()
            val count = if (dropsWhenFull) minOf(length, capacity - held) else length
            if (count > 0 && !ended && !abandoned) {
                chunks.addLast(bytes.copyOfRange(offset, offset + count))
                held += count
                changed.signalAll()
            }
        }

        override fun close() {
            val first = lock.withLock {
                val first = !ended
                ended = true
                changed.signalAll()
                first
            }
            if (first) onSinkClosed()
        }
    }
}
