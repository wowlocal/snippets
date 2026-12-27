package com.khm.snippets.android.ui.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.security.MessageDigest

/**
 * The expected codes were read back by the detector of macOS (Vision): the text was the same, and
 * version, level M and mask were what they should be.
 */
class QrCodeTest {
    @Test
    fun theSmallestCode() {
        val expected = """
            #######..#..#.#######
            #.....#...#.#.#.....#
            #.###.#.##..#.#.###.#
            #.###.#.#####.#.###.#
            #.###.#.#.#.#.#.###.#
            #.....#.#.##..#.....#
            #######.#.#.#.#######
            ........##...........
            #.#####..#.#..#####..
            #..##....######..#...
            #..##.#.#.#.#.##.....
            .##.##.#.######..#.##
            #.#..##.##..#..#..#.#
            ........#...#..#..###
            #######..###.#..####.
            #.....#.#.#....##.##.
            #.###.#.#.##.#..###..
            #.###.#.#..####..#...
            #.###.#.###.#.##.....
            #.....#....####..#...
            #######.##..#..#..##.
        """.trimIndent()
        assertEquals(expected, rows(QrCode.of("{")))
    }

    /** Of every kind: with and without alignment and version patterns, one and several blocks, short and long lengths. */
    @Test
    fun codesThatWereReadBack() {
        val verified = listOf(
            Triple(1, 1, "a0d40801c92a8cbef3a0ae9e986d0dacdf197fc6883dd2aed293990d1e75ee0c"),
            Triple(14, 1, "b93e7336a004aaf4c5d928d137ecef0f25d2eb7e7d7a30abb0518fb69ec8d4ae"),
            Triple(15, 2, "58fac3085ffd8cb080e2c5882bfa19246ba597b6bf94e7fdb4b1af073ba548e1"),
            Triple(61, 4, "720cfc1a522f2a7f0e88a6aa51c415a5a80fc317e003000a9ce3031c31ad4ba4"),
            Triple(122, 7, "774617e15b8fd78af1329ba643d6f87513a27d36eb897237389c5270f4199963"),
            Triple(123, 8, "7ae35e02bd4dd8e1ca69b859cf9d5e61b939df92cf73620c8fa7e72f190a5789"),
            Triple(181, 10, "7464ecf949b2969dfd7630f574ae49cd7ec4720103e341c1becff2d9cd63bb27"),
            Triple(251, 11, "e9b6fdaab17ae55ae38e74b7d8da57f517f39d6ec20095a8a11272ec39dfb8e5"),
            Triple(412, 15, "0570924b81ae48ba1a11f94a2added0379932ae54e58ac900060f0838c085611"),
            Triple(700, 21, "4852aa6aee3adaa554cacef088ec6fb48aeb4e3ac1b51fcf1879d6dd03e8cf29"),
            Triple(1500, 32, "6a9bdec3059e7335b93b6bd7ee38074166f0eeb0ad76db90e5abd5fb740baaaa"),
            Triple(2331, 40, "f41ecd5f2232a187cef3e2cff49f9c1b24598a02c9ffc6d32b4d3bdb6029d5c3"),
        )
        for ((length, version, digest) in verified) {
            val code = QrCode.of(sample(length))
            assertEquals("version for $length", version * 4 + 17, code.size)
            assertEquals("code for $length", digest, sha256(rows(code)))
        }
    }

    @Test
    fun whatDoesNotFitIsRefused() {
        QrCode.of("x".repeat(2_331))
        assertThrows(IllegalArgumentException::class.java) { QrCode.of("x".repeat(2_332)) }
    }

    @Test
    fun itDoesNotSayWhatIsInIt() {
        assertEquals("QrCode(21)", QrCode.of("a secret").toString())
    }

    private fun sample(length: Int): String {
        val text = "{\"schemaVersion\":2,\"kind\":\"snippets-pairing\",\"n\":\"abcDEF_-0189\"} "
        return String(CharArray(length) { text[it % text.length] })
    }

    private fun rows(code: QrCode): String =
        (0 until code.size).joinToString("\n") { y -> (0 until code.size).joinToString("") { x -> if (code.isDark(x, y)) "#" else "." } }

    private fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }
}
