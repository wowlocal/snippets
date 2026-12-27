package com.khm.snippets.android.ui.model

import androidx.compose.runtime.Immutable

/**
 * A QR code (ISO/IEC 18004): bytes, error correction level M, the smallest version that fits. Pure,
 * and only what the app shows: a request or a recovery kit, never more than a few hundred characters.
 *
 * @param size Modules on a side, without the quiet zone.
 */
@Immutable
class QrCode private constructor(val size: Int, private val dark: BooleanArray) {
    fun isDark(x: Int, y: Int): Boolean = dark[y * size + x]

    /** What it says is a secret. */
    override fun toString(): String = "QrCode($size)"

    companion object {
        /** Around the code, or no scanner finds it. */
        const val QUIET_ZONE = 4

        /** @throws IllegalArgumentException for more than 2,331 bytes. */
        fun of(text: String): QrCode {
            val data = text.toByteArray(Charsets.UTF_8)
            val version = requireNotNull((1..40).firstOrNull { headerBits(it) + data.size * 8 <= dataCodewords(it) * 8 }) { "too long for a QR code" }
            val drawing = Drawing(version)
            drawing.drawCodewords(withErrorCorrection(codewords(data, version), version))
            return QrCode(drawing.size, drawing.bestMasked())
        }

        private val ERROR_CODEWORDS = intArrayOf(
            10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26,
            26, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28, 28,
        )
        private val BLOCKS = intArrayOf(
            1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16,
            17, 17, 18, 20, 21, 23, 25, 26, 28, 29, 31, 33, 35, 37, 38, 40, 43, 45, 47, 49,
        )

        private fun headerBits(version: Int): Int = 4 + if (version < 10) 8 else 16

        /** Modules that are neither patterns nor information about the code. */
        private fun rawModules(version: Int): Int {
            var modules = (16 * version + 128) * version + 64
            if (version >= 2) {
                val alignments = version / 7 + 2
                modules -= (25 * alignments - 10) * alignments - 55
                if (version >= 7) modules -= 36
            }
            return modules
        }

        private fun dataCodewords(version: Int): Int = rawModules(version) / 8 - ERROR_CODEWORDS[version - 1] * BLOCKS[version - 1]

        private fun codewords(data: ByteArray, version: Int): IntArray {
            val words = IntArray(dataCodewords(version))
            var bits = 0
            fun append(value: Int, count: Int) {
                for (bit in count - 1 downTo 0) {
                    if (value ushr bit and 1 == 1) words[bits / 8] = words[bits / 8] or (0x80 ushr bits % 8)
                    bits += 1
                }
            }
            append(BYTE_MODE, 4)
            append(data.size, headerBits(version) - 4)
            for (byte in data) append(byte.toInt() and 0xff, 8)
            // Four zeros end the data where there is room for them, and zeros fill the last codeword.
            var next = (minOf(bits + 4, words.size * 8) + 7) / 8
            var padding = 0xEC
            while (next < words.size) {
                words[next++] = padding
                padding = padding xor 0xEC xor 0x11
            }
            return words
        }

        /** Every block gets its own error correction; then the codewords of all blocks take turns. */
        private fun withErrorCorrection(data: IntArray, version: Int): IntArray {
            val blockCount = BLOCKS[version - 1]
            val errorLength = ERROR_CODEWORDS[version - 1]
            val total = rawModules(version) / 8
            val shortBlocks = blockCount - total % blockCount
            val shortLength = total / blockCount - errorLength
            val divisor = ReedSolomon.divisor(errorLength)
            var start = 0
            val blocks = List(blockCount) { index ->
                val length = shortLength + if (index < shortBlocks) 0 else 1
                val block = data.copyOfRange(start, start + length)
                start += length
                block to ReedSolomon.remainder(block, divisor)
            }
            val result = IntArray(total)
            var at = 0
            for (index in 0..shortLength) for ((block, _) in blocks) if (index < block.size) result[at++] = block[index]
            for (index in 0 until errorLength) for ((_, error) in blocks) result[at++] = error[index]
            return result
        }

        private const val BYTE_MODE = 0b0100
    }

    private object ReedSolomon {
        fun multiply(x: Int, y: Int): Int {
            var product = 0
            for (bit in 7 downTo 0) {
                product = product shl 1 xor (product ushr 7) * 0x11D
                product = product xor (y ushr bit and 1) * x
            }
            return product
        }

        fun divisor(degree: Int): IntArray {
            val result = IntArray(degree)
            result[degree - 1] = 1
            var root = 1
            repeat(degree) {
                for (index in result.indices) {
                    result[index] = multiply(result[index], root) xor if (index + 1 < degree) result[index + 1] else 0
                }
                root = multiply(root, 2)
            }
            return result
        }

        fun remainder(data: IntArray, divisor: IntArray): IntArray {
            val result = IntArray(divisor.size)
            for (word in data) {
                val factor = word xor result[0]
                result.copyInto(result, 0, 1)
                result[result.lastIndex] = 0
                for (index in result.indices) result[index] = result[index] xor multiply(divisor[index], factor)
            }
            return result
        }
    }

    private class Drawing(private val version: Int) {
        val size = version * 4 + 17
        private val dark = BooleanArray(size * size)
        private val isFunction = BooleanArray(size * size)

        private fun set(x: Int, y: Int, isDark: Boolean) {
            dark[y * size + x] = isDark
            isFunction[y * size + x] = true
        }

        init {
            for (index in 0 until size) {
                set(6, index, index % 2 == 0)
                set(index, 6, index % 2 == 0)
            }
            drawFinder(3, 3)
            drawFinder(size - 4, 3)
            drawFinder(3, size - 4)
            val positions = alignmentPositions()
            val last = positions.lastIndex
            for (row in positions.indices) {
                for (column in positions.indices) {
                    val isFinder = row == 0 && column == 0 || row == 0 && column == last || row == last && column == 0
                    if (!isFinder) drawAlignment(positions[column], positions[row])
                }
            }
            // Reserves the place; the mask is not known yet.
            drawFormat(0)
            drawVersion()
        }

        private fun alignmentPositions(): List<Int> {
            if (version == 1) return emptyList()
            val count = version / 7 + 2
            val step = (version * 8 + count * 3 + 5) / (count * 4 - 4) * 2
            return listOf(6) + (count - 2 downTo 0).map { size - 7 - it * step }
        }

        private fun drawFinder(centreX: Int, centreY: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = centreX + dx
                    val y = centreY + dy
                    val ring = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                    if (x in 0 until size && y in 0 until size) set(x, y, ring != 2 && ring != 4)
                }
            }
        }

        private fun drawAlignment(centreX: Int, centreY: Int) {
            for (dy in -2..2) for (dx in -2..2) set(centreX + dx, centreY + dy, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
        }

        /** Level M is `00`, so the format is the mask alone. */
        private fun drawFormat(mask: Int) {
            var remainder = mask
            repeat(10) { remainder = remainder shl 1 xor (remainder ushr 9) * 0x537 }
            val bits = (mask shl 10 or remainder) xor 0x5412
            fun bit(index: Int) = bits ushr index and 1 == 1
            for (index in 0..5) set(8, index, bit(index))
            set(8, 7, bit(6))
            set(8, 8, bit(7))
            set(7, 8, bit(8))
            for (index in 9..14) set(14 - index, 8, bit(index))
            for (index in 0..7) set(size - 1 - index, 8, bit(index))
            for (index in 8..14) set(8, size - 15 + index, bit(index))
            set(8, size - 8, true)
        }

        private fun drawVersion() {
            if (version < 7) return
            var remainder = version
            repeat(12) { remainder = remainder shl 1 xor (remainder ushr 11) * 0x1F25 }
            val bits = version shl 12 or remainder
            for (index in 0 until 18) {
                val isDark = bits ushr index and 1 == 1
                val a = size - 11 + index % 3
                set(a, index / 3, isDark)
                set(index / 3, a, isDark)
            }
        }

        /** In pairs of columns from the right, up and down in turn, around everything that is drawn already. */
        fun drawCodewords(words: IntArray) {
            var bit = 0
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                for (step in 0 until size) {
                    for (column in 0..1) {
                        val x = right - column
                        val isUpward = right + 1 and 2 == 0
                        val y = if (isUpward) size - 1 - step else step
                        if (!isFunction[y * size + x] && bit < words.size * 8) {
                            dark[y * size + x] = words[bit ushr 3] ushr (7 - (bit and 7)) and 1 == 1
                            bit += 1
                        }
                    }
                }
                right -= 2
            }
        }

        fun bestMasked(): BooleanArray = (0..7).map(::masked).minBy(::penalty)

        private fun masked(mask: Int): BooleanArray {
            drawFormat(mask)
            return BooleanArray(dark.size) { index ->
                val x = index % size
                val y = index / size
                val isInverted = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> x * y % 2 + x * y % 3 == 0
                    6 -> (x * y % 2 + x * y % 3) % 2 == 0
                    else -> ((x + y) % 2 + x * y % 3) % 2 == 0
                }
                dark[index] != (isInverted && !isFunction[index])
            }
        }

        /** What makes a code hard to read (§7.8.3): long runs, blocks, shapes like a finder, too much of one colour. */
        private fun penalty(modules: BooleanArray): Int {
            var points = 0
            for (line in 0 until size) {
                points += linePenalty(BooleanArray(size) { modules[line * size + it] })
                points += linePenalty(BooleanArray(size) { modules[it * size + line] })
            }
            for (y in 0 until size - 1) {
                for (x in 0 until size - 1) {
                    val colour = modules[y * size + x]
                    val isBlock = colour == modules[y * size + x + 1] && colour == modules[(y + 1) * size + x] && colour == modules[(y + 1) * size + x + 1]
                    if (isBlock) points += 3
                }
            }
            val percent = modules.count { it } * 100 / modules.size
            return points + kotlin.math.abs(percent - 50) / 5 * 10
        }

        private fun linePenalty(line: BooleanArray): Int {
            var points = 0
            var run = 0
            for (index in line.indices) {
                run = if (index > 0 && line[index] == line[index - 1]) run + 1 else 1
                points += if (run == 5) 3 else if (run > 5) 1 else 0
            }
            for (start in 0..line.size - FINDER_LIKE.size) {
                if (FINDER_LIKE.indices.all { line[start + it] == FINDER_LIKE[it] }) points += 40
                if (FINDER_LIKE.indices.all { line[start + it] == FINDER_LIKE[FINDER_LIKE.lastIndex - it] }) points += 40
            }
            return points
        }

        private companion object {
            val FINDER_LIKE = "10111010000".map { it == '1' }
        }
    }
}
