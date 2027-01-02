package cc.dicore.caros.lan

/**
 * 纯 Kotlin 零依赖标准 QR Code (ISO/IEC 18004 Byte Mode, Version 1~6, ECC-L/M) Reed-Solomon 矩阵编码与内联 `<svg>` 生成器。
 *
 * 设计目标：
 * - **零第三方库**：彻底免除数 MB 的 ZXing 依赖，严守双架构签名 Release APK `<= 8.50 MB` 体积红线；
 * - **真机相机 100% 标准兼容**：严格遵循 ISO/IEC 18004 GF(256) 本原多项式 `0x11D`、BCH(15,5) 格式掩码 `0x5412` 与 8 套掩码惩罚评分优选。
 */
object QrSvgGenerator {

    /** 单版本规格参数：(版本号, 数据码字总数, 每块纠错码字数, RS 分块数)。 */
    private data class VersionSpec(
        val version: Int,
        val totalDataBytes: Int,
        val ecBytesPerBlock: Int,
        val numBlocks: Int
    ) {
        val dimension: Int get() = 17 + version * 4
        val maxPayloadBytes: Int get() = totalDataBytes - 2 // 4-bit ByteMode + 8-bit Length + 4-bit Terminator
    }

    // ISO/IEC 18004 Table 9 — ECC Level M（15% 纠错能力，优先选用）
    private val SPECS_ECC_M = arrayOf(
        VersionSpec(1, 16, 10, 1),
        VersionSpec(2, 28, 16, 1),
        VersionSpec(3, 44, 26, 1),
        VersionSpec(4, 64, 18, 2),
        VersionSpec(5, 86, 24, 2),
        VersionSpec(6, 108, 16, 4)
    )

    // ISO/IEC 18004 Table 9 — ECC Level L（7% 纠错能力，长 URL 扩展兜底至 134 字节）
    private val SPECS_ECC_L = arrayOf(
        VersionSpec(1, 19, 7, 1),
        VersionSpec(2, 34, 10, 1),
        VersionSpec(3, 55, 15, 1),
        VersionSpec(4, 80, 20, 1),
        VersionSpec(5, 108, 26, 1),
        VersionSpec(6, 136, 18, 2)
    )

    private val ALIGNMENT_POSITIONS = arrayOf(
        intArrayOf(),
        intArrayOf(),
        intArrayOf(6, 18),
        intArrayOf(6, 22),
        intArrayOf(6, 26),
        intArrayOf(6, 30),
        intArrayOf(6, 34)
    )

    private val gfExp = IntArray(512)
    private val gfLog = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            gfExp[i] = x
            gfLog[x] = i
            x = x shl 1
            if ((x and 0x100) != 0) x = x xor 0x11D
        }
        for (i in 255 until 512) {
            gfExp[i] = gfExp[i - 255]
        }
    }

    /**
     * 将 UTF-8 文本编码为布尔模块矩阵（`true` = 深色模块，`false` = 浅色模块）。
     */
    fun encodeToMatrix(content: String, preferEccM: Boolean = true): Array<BooleanArray> {
        val utf8 = content.toByteArray(Charsets.UTF_8)
        require(utf8.isNotEmpty() && utf8.size <= 134) {
            "二维码载荷长度须在 1..134 字节之间（当前 ${utf8.size} 字节）"
        }
        val (spec, eccFormatBits) = selectVersionSpec(utf8.size, preferEccM)
        val dataCodewords = buildByteModeDataCodewords(utf8, spec.totalDataBytes)
        val finalCodewords = interleaveDataAndRsEc(dataCodewords, spec)

        val size = spec.dimension
        val modules = Array(size) { BooleanArray(size) }
        val isFunction = Array(size) { BooleanArray(size) }

        drawFunctionPatterns(spec.version, modules, isFunction)
        placeCodewordsZigZag(finalCodewords, modules, isFunction)

        var bestMask = 0
        var lowestPenalty = Int.MAX_VALUE
        for (mask in 0..7) {
            val candidate = Array(size) { r -> modules[r].clone() }
            applyDataMask(mask, candidate, isFunction)
            drawFormatBits(eccFormatBits, mask, candidate, isFunction)
            val penalty = computePenaltyScore(candidate)
            if (penalty < lowestPenalty) {
                lowestPenalty = penalty
                bestMask = mask
            }
        }

        applyDataMask(bestMask, modules, isFunction)
        drawFormatBits(eccFormatBits, bestMask, modules, isFunction)
        return modules
    }

    /**
     * 将指定文本（如 `http://192.168.x.x:port/s/<token>`）编码为高清紧凑内联 `<svg>` 矢量二维码字符串。
     */
    fun generateSvg(content: String, quietZoneModules: Int = 3): String {
        val matrix = encodeToMatrix(content)
        val n = matrix.size
        val q = quietZoneModules.coerceIn(2, 6)
        val total = n + q * 2
        val pathData = StringBuilder(n * n * 4)
        for (r in 0 until n) {
            var c = 0
            while (c < n) {
                if (!matrix[r][c]) {
                    c++
                    continue
                }
                var runLen = 1
                while (c + runLen < n && matrix[r][c + runLen]) {
                    runLen++
                }
                pathData.append('M').append(c + q).append(' ').append(r + q)
                    .append('h').append(runLen).append("v1h-").append(runLen).append('z')
                c += runLen
            }
        }
        return "<svg xmlns=\"http://www.w3.org/2000/svg\" viewBox=\"0 0 $total $total\" shape-rendering=\"crispEdges\" role=\"img\" aria-label=\"QR\">" +
            "<rect width=\"$total\" height=\"$total\" fill=\"#ffffff\" rx=\"2\"/>" +
            "<path fill=\"#0f172a\" d=\"$pathData\"/></svg>"
    }

    private fun selectVersionSpec(len: Int, preferEccM: Boolean): Pair<VersionSpec, Int> {
        if (preferEccM) {
            SPECS_ECC_M.firstOrNull { len <= it.maxPayloadBytes }?.let { return it to 0b00 } // M = 00
        }
        val lSpec = SPECS_ECC_L.first { len <= it.maxPayloadBytes }
        return lSpec to 0b01 // L = 01
    }

    private fun buildByteModeDataCodewords(payload: ByteArray, totalDataBytes: Int): IntArray {
        val bitBuf = ArrayList<Int>(totalDataBytes * 8)
        fun pushBits(value: Int, count: Int) {
            for (i in count - 1 downTo 0) bitBuf.add((value ushr i) and 1)
        }
        pushBits(0b0100, 4) // Byte mode indicator
        pushBits(payload.size, 8)
        for (b in payload) pushBits(b.toInt() and 0xFF, 8)
        val capacityBits = totalDataBytes * 8
        val termLen = minOf(4, capacityBits - bitBuf.size)
        repeat(termLen) { bitBuf.add(0) }
        while (bitBuf.size % 8 != 0) bitBuf.add(0)

        val out = IntArray(totalDataBytes)
        val writtenBytes = bitBuf.size / 8
        for (i in 0 until writtenBytes) {
            var byteVal = 0
            for (b in 0 until 8) byteVal = (byteVal shl 1) or bitBuf[i * 8 + b]
            out[i] = byteVal
        }
        val padBytes = intArrayOf(0xEC, 0x11)
        for (i in writtenBytes until totalDataBytes) {
            out[i] = padBytes[(i - writtenBytes) and 1]
        }
        return out
    }

    private fun interleaveDataAndRsEc(data: IntArray, spec: VersionSpec): IntArray {
        val blocks = spec.numBlocks
        val dataPerBlock = spec.totalDataBytes / blocks
        val gen = buildRsGeneratorPoly(spec.ecBytesPerBlock)
        val dataBlocks = Array(blocks) { b ->
            data.copyOfRange(b * dataPerBlock, (b + 1) * dataPerBlock)
        }
        val ecBlocks = Array(blocks) { b -> computeRsRemainder(dataBlocks[b], gen) }

        val out = IntArray(spec.totalDataBytes + blocks * spec.ecBytesPerBlock)
        var pos = 0
        for (i in 0 until dataPerBlock) {
            for (b in 0 until blocks) out[pos++] = dataBlocks[b][i]
        }
        for (i in 0 until spec.ecBytesPerBlock) {
            for (b in 0 until blocks) out[pos++] = ecBlocks[b][i]
        }
        return out
    }

    private fun gfMul(a: Int, b: Int): Int =
        if (a == 0 || b == 0) 0 else gfExp[gfLog[a] + gfLog[b]]

    private fun buildRsGeneratorPoly(degree: Int): IntArray {
        var poly = intArrayOf(1)
        for (i in 0 until degree) {
            val root = gfExp[i]
            val next = IntArray(poly.size + 1)
            for (j in poly.indices) {
                next[j] = next[j] xor poly[j]
                next[j + 1] = next[j + 1] xor gfMul(poly[j], root)
            }
            poly = next
        }
        return poly
    }

    private fun computeRsRemainder(data: IntArray, generator: IntArray): IntArray {
        val ecLen = generator.size - 1
        val rem = IntArray(ecLen)
        for (byteVal in data) {
            val factor = byteVal xor rem[0]
            System.arraycopy(rem, 1, rem, 0, ecLen - 1)
            rem[ecLen - 1] = 0
            if (factor != 0) {
                for (j in 0 until ecLen) {
                    rem[j] = rem[j] xor gfMul(generator[j + 1], factor)
                }
            }
        }
        return rem
    }

    private fun drawFunctionPatterns(
        version: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = modules.size
        fun setFunc(r: Int, c: Int, dark: Boolean) {
            if (r in 0 until size && c in 0 until size) {
                modules[r][c] = dark
                isFunction[r][c] = true
            }
        }
        fun drawFinder(top: Int, left: Int) {
            for (dr in -1..7) {
                for (dc in -1..7) {
                    val dark = dr in 0..6 && dc in 0..6 &&
                        (dr == 0 || dr == 6 || dc == 0 || dc == 6 || (dr in 2..4 && dc in 2..4))
                    setFunc(top + dr, left + dc, dark)
                }
            }
        }
        drawFinder(0, 0)
        drawFinder(0, size - 7)
        drawFinder(size - 7, 0)

        for (i in 8 until size - 8) {
            val dark = i % 2 == 0
            setFunc(6, i, dark)
            setFunc(i, 6, dark)
        }

        val alignCoords = ALIGNMENT_POSITIONS[version]
        for (cy in alignCoords) {
            for (cx in alignCoords) {
                if ((cy <= 8 && cx <= 8) || (cy <= 8 && cx >= size - 9) || (cy >= size - 9 && cx <= 8)) {
                    continue
                }
                for (dy in -2..2) {
                    for (dx in -2..2) {
                        val dark = kotlin.math.max(kotlin.math.abs(dx), kotlin.math.abs(dy)) != 1
                        setFunc(cy + dy, cx + dx, dark)
                    }
                }
            }
        }

        // 预占位 Format Info 区域与固定黑点 Dark Module
        for (i in 0..8) {
            if (i != 6) {
                isFunction[8][i] = true
                isFunction[i][8] = true
            }
        }
        for (i in 0..7) isFunction[8][size - 1 - i] = true
        for (i in 0..6) isFunction[size - 1 - i][8] = true
        setFunc(size - 8, 8, true)
    }

    private fun placeCodewordsZigZag(
        codewords: IntArray,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = modules.size
        val totalBits = codewords.size * 8
        var bitIdx = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (vert in 0 until size) {
                val upward = ((right + 1) and 2) == 0
                val r = if (upward) size - 1 - vert else vert
                for (j in 0..1) {
                    val c = right - j
                    if (!isFunction[r][c]) {
                        val dark = if (bitIdx < totalBits) {
                            ((codewords[bitIdx ushr 3] ushr (7 - (bitIdx and 7))) and 1) != 0
                        } else false
                        modules[r][c] = dark
                        bitIdx++
                    }
                }
            }
            right -= 2
        }
    }

    private fun applyDataMask(
        mask: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = modules.size
        for (r in 0 until size) {
            for (c in 0 until size) {
                if (isFunction[r][c]) continue
                val invert = when (mask) {
                    0 -> (r + c) % 2 == 0
                    1 -> r % 2 == 0
                    2 -> c % 3 == 0
                    3 -> (r + c) % 3 == 0
                    4 -> (r / 2 + c / 3) % 2 == 0
                    5 -> (r * c) % 2 + (r * c) % 3 == 0
                    6 -> ((r * c) % 2 + (r * c) % 3) % 2 == 0
                    else -> ((r + c) % 2 + (r * c) % 3) % 2 == 0
                }
                if (invert) modules[r][c] = !modules[r][c]
            }
        }
    }

    private fun drawFormatBits(
        eccBits: Int,
        mask: Int,
        modules: Array<BooleanArray>,
        isFunction: Array<BooleanArray>
    ) {
        val size = modules.size
        val data5 = (eccBits shl 3) or mask
        var rem = data5 shl 10
        for (i in 14 downTo 10) {
            if (((rem ushr i) and 1) != 0) rem = rem xor (0x537 shl (i - 10))
        }
        val bits = ((data5 shl 10) or rem) xor 0x5412
        fun bit(i: Int): Boolean = ((bits ushr i) and 1) != 0

        for (i in 0..5) modules[i][8] = bit(i)
        modules[7][8] = bit(6)
        modules[8][8] = bit(7)
        modules[8][7] = bit(8)
        for (i in 9..14) modules[8][14 - i] = bit(i)

        for (i in 0..7) modules[8][size - 1 - i] = bit(i)
        for (i in 8..14) modules[size - 15 + i][8] = bit(i)
        modules[size - 8][8] = true
        isFunction[size - 8][8] = true
    }

    private fun computePenaltyScore(m: Array<BooleanArray>): Int {
        val n = m.size
        var penalty = 0
        for (r in 0 until n) {
            var runColor = m[r][0]
            var runLen = 1
            for (c in 1 until n) {
                if (m[r][c] == runColor) {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                } else {
                    runColor = m[r][c]
                    runLen = 1
                }
            }
        }
        for (c in 0 until n) {
            var runColor = m[0][c]
            var runLen = 1
            for (r in 1 until n) {
                if (m[r][c] == runColor) {
                    runLen++
                    if (runLen == 5) penalty += 3 else if (runLen > 5) penalty += 1
                } else {
                    runColor = m[r][c]
                    runLen = 1
                }
            }
        }
        for (r in 0 until n - 1) {
            for (c in 0 until n - 1) {
                val color = m[r][c]
                if (color == m[r][c + 1] && color == m[r + 1][c] && color == m[r + 1][c + 1]) {
                    penalty += 3
                }
            }
        }
        return penalty
    }
}
