package eu.kanade.tachiyomi.extension.zh.lizimh

/**
 * 栗子漫画新版图片混淆（imgio-fast-obfuscation-v7）本地解码器。
 *
 * 混淆算法使用 xorshift32（移位 13 / 17 / 5）生成伪随机字节流，
 * 将每步状态的低 8 位与图片前 65536 字节异或，其余部分保持明文。
 * 若响应头下发了种子则直接使用；未下发时利用常见图片文件头在 GF(2) 上
 * 列 32 元线性方程组并通过高斯消元精确反解 32 位初始种子。
 */
internal object ImageDecoder {

    const val OBFUSCATED_BYTES = 65536

    // 常见图片格式的已知明文文件头（字节偏移 -> 期望字节值）
    private val KNOWN_HEADERS = listOf(
        // WebP: RIFF....WEBPVP8
        mapOf(
            0 to 0x52,
            1 to 0x49,
            2 to 0x46,
            3 to 0x46,
            8 to 0x57,
            9 to 0x45,
            10 to 0x42,
            11 to 0x50,
            12 to 0x56,
            13 to 0x50,
            14 to 0x38,
        ),
        // JPEG (JFIF)
        mapOf(
            0 to 0xFF,
            1 to 0xD8,
            2 to 0xFF,
            6 to 0x4A,
            7 to 0x46,
            8 to 0x49,
            9 to 0x46,
            10 to 0x00,
        ),
        // JPEG (Exif)
        mapOf(
            0 to 0xFF,
            1 to 0xD8,
            2 to 0xFF,
            6 to 0x45,
            7 to 0x78,
            8 to 0x69,
            9 to 0x66,
            10 to 0x00,
        ),
        // PNG 签名
        mapOf(
            0 to 0x89,
            1 to 0x50,
            2 to 0x4E,
            3 to 0x47,
            4 to 0x0D,
            5 to 0x0A,
            6 to 0x1A,
            7 to 0x0A,
        ),
        // GIF87a / GIF89a（跳过第 4 字节的版本号差异）
        mapOf(
            0 to 0x47,
            1 to 0x49,
            2 to 0x46,
            3 to 0x38,
            5 to 0x61,
        ),
    )

    /**
     * 尝试解码混淆后的图片字节（仅解码前 65536 字节，其余明文原样保留）。
     *
     * 采用两级本地解码策略（外层拦截器提供第三级 fmimg 明文兜底）：
     * 1. 若响应头提供了非零种子，优先使用头种子解码并校验文件头；
     * 2. 若无头种子或头种子解码失败，则回退按已知图片头逐字节反解 32 位种子。
     * 若已是明文图片或两种方式均失败则返回 null。
     */
    fun decode(bytes: ByteArray, headerSeed: Long?): ByteArray? {
        if (bytes.size < 16 || isValidImageHeader(bytes)) return null
        if (headerSeed != null && headerSeed != 0L) {
            decodeWithSeed(bytes, headerSeed.toInt())?.let { return it }
        }
        val recoveredSeed = recoverSeed(bytes) ?: return null
        return decodeWithSeed(bytes, recoveredSeed)
    }

    private fun decodeWithSeed(bytes: ByteArray, seed: Int): ByteArray? {
        if (seed == 0 || bytes.size < 16) return null
        // 先仅试解前 16 字节校验魔数，头种子错误时避免无谓分配与异或
        val head = ByteArray(16)
        var headState = seed
        for (i in head.indices) {
            headState = xorshift32(headState)
            head[i] = (bytes[i].toInt() xor (headState and 0xFF)).toByte()
        }
        if (!isValidImageHeader(head)) return null

        val out = bytes.copyOf()
        head.copyInto(out)
        var state = headState
        val limit = minOf(bytes.size, OBFUSCATED_BYTES)
        for (i in head.size until limit) {
            state = xorshift32(state)
            out[i] = (bytes[i].toInt() xor (state and 0xFF)).toByte()
        }
        return out
    }

    private fun xorshift32(value: Int): Int {
        var x = value
        x = x xor (x shl 13)
        x = x xor (x ushr 17)
        x = x xor (x shl 5)
        return x
    }

    fun isValidImageHeader(bytes: ByteArray): Boolean {
        if (bytes.size < 12) return false
        val b0 = bytes[0].toInt() and 0xFF
        val b1 = bytes[1].toInt() and 0xFF
        val b2 = bytes[2].toInt() and 0xFF
        val b3 = bytes[3].toInt() and 0xFF
        val isJpeg = b0 == 0xFF && b1 == 0xD8 && b2 == 0xFF
        val isPng = b0 == 0x89 && b1 == 0x50 && b2 == 0x4E && b3 == 0x47
        val isWebp = bytes.copyOfRange(0, 4).decodeToString() == "RIFF" &&
            bytes.copyOfRange(8, 12).decodeToString() == "WEBP"
        val isGif = bytes.copyOfRange(0, 3).decodeToString() == "GIF"
        return isJpeg || isPng || isWebp || isGif
    }

    private fun recoverSeed(bytes: ByteArray): Int? {
        for (known in KNOWN_HEADERS) {
            val seed = solveSeed(bytes, known) ?: continue
            val maxOffset = known.keys.maxOrNull() ?: continue
            if (maxOffset >= bytes.size) continue
            val headLen = maxOf(16, maxOffset + 1)
            val head = ByteArray(headLen)
            var state = seed
            for (i in head.indices) {
                state = xorshift32(state)
                head[i] = (bytes[i].toInt() xor (state and 0xFF)).toByte()
            }
            // 解码后的头部必须与该候选格式的全部已知字节逐一相等，防止只验魔数误判
            val allMatched = known.all { (offset, expected) ->
                (head[offset].toInt() and 0xFF) == expected
            }
            if (allMatched && isValidImageHeader(head)) return seed
        }
        return null
    }

    private fun solveSeed(bytes: ByteArray, known: Map<Int, Int>): Int? {
        // 每个已知明文字节可给出 8 个关于 32 位初始种子的 GF(2) 线性方程
        val rows = mutableListOf<Long>()
        for ((offset, plain) in known) {
            if (offset >= bytes.size) return null
            val keystream = plain xor (bytes[offset].toInt() and 0xFF)
            val basis = IntArray(32) { bit ->
                var x = 1 shl bit
                repeat(offset + 1) { x = xorshift32(x) }
                x and 0xFF
            }
            for (bitPos in 0 until 8) {
                var coeff = 0L
                for (seedBit in 0 until 32) {
                    if ((basis[seedBit] shr bitPos) and 1 == 1) {
                        coeff = coeff or (1L shl seedBit)
                    }
                }
                if ((keystream shr bitPos) and 1 == 1) {
                    coeff = coeff or (1L shl 32)
                }
                rows += coeff
            }
        }

        // 高斯-约旦消元求解唯一 32 位种子
        val pivotRow = IntArray(32) { -1 }
        var rank = 0
        for (col in 0 until 32) {
            val selected = (rank until rows.size).firstOrNull { (rows[it] shr col) and 1L == 1L }
                ?: continue
            val temp = rows[rank]
            rows[rank] = rows[selected]
            rows[selected] = temp
            for (i in rows.indices) {
                if (i != rank && (rows[i] shr col) and 1L == 1L) {
                    rows[i] = rows[i] xor rows[rank]
                }
            }
            pivotRow[col] = rank
            rank++
        }
        if (rank < 32) return null
        // 校验超定方程组其余行无矛盾（0 == 1），确保所有已知字节方程同时成立
        for (i in rank until rows.size) {
            if (rows[i] == (1L shl 32)) return null
        }

        var seed = 0
        for (col in 0 until 32) {
            if ((rows[pivotRow[col]] shr 32) and 1L == 1L) {
                seed = seed or (1 shl col)
            }
        }
        return seed
    }
}
