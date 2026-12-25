package com.khm.snippets.core.review.sync

import com.khm.snippets.core.interchange.SnippetDeepLink
import com.khm.snippets.core.io.LibraryGuard
import com.khm.snippets.core.state.FaultInjectingIo
import com.khm.snippets.core.state.testSnippet
import com.khm.snippets.core.store.LibraryPhase
import com.khm.snippets.core.store.ProcessIo
import com.khm.snippets.core.store.SnippetChanges
import com.khm.snippets.core.store.StoreFixture
import com.khm.snippets.core.store.StoreResult
import kotlinx.coroutines.runBlocking
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Attacks on the live library: received links, stamps from other software, and a disk that half works. */
class StoreAttackTest {

    private fun attack(label: String, block: suspend (StoreFixture) -> Unit) {
        val fixture = StoreFixture("attack-$label")
        try {
            runBlocking { block(fixture) }
        } finally {
            fixture.destroy()
        }
    }

    private fun <T> ok(result: StoreResult<T>): T = assertIs<StoreResult.Success<T>>(result).value

    /** A double tap on "Add". Swift mints the id when it stores, so it stores two snippets. */
    @Test
    fun `accepting one creation link twice never leaves two records with one id`() = attack("twice") { fixture ->
        val store = fixture.opened()
        val review = ok(store.reviewLink("snippets://new?name=n&content=body"))
        assertEquals(SnippetDeepLink.Kind.CREATION, review.kind)
        ok(store.acceptLink(review))
        store.acceptLink(review)
        ok(store.flush())
        val ids = fixture.disk().map { it.id }
        assertEquals(ids.distinct(), ids)
    }

    /** `updatedAt` in milliseconds, a usual mistake of hand-made exports, is the year 55 000. */
    @Test
    fun `a stamp far in the future never makes the library impossible to save`() = attack("stamp") { fixture ->
        val far = testSnippet(1).copy(updatedAt = 1.7e12)
        fixture.seed(far)
        val store = fixture.opened()
        // Another writer and the user change one body; the user's change has no newer stamp than the file's.
        fixture.seed(far.copy(content = "theirs", updatedAt = 1.8e12))
        ok(store.update(far.id, SnippetChanges(content = "mine")))
        val saved = store.flush()
        assertTrue(saved is StoreResult.Success, "$saved")
        val bodies = fixture.disk().map { it.content }
        assertTrue("mine" in bodies && "theirs" in bodies, "$bodies")
    }

    /** The rename landed, the directory was never forced: a flush may not call that saved. */
    @Test
    fun `a flush forces what an earlier write left unforced`() = attack("fence") { fixture ->
        var forced = 0
        var refuse = true
        val disk = ProcessIo()
        disk.afterWrite = { file ->
            if (file.name == "snippets.json") {
                if (refuse) throw IOException("the directory could not be forced")
                forced += 1
            }
        }
        fixture.seed(testSnippet(1))
        val store = fixture.opened(disk, StoreFixture.PATIENT)
        ok(store.update(testSnippet(1).id, SnippetChanges(content = "edited")))
        disk.afterWrite.let { original ->
            var failures = 0
            disk.afterWrite = { file ->
                if (file.name == "snippets.json" && failures++ > 0) refuse = false
                original(file)
            }
        }
        val saved = store.flush()
        assertTrue(saved !is StoreResult.Success || forced > 0, "flush reported success and nothing was forced")
    }

    /** Whatever step the disk dies at while a damaged library is set aside, the next launch must not show an empty one. */
    @Test
    fun `no crash while quarantining turns a damaged library into an empty one`() {
        for (step in 1..12) for (after in listOf(false, true)) attack("quarantine-$step-$after") { fixture ->
            fixture.damage()
            val disk = ProcessIo().apply { if (after) killAfter = step else killBefore = step }
            runCatching { fixture.opened(disk) }
            val next = fixture.opened()
            val kept = Files.list(fixture.sandbox.library.parentFile.toPath()).use { files ->
                files.filter { it.fileName.toString().startsWith("snippets.json") }.anyMatch { String(Files.readAllBytes(it)) == "{not-a-library" }
            }
            assertTrue(kept, "step $step: the unreadable bytes are gone")
            assertEquals(LibraryPhase.QUARANTINED, next.state.value.phase, "step $step after=$after")
        }
    }
}
