package com.khm.snippets.core.testing

import java.lang.management.ManagementFactory
import kotlin.test.fail

/**
 * Cost in proportion to size, for code that reads text somebody else wrote or that runs
 * while others wait.
 */
internal object Growth {

    private const val NEGLIGIBLE_MILLIS = 50.0

    /** Linear work gives 4 and quadratic work 16, before the JIT and the caches have their say. */
    private const val MAXIMUM_RATIO = 9.0
    private const val ATTEMPTS = 4

    private val threads = ManagementFactory.getThreadMXBean()

    /**
     * Fails when [run] of four times [size] costs far more than four times as much. Only the
     * CPU time of this thread counts, so other work on the machine does not; the best of a
     * few attempts decides, and a cost too small to matter passes. Choose [size] so that
     * quadratic work takes well over [NEGLIGIBLE_MILLIS] at four times it.
     */
    fun assertLinear(what: String, size: Int, run: (Int) -> Unit) {
        run(size)
        var seen = ""
        repeat(ATTEMPTS) {
            val small = cpuMillis { run(size) }
            val large = cpuMillis { run(size * 4) }
            if (large < NEGLIGIBLE_MILLIS || large < small * MAXIMUM_RATIO) return
            seen += " %.1f to %.1f ms".format(small, large)
        }
        fail("$what: four times the input costs far more than four times the time:$seen")
    }

    private fun cpuMillis(block: () -> Unit): Double = (1..2).minOf {
        val before = threads.currentThreadCpuTime
        block()
        (threads.currentThreadCpuTime - before) / 1e6
    }
}
