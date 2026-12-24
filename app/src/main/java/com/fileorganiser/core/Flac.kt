package com.fileorganiser.core

/** Decodes the header-less 16-bit stereo FLAC frames stored in CHD "cdfl" hunks. */
internal class FlacDecoder {
    private var src = ByteArray(0)
    private var bytePos = 0
    private var end = 0
    private var cache = 0L
    private var cached = 0
    private val ch = arrayOf(IntArray(65536), IntArray(65536))
    private val coef = IntArray(32)

    /** Fills [out] with [outSize] bytes of big-endian samples; returns the input bytes used. */
    fun decode(input: ByteArray, offset: Int, size: Int, out: ByteArray, outSize: Int): Int {
        src = input; bytePos = offset; end = offset + size; cached = 0; cache = 0
        var o = 0
        while (o < outSize) {
            val n = frame()
            val l = ch[0]
            val r = ch[1]
            for (i in 0 until minOf(n, (outSize - o) / 4)) {
                out[o] = (l[i] shr 8).toByte(); out[o + 1] = l[i].toByte()
                out[o + 2] = (r[i] shr 8).toByte(); out[o + 3] = r[i].toByte()
                o += 4
            }
        }
        return bytePos - cached / 8 - offset
    }

    private fun bits(n: Int): Int {
        if (n == 0) return 0
        while (cached < n) refill()
        cached -= n
        return ((cache ushr cached) and ((1L shl n) - 1)).toInt()
    }

    private fun refill() {
        if (bytePos >= end) bad()
        cache = (cache shl 8) or (src[bytePos++].toLong() and 0xFF)
        cached += 8
    }

    private fun signed(n: Int): Int = if (n == 0) 0 else (bits(n) shl (32 - n)) shr (32 - n)

    private fun unary(): Int {
        var count = 0
        while (true) {
            if (cached == 0) refill()
            val window = cache and ((1L shl cached) - 1)
            if (window == 0L) {
                count += cached
                cached = 0
                continue
            }
            val zeros = cached - (64 - java.lang.Long.numberOfLeadingZeros(window))
            cached -= zeros + 1
            return count + zeros
        }
    }

    private fun frame(): Int {
        if (bits(14) != 0x3FFE) bad()
        bits(2)
        val sizeCode = bits(4)
        val rateCode = bits(4)
        val channels = bits(4)
        bits(4) // sample size (always 16 bit here), reserved
        val first = bits(8) // UTF-8 style frame number
        var extra = Integer.numberOfLeadingZeros(first.inv() shl 24) - 1
        while (extra-- > 0) bits(8)
        val n = when (sizeCode) {
            1 -> 192
            in 2..5 -> 576 shl (sizeCode - 2)
            6 -> bits(8) + 1
            7 -> bits(16) + 1
            in 8..15 -> 256 shl (sizeCode - 8)
            else -> bad()
        }
        when (rateCode) { 12 -> bits(8); 13, 14 -> bits(16) }
        bits(8) // CRC-8 (the CHD hunk CRC covers the decoded result)
        if (channels != 1 && channels !in 8..10) bad()
        subframe(ch[0], n, if (channels == 9) 17 else 16)
        subframe(ch[1], n, if (channels == 8 || channels == 10) 17 else 16)
        val a = ch[0]
        val b = ch[1]
        when (channels) {
            8 -> for (i in 0 until n) b[i] = a[i] - b[i]
            9 -> for (i in 0 until n) a[i] = a[i] + b[i]
            10 -> for (i in 0 until n) {
                val side = b[i]
                val mid = (a[i] shl 1) or (side and 1)
                a[i] = (mid + side) shr 1
                b[i] = (mid - side) shr 1
            }
        }
        cached -= cached % 8
        bits(16) // CRC-16
        return n
    }

    private fun subframe(s: IntArray, n: Int, bitsPerSample: Int) {
        bits(1)
        val type = bits(6)
        val wasted = if (bits(1) == 1) unary() + 1 else 0
        val bps = bitsPerSample - wasted
        if (bps < 1) bad()
        when {
            type == 0 -> s.fill(signed(bps), 0, n)
            type == 1 -> for (i in 0 until n) s[i] = signed(bps)
            type in 8..12 -> {
                val order = type - 8
                for (i in 0 until order) s[i] = signed(bps)
                residual(s, n, order)
                when (order) {
                    1 -> for (i in 1 until n) s[i] += s[i - 1]
                    2 -> for (i in 2 until n) s[i] += 2 * s[i - 1] - s[i - 2]
                    3 -> for (i in 3 until n) s[i] += 3 * s[i - 1] - 3 * s[i - 2] + s[i - 3]
                    4 -> for (i in 4 until n) s[i] += 4 * s[i - 1] - 6 * s[i - 2] + 4 * s[i - 3] - s[i - 4]
                }
            }
            type >= 32 -> {
                val order = type - 31
                for (i in 0 until order) s[i] = signed(bps)
                val precision = bits(4) + 1
                val shift = signed(5)
                if (shift < 0) bad()
                for (i in 0 until order) coef[i] = signed(precision)
                residual(s, n, order)
                for (i in order until n) {
                    var sum = 0L
                    for (j in 0 until order) sum += coef[j].toLong() * s[i - 1 - j]
                    s[i] += (sum shr shift).toInt()
                }
            }
            else -> bad()
        }
        if (wasted > 0) for (i in 0 until n) s[i] = s[i] shl wasted
    }

    private fun residual(s: IntArray, n: Int, order: Int) {
        val method = bits(2)
        if (method > 1) bad()
        val paramBits = 4 + method
        val partitionOrder = bits(4)
        val perPartition = n shr partitionOrder
        var i = order
        for (p in 0 until (1 shl partitionOrder)) {
            val stop = (p + 1) * perPartition
            val k = bits(paramBits)
            if (k == (1 shl paramBits) - 1) {
                val raw = bits(5)
                while (i < stop) s[i++] = signed(raw)
            } else {
                while (i < stop) {
                    val v = (unary() shl k) or bits(k)
                    s[i++] = (v ushr 1) xor -(v and 1)
                }
            }
        }
    }

    private fun bad(): Nothing = throw ConversionException("Corrupt CHD: bad FLAC data")
}
