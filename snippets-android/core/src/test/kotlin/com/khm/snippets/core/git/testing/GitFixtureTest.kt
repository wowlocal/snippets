package com.khm.snippets.core.git.testing

import java.io.File
import java.security.MessageDigest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlinx.coroutines.delay

class GitFixtureTest {
    /** Two loose objects in `objects/17` are what makes `git maintenance --auto` pack a repository. */
    @Test fun gitPacksNothingBehindTheBackOfATest() = withGitFixture { fixture ->
        generateSequence(0) { it + 1 }.map { "body $it".toByteArray() }.filter { objectId(it).startsWith("17") }.take(3)
            .forEach { fixture.bareGit("hash-object", "-w", "--stdin", input = it) }
        val objects = File(fixture.bare, "objects/17")
        assertEquals(3, objects.list().orEmpty().size)
        fixture.commitAsAnotherWriter { File(it, "a").writeText("a") }
        repeat(20) {
            assertEquals(3, objects.list().orEmpty().size)
            delay(100)
        }
    }

    private fun objectId(blob: ByteArray): String =
        MessageDigest.getInstance("SHA-1").digest("blob ${blob.size}\u0000".toByteArray() + blob).joinToString("") { "%02x".format(it) }
}
