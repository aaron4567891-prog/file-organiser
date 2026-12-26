package com.fileorganiser.core

/**
 * Lossless FLAC frames for CHD "cdfl" hunks: 16-bit stereo, fixed predictors, Rice coding.
 * Input is big-endian, as CHD stores CD audio.
 */
internal class FlacEncoder {
    private val ch = Array(4) { IntArray(BLOCK) } // left, right, mid, side
    private val plans = Array(4) { Plan() }
    private var out = ByteArray(1 shl 16)
    private var pos = 0
    private var acc = 0L
    private var accBits = 0

    private class Plan {
        var type = VERBATIM
        var order = 0
        var partitionOrder = 0
        var bits = 0L
        val residual = IntArray(BLOCK)
        val params = IntArray(1 shl MAX_PARTITION_ORDER)
    }

    /** Encodes [size] bytes (a multiple of [BLOCK] stereo samples). */
    fun encode(src: ByteArray, size: Int): ByteArray {
        require(size % (BLOCK * 4) == 0)
        if (out.size < size + 1024) out = ByteArray(size + 1024)
        pos = 0; acc = 0; accBits = 0
        for (f in 0 until size / (BLOCK * 4)) frame(src, f * BLOCK * 4, f)
        return out.copyOf(pos)
    }

    private fun frame(src: ByteArray, off: Int, number: Int) {
        for (i in 0 until BLOCK) {
            val p = off + i * 4
            val l = (src[p].toInt() shl 8) or (src[p + 1].toInt() and 0xFF)
            val r = (src[p + 2].toInt() shl 8) or (src[p + 3].toInt() and 0xFF)
            ch[0][i] = l; ch[1][i] = r; ch[2][i] = (l + r) shr 1; ch[3][i] = l - r
        }
        for (c in 0 until 4) plan(ch[c], if (c == 3) 17 else 16, plans[c])
        fun cost(a: Int, b: Int) = plans[a].bits + plans[b].bits
        val (assignment, a, b) = listOf(
            Triple(1, 0, 1), Triple(8, 0, 3), Triple(9, 3, 1), Triple(10, 2, 3),
        ).minByOrNull { cost(it.second, it.third) }!!

        val start = pos
        put(0xFFF8, 16)            // sync, fixed block size
        put(7, 4); put(9, 4)       // 16-bit block size follows, 44.1 kHz
        put(assignment, 4); put(4, 3); put(0, 1) // 16 bits per sample
        put(number, 8)             // UTF-8 frame number, always below 128 here
        put(BLOCK - 1, 16)
        put(crc8(out, start, pos), 8)
        subframe(ch[a], if (a == 3) 17 else 16, plans[a])
        subframe(ch[b], if (b == 3) 17 else 16, plans[b])
        if (accBits > 0) put(0, 8 - accBits)
        put(crc16(out, start, pos), 16)
    }

    private fun plan(x: IntArray, bps: Int, p: Plan) {
        if (x.all { it == x[0] }) {
            p.type = CONSTANT; p.bits = 8L + bps
            return
        }
        // Pick the fixed predictor with the smallest total residual.
        val sums = LongArray(5)
        for (i in 4 until BLOCK) {
            var a = x[i]; var b = x[i - 1]; var c = x[i - 2]; var d = x[i - 3]; val e = x[i - 4]
            sums[0] += Math.abs(a).toLong()
            a -= b; b -= c; c -= d; d -= e
            sums[1] += Math.abs(a).toLong()
            a -= b; b -= c; c -= d
            sums[2] += Math.abs(a).toLong()
            a -= b; b -= c
            sums[3] += Math.abs(a).toLong()
            sums[4] += Math.abs(a - b).toLong()
        }
        p.order = sums.indices.minByOrNull { sums[it] }!!
        for (i in p.order until BLOCK) {
            p.residual[i] = when (p.order) {
                0 -> x[i]
                1 -> x[i] - x[i - 1]
                2 -> x[i] - 2 * x[i - 1] + x[i - 2]
                3 -> x[i] - 3 * x[i - 1] + 3 * x[i - 2] - x[i - 3]
                else -> x[i] - 4 * x[i - 1] + 6 * x[i - 2] - 4 * x[i - 3] + x[i - 4]
            }
        }
        // Try every way of splitting the block, each part with its own Rice parameter.
        var totals = LongArray(1 shl MAX_PARTITION_ORDER)
        val part = BLOCK shr MAX_PARTITION_ORDER
        for (i in p.order until BLOCK) totals[i / part] += zigzag(p.residual[i]).toLong()
        var best = Long.MAX_VALUE
        for (po in MAX_PARTITION_ORDER downTo 0) {
            val len = BLOCK shr po
            val params = IntArray(1 shl po)
            var bits = 0L
            for (i in params.indices) {
                val n = len - if (i == 0) p.order else 0
                var bestPart = Long.MAX_VALUE
                for (k in 0..14) {
                    val cost = n.toLong() * (k + 1) + (totals[i] shr k)
                    if (cost < bestPart) { bestPart = cost; params[i] = k }
                }
                bits += 4 + bestPart
            }
            if (bits < best) {
                best = bits
                p.partitionOrder = po
                params.copyInto(p.params)
            }
            val merged = LongArray(totals.size / 2)
            for (i in merged.indices) merged[i] = totals[2 * i] + totals[2 * i + 1]
            totals = merged
        }
        p.type = FIXED
        p.bits = best + 14 + p.order * bps
        val verbatim = 8L + BLOCK * bps
        if (p.bits >= verbatim) { p.type = VERBATIM; p.bits = verbatim }
    }

    private fun subframe(x: IntArray, bps: Int, p: Plan) {
        when (p.type) {
            CONSTANT -> { put(0, 8); put(x[0], bps) }
            VERBATIM -> { put(1 shl 1, 8); for (v in x) put(v, bps) }
            else -> {
                put((8 or p.order) shl 1, 8)
                for (i in 0 until p.order) put(x[i], bps)
                put(0, 2)
                put(p.partitionOrder, 4)
                val len = BLOCK shr p.partitionOrder
                for (i in 0 until (1 shl p.partitionOrder)) {
                    val k = p.params[i]
                    put(k, 4)
                    for (j in maxOf(i * len, p.order) until (i + 1) * len) {
                        val u = zigzag(p.residual[j])
                        var q = u ushr k
                        while (q >= 24) { put(0, 24); q -= 24 }
                        put(1, q + 1)
                        put(u, k)
                    }
                }
            }
        }
    }

    private fun zigzag(v: Int) = (v shl 1) xor (v shr 31)

    private fun put(value: Int, count: Int) {
        if (count == 0) return
        acc = (acc shl count) or (value.toLong() and ((1L shl count) - 1))
        accBits += count
        while (accBits >= 8) {
            accBits -= 8
            if (pos == out.size) out = out.copyOf(out.size * 2)
            out[pos++] = (acc ushr accBits).toByte()
        }
    }

    private companion object {
        const val BLOCK = 2352
        const val MAX_PARTITION_ORDER = 4
        const val CONSTANT = 0
        const val VERBATIM = 1
        const val FIXED = 2

        val CRC8 = IntArray(256) { i ->
            var c = i
            repeat(8) { c = if (c and 0x80 != 0) (c shl 1) xor 0x07 else c shl 1 }
            c and 0xFF
        }
        val CRC16 = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x8005 else c shl 1 }
            c and 0xFFFF
        }

        fun crc8(b: ByteArray, from: Int, to: Int): Int {
            var c = 0
            for (i in from until to) c = CRC8[c xor (b[i].toInt() and 0xFF)]
            return c
        }

        fun crc16(b: ByteArray, from: Int, to: Int): Int {
            var c = 0
            for (i in from until to) c = ((c shl 8) and 0xFFFF) xor CRC16[(c ushr 8) xor (b[i].toInt() and 0xFF)]
            return c
        }
    }
}
