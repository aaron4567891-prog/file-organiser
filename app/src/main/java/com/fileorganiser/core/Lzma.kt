package com.fileorganiser.core

/**
 * Raw LZMA1 decoder (no header) for CHD hunks, which always use lc=3, lp=0, pb=2.
 * The output array doubles as the dictionary.
 */
internal class LzmaDecoder {
    private val isMatch = ShortArray(12 shl 4)
    private val isRep = ShortArray(12)
    private val isRepG0 = ShortArray(12)
    private val isRepG1 = ShortArray(12)
    private val isRepG2 = ShortArray(12)
    private val isRep0Long = ShortArray(12 shl 4)
    private val posSlot = ShortArray(4 shl 6)
    private val posSpecial = ShortArray(128)
    private val align = ShortArray(16)
    private val literal = ShortArray(0x300 shl LC)
    private val matchLen = LengthModel()
    private val repLen = LengthModel()
    private val all = listOf(
        isMatch, isRep, isRepG0, isRepG1, isRepG2, isRep0Long, posSlot, posSpecial, align, literal,
        matchLen.choice, matchLen.low, matchLen.mid, matchLen.high,
        repLen.choice, repLen.low, repLen.mid, repLen.high,
    )

    private class LengthModel {
        val choice = ShortArray(2)
        val low = ShortArray(4 shl 3)
        val mid = ShortArray(4 shl 3)
        val high = ShortArray(256)
    }

    private var src = ByteArray(0)
    private var pos = 0
    private var end = 0
    private var range = 0
    private var code = 0

    private fun next(): Int {
        if (pos >= end) throw ConversionException("Corrupt CHD: LZMA data ends early")
        return src[pos++].toInt() and 0xFF
    }

    private fun bit(probs: ShortArray, i: Int): Int {
        val p = probs[i].toInt()
        val bound = (range ushr 11) * p
        val result: Int
        if ((code xor MIN) < (bound xor MIN)) {
            range = bound
            probs[i] = (p + ((2048 - p) shr 5)).toShort()
            result = 0
        } else {
            range -= bound
            code -= bound
            probs[i] = (p - (p shr 5)).toShort()
            result = 1
        }
        if (range ushr 24 == 0) {
            range = range shl 8
            code = (code shl 8) or next()
        }
        return result
    }

    private fun direct(count: Int): Int {
        var r = 0
        repeat(count) {
            range = range ushr 1
            code -= range
            val t = code shr 31 // -1 when the bit is 0
            code += range and t
            r = (r shl 1) + 1 + t
            if (range ushr 24 == 0) {
                range = range shl 8
                code = (code shl 8) or next()
            }
        }
        return r
    }

    private fun tree(probs: ShortArray, base: Int, bits: Int): Int {
        var m = 1
        repeat(bits) { m = (m shl 1) or bit(probs, base + m) }
        return m - (1 shl bits)
    }

    private fun reverseTree(probs: ShortArray, base: Int, bits: Int): Int {
        var m = 1
        var r = 0
        for (i in 0 until bits) {
            val b = bit(probs, base + m)
            m = (m shl 1) or b
            r = r or (b shl i)
        }
        return r
    }

    private fun length(m: LengthModel, posState: Int): Int = when {
        bit(m.choice, 0) == 0 -> tree(m.low, posState shl 3, 3)
        bit(m.choice, 1) == 0 -> 8 + tree(m.mid, posState shl 3, 3)
        else -> 16 + tree(m.high, 0, 8)
    }

    fun decode(input: ByteArray, offset: Int, size: Int, out: ByteArray, outSize: Int) {
        src = input; pos = offset; end = offset + size
        all.forEach { it.fill(1024) }
        range = -1
        code = 0
        next()
        repeat(4) { code = (code shl 8) or next() }

        var state = 0
        var rep0 = 0; var rep1 = 0; var rep2 = 0; var rep3 = 0
        var o = 0
        while (o < outSize) {
            val posState = o and 3
            if (bit(isMatch, (state shl 4) + posState) == 0) {
                val prev = if (o > 0) out[o - 1].toInt() and 0xFF else 0
                val base = 0x300 * (prev ushr (8 - LC))
                var sym = 1
                if (state >= 7) {
                    var mb = out[o - rep0 - 1].toInt() and 0xFF
                    while (sym < 0x100) {
                        val matchBit = (mb ushr 7) and 1
                        mb = mb shl 1
                        val b = bit(literal, base + ((1 + matchBit) shl 8) + sym)
                        sym = (sym shl 1) or b
                        if (matchBit != b) break
                    }
                }
                while (sym < 0x100) sym = (sym shl 1) or bit(literal, base + sym)
                out[o++] = sym.toByte()
                state = if (state < 4) 0 else if (state < 10) state - 3 else state - 6
                continue
            }
            val len: Int
            if (bit(isRep, state) != 0) {
                if (bit(isRepG0, state) == 0) {
                    if (bit(isRep0Long, (state shl 4) + posState) == 0) {
                        if (rep0 >= o) bad()
                        out[o] = out[o - rep0 - 1]
                        o++
                        state = if (state < 7) 9 else 11
                        continue
                    }
                } else {
                    val dist: Int
                    if (bit(isRepG1, state) == 0) {
                        dist = rep1
                    } else {
                        if (bit(isRepG2, state) == 0) {
                            dist = rep2
                        } else {
                            dist = rep3
                            rep3 = rep2
                        }
                        rep2 = rep1
                    }
                    rep1 = rep0
                    rep0 = dist
                }
                len = length(repLen, posState) + 2
                state = if (state < 7) 8 else 11
            } else {
                rep3 = rep2; rep2 = rep1; rep1 = rep0
                val l = length(matchLen, posState)
                state = if (state < 7) 7 else 10
                val slot = tree(posSlot, minOf(l, 3) shl 6, 6)
                rep0 = if (slot < 4) {
                    slot
                } else {
                    val bits = (slot shr 1) - 1
                    val high = (2 or (slot and 1)) shl bits
                    if (slot < 14) high + reverseTree(posSpecial, high - slot, bits)
                    else high + (direct(bits - 4) shl 4) + reverseTree(align, 0, 4)
                }
                len = l + 2
            }
            if (rep0 < 0 || rep0 >= o) bad()
            var n = minOf(len, outSize - o)
            var from = o - rep0 - 1
            while (n-- > 0) out[o++] = out[from++]
        }
    }

    private fun bad(): Nothing = throw ConversionException("Corrupt CHD: bad LZMA data")

    private companion object {
        const val LC = 3
        const val MIN = Int.MIN_VALUE
    }
}
