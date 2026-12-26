package com.erci.link.ui

/**
 * 纯 Kotlin 二维码编码器（QR Code Model 2，Byte 模式，纠错等级 M，版本 1–10，掩膜自动择优）。
 *
 * 不引第三方扫码库（ADR §2.10.1）：配对二维码内容约 150–260 字节，版本 7–10 足够。
 * 仅做「生成」，`Canvas` 直接按模块矩阵绘制。
 */
class QrCode(val version: Int, val size: Int, private val modules: BooleanArray) {

    fun isDark(x: Int, y: Int): Boolean = modules[y * size + x]

    companion object {
        private const val ECC_M = 0b00

        /** 每个版本：ECC 每块码字数、分块数据码字数（count × 每块数据码字数）。 */
        private val VERSIONS: Map<Int, VersionSpec> = mapOf(
            1 to VersionSpec(10, listOf(1 to 16)),
            2 to VersionSpec(16, listOf(1 to 28)),
            3 to VersionSpec(26, listOf(1 to 44)),
            4 to VersionSpec(18, listOf(2 to 32)),
            5 to VersionSpec(24, listOf(2 to 43)),
            6 to VersionSpec(16, listOf(4 to 27)),
            7 to VersionSpec(18, listOf(4 to 31)),
            8 to VersionSpec(22, listOf(2 to 38, 2 to 39)),
            9 to VersionSpec(22, listOf(3 to 36, 2 to 37)),
            10 to VersionSpec(26, listOf(4 to 43, 1 to 44)),
        )

        private val ALIGNMENT_CENTERS: Map<Int, List<Int>> = mapOf(
            1 to emptyList(),
            2 to listOf(6, 18),
            3 to listOf(6, 22),
            4 to listOf(6, 26),
            5 to listOf(6, 30),
            6 to listOf(6, 34),
            7 to listOf(6, 22, 38),
            8 to listOf(6, 24, 42),
            9 to listOf(6, 26, 46),
            10 to listOf(6, 28, 50),
        )

        /** Byte 模式下某版本可容纳的字节数。 */
        fun byteCapacity(version: Int): Int {
            val spec = VERSIONS.getValue(version)
            val dataCodewords = spec.groups.sumOf { it.first * it.second }
            val countBits = if (version <= 9) 8 else 16
            return (dataCodewords * 8 - 4 - countBits) / 8
        }

        /** 按内容字节数选版本；超出上限时抛 [IllegalArgumentException]。 */
        fun encode(text: String, minVersion: Int = 1): QrCode {
            val bytes = text.toByteArray(Charsets.UTF_8)
            val version = (maxOf(1, minVersion)..10).firstOrNull { byteCapacity(it) >= bytes.size }
                ?: throw IllegalArgumentException("二维码内容过长：${bytes.size} 字节")
            return build(version, bytes)
        }

        private fun build(version: Int, bytes: ByteArray): QrCode {
            val spec = VERSIONS.getValue(version)
            val dataCodewords = buildDataCodewords(version, spec, bytes)
            val allCodewords = interleave(spec, dataCodewords)
            val size = version * 4 + 17
            val matrix = Matrix(size)
            drawFunctionPatterns(matrix, version, size)
            val mask = selectMask(matrix, allCodewords, size)
            val result = matrix.copy()
            drawCodewords(result, allCodewords, mask, size)
            drawFormatBits(result, ECC_M, mask, size)
            if (version >= 7) drawVersionBits(result, version, size)
            return QrCode(version, size, result.modules)
        }

        // ---- 数据编码 ----

        private fun buildDataCodewords(version: Int, spec: VersionSpec, bytes: ByteArray): IntArray {
            val capacityBits = spec.groups.sumOf { it.first * it.second } * 8
            val bits = BitBuffer(capacityBits)
            bits.append(0b0100, 4)
            bits.append(bytes.size, if (version <= 9) 8 else 16)
            for (b in bytes) bits.append(b.toInt() and 0xFF, 8)
            // 终止符最多 4 个 0，随后补齐到字节边界，再交替填充 0xEC / 0x11
            val remain = capacityBits - bits.size
            bits.append(0, minOf(4, remain))
            while (bits.size % 8 != 0) bits.append(0, 1)
            var pad = 0xEC
            while (bits.size < capacityBits) {
                bits.append(pad, 8)
                pad = if (pad == 0xEC) 0x11 else 0xEC
            }
            return bits.toBytes()
        }

        /** 按分块表切成数据块、逐块算 RS 校验，再按「数据列优先、块间轮转」交织。 */
        private fun interleave(spec: VersionSpec, data: IntArray): IntArray {
            val dataBlocks = mutableListOf<IntArray>()
            var offset = 0
            for ((count, perBlock) in spec.groups) {
                repeat(count) {
                    dataBlocks += data.copyOfRange(offset, offset + perBlock)
                    offset += perBlock
                }
            }
            val eccBlocks = dataBlocks.map { reedSolomon(it, spec.eccPerBlock) }

            val out = ArrayList<Int>(data.size + eccBlocks.size * spec.eccPerBlock)
            val maxData = dataBlocks.maxOf { it.size }
            for (i in 0 until maxData) {
                for (block in dataBlocks) if (i < block.size) out += block[i]
            }
            for (i in 0 until spec.eccPerBlock) {
                for (block in eccBlocks) out += block[i]
            }
            return out.toIntArray()
        }

        private val GF_EXP = IntArray(512).also { exp ->
            var x = 1
            for (i in 0 until 255) {
                exp[i] = x
                x = x shl 1
                if (x and 0x100 != 0) x = x xor 0x11D
            }
            for (i in 255 until 512) exp[i] = exp[i - 255]
        }

        private val GF_LOG = IntArray(256).also { log ->
            for (i in 0 until 255) log[GF_EXP[i]] = i
        }

        private fun gfMul(a: Int, b: Int): Int =
            if (a == 0 || b == 0) 0 else GF_EXP[GF_LOG[a] + GF_LOG[b]]

        /** 生成多项式 g(x)=∏(x-α^i)，最高次项系数固定为 1。 */
        private fun generatorPoly(degree: Int): IntArray {
            var poly = intArrayOf(1)
            for (i in 0 until degree) {
                val next = IntArray(poly.size + 1)
                for (j in poly.indices) {
                    next[j] = next[j] xor poly[j]
                    next[j + 1] = next[j + 1] xor gfMul(poly[j], GF_EXP[i])
                }
                poly = next
            }
            return poly
        }

        private fun reedSolomon(data: IntArray, eccLen: Int): IntArray {
            val gen = generatorPoly(eccLen)
            val rem = IntArray(eccLen)
            for (b in data) {
                val factor = b xor rem[0]
                System.arraycopy(rem, 1, rem, 0, eccLen - 1)
                rem[eccLen - 1] = 0
                for (i in 0 until eccLen) rem[i] = rem[i] xor gfMul(gen[i + 1], factor)
            }
            return rem
        }

        // ---- 矩阵 ----

        private fun drawFunctionPatterns(m: Matrix, version: Int, size: Int) {
            for (i in 0 until size) {
                setFunction(m, 6, i, i % 2 == 0)
                setFunction(m, i, 6, i % 2 == 0)
            }
            drawFinder(m, 3, 3, size)
            drawFinder(m, size - 4, 3, size)
            drawFinder(m, 3, size - 4, size)

            val centers = ALIGNMENT_CENTERS.getValue(version)
            for (y in centers) {
                for (x in centers) {
                    val overlapsFinder = (x == 6 && y == 6) ||
                        (x == 6 && y == size - 7) ||
                        (x == size - 7 && y == 6)
                    if (!overlapsFinder) drawAlignment(m, x, y, size)
                }
            }
            // 预留格式信息区与版本信息区（值稍后正式写入）
            for (i in 0..8) {
                setFunction(m, 8, i, false)
                setFunction(m, i, 8, false)
            }
            for (i in 0..7) setFunction(m, size - 1 - i, 8, false)
            setFunction(m, 8, size - 8, true)
            if (version >= 7) {
                for (i in 0 until 6) {
                    for (j in 0 until 3) {
                        setFunction(m, size - 11 + j, i, false)
                        setFunction(m, i, size - 11 + j, false)
                    }
                }
            }
        }

        private fun drawFinder(m: Matrix, cx: Int, cy: Int, size: Int) {
            for (dy in -4..4) {
                for (dx in -4..4) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        val dist = maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy))
                        setFunction(m, x, y, dist != 2 && dist != 4)
                    }
                }
            }
        }

        private fun drawAlignment(m: Matrix, cx: Int, cy: Int, size: Int) {
            for (dy in -2..2) {
                for (dx in -2..2) {
                    val x = cx + dx
                    val y = cy + dy
                    if (x in 0 until size && y in 0 until size) {
                        setFunction(m, x, y, maxOf(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1)
                    }
                }
            }
        }

        private fun setFunction(m: Matrix, x: Int, y: Int, dark: Boolean) {
            m.modules[y * m.size + x] = dark
            m.function[y * m.size + x] = true
        }

        private fun drawCodewords(m: Matrix, codewords: IntArray, mask: Int, size: Int) {
            var i = 0
            val totalBits = codewords.size * 8
            var right = size - 1
            while (right >= 1) {
                if (right == 6) right = 5
                val upward = ((right + 1) and 2) == 0
                for (vert in 0 until size) {
                    val y = if (upward) size - 1 - vert else vert
                    for (j in 0..1) {
                        val x = right - j
                        if (!m.function[y * size + x]) {
                            val bit = if (i < totalBits) ((codewords[i ushr 3] ushr (7 - (i and 7))) and 1) != 0 else false
                            val masked = bit xor maskBit(mask, x, y)
                            m.modules[y * size + x] = masked
                            i++
                        }
                    }
                }
                right -= 2
            }
        }

        private fun maskBit(mask: Int, x: Int, y: Int): Boolean = when (mask) {
            0 -> (x + y) % 2 == 0
            1 -> y % 2 == 0
            2 -> x % 3 == 0
            3 -> (x + y) % 3 == 0
            4 -> (x / 3 + y / 2) % 2 == 0
            5 -> (x * y) % 2 + (x * y) % 3 == 0
            6 -> ((x * y) % 2 + (x * y) % 3) % 2 == 0
            7 -> ((x + y) % 2 + (x * y) % 3) % 2 == 0
            else -> false
        }

        private fun selectMask(base: Matrix, codewords: IntArray, size: Int): Int {
            var best = 0
            var bestPenalty = Int.MAX_VALUE
            for (mask in 0..7) {
                val candidate = base.copy()
                drawCodewords(candidate, codewords, mask, size)
                drawFormatBits(candidate, ECC_M, mask, size)
                val penalty = penalty(candidate.modules, size)
                if (penalty < bestPenalty) {
                    bestPenalty = penalty
                    best = mask
                }
            }
            return best
        }

        private fun penalty(modules: BooleanArray, size: Int): Int {
            var score = 0

            fun runScore(dark: Boolean, len: Int) {
                if (len >= 5) score += 3 + (len - 5)
            }

            // N1：行/列连续同色 ≥5
            for (y in 0 until size) {
                var len = 1
                for (x in 1 until size) {
                    if (modules[y * size + x] == modules[y * size + x - 1]) len++ else {
                        runScore(modules[y * size + x - 1], len)
                        len = 1
                    }
                }
                runScore(modules[y * size + size - 1], len)
            }
            for (x in 0 until size) {
                var len = 1
                for (y in 1 until size) {
                    if (modules[y * size + x] == modules[(y - 1) * size + x]) len++ else {
                        runScore(modules[(y - 1) * size + x], len)
                        len = 1
                    }
                }
                runScore(modules[(size - 1) * size + x], len)
            }

            // N2：2×2 同色块
            for (y in 0 until size - 1) {
                for (x in 0 until size - 1) {
                    val c = modules[y * size + x]
                    if (c == modules[y * size + x + 1] &&
                        c == modules[(y + 1) * size + x] &&
                        c == modules[(y + 1) * size + x + 1]
                    ) score += 3
                }
            }

            // N3：1:1:3:1:1 且一侧有 4 个空白（两种朝向都算）
            val p1 = booleanArrayOf(true, false, true, true, true, false, true, false, false, false, false)
            val p2 = booleanArrayOf(false, false, false, false, true, false, true, true, true, false, true)
            for (y in 0 until size) {
                for (x in 0..size - 11) {
                    var m1 = true
                    var m2 = true
                    for (k in 0 until 11) {
                        val c = modules[y * size + x + k]
                        if (c != p1[k]) m1 = false
                        if (c != p2[k]) m2 = false
                    }
                    if (m1) score += 40
                    if (m2) score += 40
                }
            }
            for (x in 0 until size) {
                for (y in 0..size - 11) {
                    var m1 = true
                    var m2 = true
                    for (k in 0 until 11) {
                        val c = modules[(y + k) * size + x]
                        if (c != p1[k]) m1 = false
                        if (c != p2[k]) m2 = false
                    }
                    if (m1) score += 40
                    if (m2) score += 40
                }
            }

            // N4：暗色占比偏离 50%
            var dark = 0
            for (v in modules) if (v) dark++
            val percent = dark.toDouble() / modules.size * 100.0
            score += (kotlin.math.abs(percent - 50.0) / 5.0).toInt() * 10
            return score
        }

        private fun drawFormatBits(m: Matrix, eccBits: Int, mask: Int, size: Int) {
            val data = (eccBits shl 3) or mask
            var rem = data
            for (i in 0 until 10) rem = (rem shl 1) xor ((rem ushr 9) * 0x537)
            val bits = ((data shl 10) or rem) xor 0x5412

            fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0
            for (i in 0..5) setFunction(m, 8, i, bit(i))
            setFunction(m, 8, 7, bit(6))
            setFunction(m, 8, 8, bit(7))
            setFunction(m, 7, 8, bit(8))
            for (i in 9..14) setFunction(m, 14 - i, 8, bit(i))
            for (i in 0..7) setFunction(m, size - 1 - i, 8, bit(i))
            for (i in 8..14) setFunction(m, 8, size - 15 + i, bit(i))
            setFunction(m, 8, size - 8, true)
        }

        private fun drawVersionBits(m: Matrix, version: Int, size: Int) {
            var rem = version
            for (i in 0 until 12) rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25)
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val bit = ((bits ushr i) and 1) != 0
                val a = size - 11 + i % 3
                val b = i / 3
                setFunction(m, a, b, bit)
                setFunction(m, b, a, bit)
            }
        }

        private class VersionSpec(val eccPerBlock: Int, val groups: List<Pair<Int, Int>>) // (块数, 每块数据码字数)

        /** 可变的模块矩阵；`function` 标记「功能图样」区，写数据时跳过。 */
        private class Matrix(val size: Int) {
            val modules = BooleanArray(size * size)
            val function = BooleanArray(size * size)

            fun copy(): Matrix {
                val c = Matrix(size)
                System.arraycopy(modules, 0, c.modules, 0, modules.size)
                System.arraycopy(function, 0, c.function, 0, function.size)
                return c
            }
        }

        /** 位缓冲：MSB 先写，`size` 只记录已写位数。 */
        private class BitBuffer(capacityBits: Int) {
            private val bytes = ByteArray((capacityBits + 7) / 8)
            var size: Int = 0
                private set

            fun append(value: Int, length: Int) {
                for (i in length - 1 downTo 0) {
                    val bit = (value ushr i) and 1
                    if (bit != 0) {
                        val index = size
                        bytes[index / 8] = (bytes[index / 8].toInt() or (1 shl (7 - index % 8))).toByte()
                    }
                    size++
                }
            }

            fun toBytes(): IntArray {
                val out = IntArray((size + 7) / 8)
                for (i in out.indices) out[i] = bytes[i].toInt() and 0xFF
                return out
            }
        }
    }
}
