package com.khm.snippets.core.review.utilities

import com.khm.snippets.core.interchange.SnippetImportParser
import com.sun.management.ThreadMXBean
import org.junit.Test
import java.lang.management.ManagementFactory
import kotlin.test.assertTrue

/**
 * What an import of the largest accepted size may allocate. An Android process has 256 to
 * 512 MB; the bound here is generous: 40 bytes for each byte of the file.
 */
class HostileImportMemoryTest {

    private fun allocatedBy(block: () -> Unit): Long {
        val threads = ManagementFactory.getThreadMXBean() as ThreadMXBean
        val id = Thread.currentThread().id
        val before = threads.getThreadAllocatedBytes(id)
        block()
        return threads.getThreadAllocatedBytes(id) - before
    }

    private fun check(what: String, document: String) {
        val data = document.toByteArray()
        val allocated = allocatedBy { runCatching { SnippetImportParser.parseBounded(data) } }
        println("$what: ${data.size} bytes in, ${allocated / 1_048_576} MB allocated, ${allocated / data.size} per byte")
        assertTrue(allocated < 40L * data.size, "$what allocates ${allocated / data.size} bytes for each byte of the file")
    }

    @Test
    fun `one enormous legacy date format`() =
        check("one format", "[{\"name\":\"n\",\"text\":\"{date \\\"" + "y".repeat(2_000_000) + "\\\"}\"}]")

    @Test
    fun `an array of empty arrays`() = check("empty arrays", "[" + "[],".repeat(700_000) + "[]]")

    @Test
    fun `an object of empty keys`() = check("empty keys", "{" + "\"\":0,".repeat(400_000) + "\"\":0}")
}
