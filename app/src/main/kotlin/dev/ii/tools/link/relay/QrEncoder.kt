package dev.ii.tools.link.relay

import android.graphics.Bitmap
import android.graphics.Color

/**
 * Compact, dependency-free QR Code encoder (ISO/IEC 18004, Byte mode, ECC Level L, Versions 1–14).
 * Supports payloads up to ~458 UTF-8 bytes — plenty for `iilink://pair?v=1&…` URIs (~160–240 bytes).
 */
internal object QrEncoder {
    data class Matrix(val size: Int, val dark: BooleanArray) {
        operator fun get(x: Int, y: Int): Boolean = dark[y * size + x]

        fun toBitmap(modulePx: Int = 10, quietModules: Int = 4, fg: Int = Color.BLACK, bg: Int = Color.WHITE): Bitmap {
            val total = (size + quietModules * 2) * modulePx
            val pixels = IntArray(total * total) { bg }
            for (y in 0 until size) {
                for (x in 0 until size) {
                    if (!get(x, y)) continue
                    val px0 = (x + quietModules) * modulePx
                    val py0 = (y + quietModules) * modulePx
                    for (dy in 0 until modulePx) {
                        val row = (py0 + dy) * total + px0
                        for (dx in 0 until modulePx) pixels[row + dx] = fg
                    }
                }
            }
            return Bitmap.createBitmap(pixels, total, total, Bitmap.Config.ARGB_8888)
        }
    }

    // ECC Level L parameters for Versions 1..14: (totalCodewords, ecPerBlock, numBlocksGroup1, dataPerBlockGroup1, numBlocksGroup2)
    private data class Spec(val total: Int, val ecPerBlock: Int, val g1Blocks: Int, val g1Data: Int, val g2Blocks: Int = 0) {
        val dataCodewords: Int get() = g1Blocks * g1Data + g2Blocks * (g1Data + 1)
    }

    private val SPECS = arrayOf(
        Spec(26, 7, 1, 19),        // v1
        Spec(44, 10, 1, 34),       // v2
        Spec(70, 15, 1, 55),       // v3
        Spec(100, 20, 1, 80),      // v4
        Spec(134, 26, 1, 108),     // v5
        Spec(172, 18, 2, 68),      // v6
        Spec(196, 20, 2, 78),      // v7
        Spec(242, 24, 2, 97),      // v8
        Spec(292, 30, 2, 116),     // v9
        Spec(346, 18, 2, 68, 2),   // v10
        Spec(404, 20, 4, 81),      // v11
        Spec(466, 24, 2, 92, 2),   // v12
        Spec(532, 26, 4, 107),     // v13
        Spec(581, 30, 3, 115, 1),  // v14
    )

    private val ALIGN_POSITIONS = arrayOf(
        intArrayOf(),                     // v1
        intArrayOf(6, 18),                // v2
        intArrayOf(6, 22),                // v3
        intArrayOf(6, 26),                // v4
        intArrayOf(6, 30),                // v5
        intArrayOf(6, 34),                // v6
        intArrayOf(6, 22, 38),            // v7
        intArrayOf(6, 24, 42),            // v8
        intArrayOf(6, 26, 46),            // v9
        intArrayOf(6, 28, 50),            // v10
        intArrayOf(6, 30, 54),            // v11
        intArrayOf(6, 32, 58),            // v12
        intArrayOf(6, 34, 62),            // v13
        intArrayOf(6, 26, 46, 66),        // v14
    )

    // Precomputed 15-bit format strings for ECC Level L (01) and masks 0..7 (with BCH + XOR 0x5412).
    private val FORMAT_L = intArrayOf(
        0x77c4, 0x72f3, 0x7daa, 0x789d, 0x662f, 0x6318, 0x6c41, 0x6976,
    )

    // Precomputed 18-bit version info for versions 7..14.
    private val VERSION_INFO = intArrayOf(
        0x07c94, 0x085bc, 0x09a99, 0x0a4d3, 0x0bbf6, 0x0c762, 0x0d847, 0x0e60d,
    )

    fun encode(text: String): Matrix {
        val bytes = text.toByteArray(Charsets.UTF_8)
        val version = pickVersion(bytes.size)
        val spec = SPECS[version - 1]
        val codewords = buildCodewords(bytes, version, spec)
        val size = 17 + version * 4
        val func = BooleanArray(size * size)
        val base = BooleanArray(size * size)

        drawFunctionPatterns(version, size, base, func)
        placeData(size, base, func, codewords)

        var bestMask = 0
        var bestScore = Int.MAX_VALUE
        var bestGrid = base
        for (mask in 0..7) {
            val grid = base.copyOf()
            applyMask(size, grid, func, mask)
            drawFormatBits(size, grid, mask)
            val score = penaltyScore(size, grid)
            if (score < bestScore) {
                bestScore = score
                bestMask = mask
                bestGrid = grid
            }
        }
        return Matrix(size, bestGrid)
    }

    private fun pickVersion(byteLen: Int): Int {
        for (v in 1..SPECS.size) {
            val countBits = if (v <= 9) 8 else 16
            val neededBits = 4 + countBits + byteLen * 8
            if (neededBits <= SPECS[v - 1].dataCodewords * 8) return v
        }
        error("Payload too large for QR v1..${SPECS.size}: $byteLen bytes")
    }

    private fun buildCodewords(data: ByteArray, version: Int, spec: Spec): ByteArray {
        val bits = ArrayList<Boolean>(spec.dataCodewords * 8)
        fun push(value: Int, width: Int) {
            for (i in width - 1 downTo 0) bits.add(((value ushr i) and 1) != 0)
        }
        push(0b0100, 4) // Byte mode
        push(data.size, if (version <= 9) 8 else 16)
        for (b in data) push(b.toInt() and 0xff, 8)
        val capBits = spec.dataCodewords * 8
        val term = minOf(4, capBits - bits.size)
        push(0, term)
        while (bits.size % 8 != 0) bits.add(false)
        val pad = intArrayOf(0xEC, 0x11)
        var p = 0
        while (bits.size < capBits) {
            push(pad[p and 1], 8)
            p++
        }
        val raw = ByteArray(spec.dataCodewords) { i ->
            var v = 0
            for (b in 0 until 8) v = (v shl 1) or if (bits[i * 8 + b]) 1 else 0
            v.toByte()
        }

        // Split into RS blocks and interleave.
        val blocks = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        val ecs = ArrayList<ByteArray>(spec.g1Blocks + spec.g2Blocks)
        var off = 0
        val gen = rsGenerator(spec.ecPerBlock)
        repeat(spec.g1Blocks) {
            val blk = raw.copyOfRange(off, off + spec.g1Data)
            off += spec.g1Data
            blocks.add(blk)
            ecs.add(rsCompute(blk, gen))
        }
        repeat(spec.g2Blocks) {
            val blk = raw.copyOfRange(off, off + spec.g1Data + 1)
            off += spec.g1Data + 1
            blocks.add(blk)
            ecs.add(rsCompute(blk, gen))
        }

        val out = ByteArray(spec.total)
        var pos = 0
        val maxData = if (spec.g2Blocks > 0) spec.g1Data + 1 else spec.g1Data
        for (i in 0 until maxData) {
            for (blk in blocks) if (i < blk.size) out[pos++] = blk[i]
        }
        for (i in 0 until spec.ecPerBlock) {
            for (ec in ecs) out[pos++] = ec[i]
        }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int {
        var x = a
        var y = b
        var r = 0
        repeat(8) {
            if ((y and 1) != 0) r = r xor x
            val hi = (x and 0x80) != 0
            x = (x shl 1) and 0xff
            if (hi) x = x xor 0x1d
            y = y ushr 1
        }
        return r
    }

    private fun rsGenerator(degree: Int): IntArray {
        val poly = IntArray(degree)
        poly[degree - 1] = 1
        var root = 1
        repeat(degree) {
            for (j in 0 until degree) {
                poly[j] = gfMul(poly[j], root)
                if (j + 1 < degree) poly[j] = poly[j] xor poly[j + 1]
            }
            root = gfMul(root, 2)
        }
        return poly
    }

    private fun rsCompute(data: ByteArray, gen: IntArray): ByteArray {
        val ec = IntArray(gen.size)
        for (b in data) {
            val factor = (b.toInt() and 0xff) xor ec[0]
            System.arraycopy(ec, 1, ec, 0, ec.size - 1)
            ec[ec.size - 1] = 0
            for (i in gen.indices) ec[i] = ec[i] xor gfMul(gen[i], factor)
        }
        return ByteArray(ec.size) { ec[it].toByte() }
    }

    private fun drawFunctionPatterns(version: Int, size: Int, grid: BooleanArray, func: BooleanArray) {
        fun setFunc(x: Int, y: Int, dark: Boolean) {
            if (x in 0 until size && y in 0 until size) {
                grid[y * size + x] = dark
                func[y * size + x] = true
            }
        }
        // Timing patterns
        for (i in 0 until size) {
            setFunc(6, i, i % 2 == 0)
            setFunc(i, 6, i % 2 == 0)
        }
        // Finder patterns + separators
        fun finder(cx: Int, cy: Int) {
            for (dy in -4..4) for (dx in -4..4) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(cx + dx, cy + dy, dist != 2 && dist != 4)
            }
        }
        finder(3, 3)
        finder(size - 4, 3)
        finder(3, size - 4)

        // Alignment patterns
        val pos = ALIGN_POSITIONS[version - 1]
        for (cy in pos) for (cx in pos) {
            if ((cx == 6 && cy == 6) || (cx == 6 && cy == size - 7) || (cx == size - 7 && cy == 6)) continue
            for (dy in -2..2) for (dx in -2..2) {
                val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                setFunc(cx + dx, cy + dy, dist != 1)
            }
        }

        // Reserve format info areas + dark module
        for (i in 0..8) {
            if (i != 6) {
                setFunc(8, i, false)
                setFunc(i, 8, false)
            }
        }
        for (i in 0 until 8) setFunc(size - 1 - i, 8, false)
        for (i in 0 until 7) setFunc(8, size - 1 - i, false)
        setFunc(8, size - 8, true)

        // Version info (v7+)
        if (version >= 7) {
            val bits = VERSION_INFO[version - 7]
            for (i in 0 until 18) {
                val dark = ((bits ushr i) and 1) != 0
                val a = size - 11 + i % 3
                val b = i / 3
                setFunc(a, b, dark)
                setFunc(b, a, dark)
            }
        }
    }

    private fun drawFormatBits(size: Int, grid: BooleanArray, mask: Int) {
        val bits = FORMAT_L[mask]
        fun bit(i: Int) = ((bits ushr i) and 1) != 0
        for (i in 0..5) grid[i * size + 8] = bit(i)
        grid[7 * size + 8] = bit(6)
        grid[8 * size + 8] = bit(7)
        grid[8 * size + 7] = bit(8)
        for (i in 9..14) grid[8 * size + (14 - i)] = bit(i)
        for (i in 0..7) grid[8 * size + (size - 1 - i)] = bit(i)
        for (i in 8..14) grid[(size - 15 + i) * size + 8] = bit(i)
    }

    private fun placeData(size: Int, grid: BooleanArray, func: BooleanArray, codewords: ByteArray) {
        var bitIdx = 0
        val totalBits = codewords.size * 8
        var x = size - 1
        var upward = true
        while (x >= 1) {
            if (x == 6) x--
            for (step in 0 until size) {
                val y = if (upward) size - 1 - step else step
                for (dx in 0..1) {
                    val col = x - dx
                    val idx = y * size + col
                    if (!func[idx]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3].toInt() ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else {
                            false
                        }
                        grid[idx] = dark
                        bitIdx++
                    }
                }
            }
            upward = !upward
            x -= 2
        }
    }

    private fun applyMask(size: Int, grid: BooleanArray, func: BooleanArray, mask: Int) {
        for (y in 0 until size) {
            for (x in 0 until size) {
                val idx = y * size + x
                if (func[idx]) continue
                val invert = when (mask) {
                    0 -> (x + y) % 2 == 0
                    1 -> y % 2 == 0
                    2 -> x % 3 == 0
                    3 -> (x + y) % 3 == 0
                    4 -> (x / 3 + y / 2) % 2 == 0
                    5 -> (x * y) % 2 + (x * y) % 3 == 0
                    6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
                    else -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
                }
                if (invert) grid[idx] = !grid[idx]
            }
        }
    }

    private fun penaltyScore(size: Int, grid: BooleanArray): Int {
        var score = 0
        // Rule 1: runs of 5+ same color in rows and columns
        for (y in 0 until size) {
            var run = 1
            for (x in 1 until size) {
                if (grid[y * size + x] == grid[y * size + x - 1]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score++
                } else {
                    run = 1
                }
            }
        }
        for (x in 0 until size) {
            var run = 1
            for (y in 1 until size) {
                if (grid[y * size + x] == grid[(y - 1) * size + x]) {
                    run++
                    if (run == 5) score += 3 else if (run > 5) score++
                } else {
                    run = 1
                }
            }
        }
        // Rule 2: 2x2 blocks
        for (y in 0 until size - 1) {
            for (x in 0 until size - 1) {
                val c = grid[y * size + x]
                if (c == grid[y * size + x + 1] && c == grid[(y + 1) * size + x] && c == grid[(y + 1) * size + x + 1]) {
                    score += 3
                }
            }
        }
        return score
    }
}
