package com.fileorganiser.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.stream.IntStream
import java.util.zip.Inflater

/**
 * Reads CD images from CHD v5 files (what `chdman createcd` produces), with the standard
 * cdlz / cdzl / cdfl codecs. Every decoded hunk is checked against the CRC in the file.
 */
class ChdFile private constructor(
    private val file: SourceFile,
    private val codecs: List<String>,
    private val hunkBytes: Int,
    private val hunkCount: Int,
    private val types: ByteArray,
    private val lengths: IntArray,
    private val offsets: LongArray,
    private val crcs: IntArray?,
    val tracks: List<Track>,
    /** Size of the image, when this is a DVD (2048-byte sectors, no tracks) rather than a CD. */
    private val dvdBytes: Long?,
) {
    data class Track(
        val number: Int,
        val type: String,
        /** Frames stored in the file, including the pregap when [pregapStored]. */
        val frames: Long,
        val pregap: Long,
        val pregapStored: Boolean,
        val postgap: Long,
        /** First frame of the track inside the CHD. */
        val startFrame: Long,
    )

    val name: String get() = file.name

    /** The DVD image in this CHD, or null when it's a CD. */
    val dvd: IsoImage? get() = dvdBytes?.let { IsoImage(name, it, hunkBytes) { DvdStream(it) } }

    private inner class DvdStream(private val size: Long) : InputStream() {
        private val channel = file.openChannel()
        private val decoder = HunkDecoder()
        private val buf = ByteArray(hunkBytes)
        private var hunk = 0
        private var done = 0L
        private var pos = 0
        private var limit = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos == limit) {
                if (done >= size) return -1
                decoder.decode(hunk, readPacked(channel, hunk)).copyInto(buf)
                hunk++
                pos = 0
                limit = minOf(hunkBytes.toLong(), size - done).toInt()
                done += limit
            }
            val n = minOf(len, limit - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        override fun close() {
            decoder.close()
            channel.close()
        }
    }
    private val framesPerHunk = hunkBytes / FRAME_SIZE

    /** Streams [count] raw 2352-byte sectors from [startFrame]; [swap] byte-swaps CD audio. */
    fun openStream(startFrame: Long, count: Long, swap: Boolean, batchHunks: Int = 64): InputStream =
        ChdStream(startFrame, count, swap, batchHunks)

    private inner class ChdStream(
        private var frame: Long,
        count: Long,
        private val swap: Boolean,
        private val batchHunks: Int,
    ) : InputStream() {
        private val endFrame = frame + count
        private val channel = file.openChannel()
        private val decoders = ConcurrentLinkedQueue<HunkDecoder>()
        private var buf = ByteArray(0)
        private var pos = 0
        private var limit = 0

        override fun read(): Int {
            val one = ByteArray(1)
            return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            if (pos == limit && !fill()) return -1
            val n = minOf(len, limit - pos)
            System.arraycopy(buf, pos, b, off, n)
            pos += n
            return n
        }

        /** Reads a batch of hunks in file order, then decodes them on all cores. */
        private fun fill(): Boolean {
            if (frame >= endFrame) return false
            val firstHunk = (frame / framesPerHunk).toInt()
            val lastHunk = minOf((endFrame - 1) / framesPerHunk, firstHunk + batchHunks - 1L).toInt()
            val batchEnd = minOf(endFrame, (lastHunk + 1L) * framesPerHunk)
            val batchStart = frame
            val size = ((batchEnd - batchStart) * RAW_SECTOR_SIZE).toInt()
            if (buf.size < size) buf = ByteArray(size)
            val packed = (firstHunk..lastHunk).map { readPacked(channel, it) }
            IntStream.range(0, packed.size).parallel().forEach { i ->
                val decoder = decoders.poll() ?: HunkDecoder()
                try {
                    val hunk = decoder.decode(firstHunk + i, packed[i])
                    val base = (firstHunk + i).toLong() * framesPerHunk
                    for (f in 0 until framesPerHunk) {
                        val abs = base + f
                        if (abs < batchStart || abs >= batchEnd) continue
                        val dst = ((abs - batchStart) * RAW_SECTOR_SIZE).toInt()
                        val src = f * FRAME_SIZE
                        if (swap) {
                            for (k in 0 until RAW_SECTOR_SIZE step 2) {
                                buf[dst + k] = hunk[src + k + 1]
                                buf[dst + k + 1] = hunk[src + k]
                            }
                        } else {
                            System.arraycopy(hunk, src, buf, dst, RAW_SECTOR_SIZE)
                        }
                    }
                } finally {
                    decoders += decoder
                }
            }
            pos = 0
            limit = size
            frame = batchEnd
            return true
        }

        override fun close() {
            generateSequence { decoders.poll() }.forEach { it.close() }
            channel.close()
        }
    }

    /** SELF hunks are copies of another hunk; returns the hunk that holds the data. */
    private fun resolve(hunk: Int): Int {
        var h = hunk
        var hops = 0
        while (types[h].toInt() == SELF) {
            val target = offsets[h]
            if (target !in 0 until hunkCount || hops++ > 64) corrupt("bad hunk reference")
            h = target.toInt()
        }
        return h
    }

    private fun readPacked(channel: SeekableByteChannel, hunk: Int): ByteArray {
        val h = resolve(hunk)
        if (types[h].toInt() == NONE && crcs == null && offsets[h] == 0L) return ByteArray(hunkBytes)
        return channel.readAt(offsets[h], lengths[h])
    }

    private inner class HunkDecoder {
        private val out = ByteArray(hunkBytes)
        private val base = ByteArray(framesPerHunk * RAW_SECTOR_SIZE)
        private val sub = ByteArray(framesPerHunk * SUBCODE_SIZE)
        private val inflater = Inflater(true)
        private val lzma by lazy { LzmaDecoder() }
        private val flac by lazy { FlacDecoder() }

        fun decode(hunk: Int, packed: ByteArray): ByteArray {
            val h = resolve(hunk)
            val type = types[h].toInt()
            if (type == NONE) {
                System.arraycopy(packed, 0, out, 0, hunkBytes)
            } else {
                when (codecs[type]) {
                    "zlib" -> inflate(packed, 0, packed.size, out)
                    "lzma" -> lzma.decode(packed, 0, packed.size, out, hunkBytes)
                    else -> unpack(codecs[type], packed)
                }
            }
            if (crcs != null && crc16(out, hunkBytes) != crcs[h]) corrupt("checksum mismatch in hunk $h")
            return out
        }

        private fun unpack(codec: String, src: ByteArray) {
            var eccBytes = 0
            val subStart: Int
            if (codec == "cdfl") {
                subStart = flac.decode(src, 0, src.size, base, base.size)
            } else {
                eccBytes = (framesPerHunk + 7) / 8
                val lenBytes = if (hunkBytes < 65536) 2 else 3
                val header = eccBytes + lenBytes
                if (src.size < header) corrupt("short hunk")
                var baseLen = 0
                for (i in 0 until lenBytes) baseLen = (baseLen shl 8) or (src[eccBytes + i].toInt() and 0xFF)
                if (header + baseLen > src.size) corrupt("bad hunk length")
                if (codec == "cdlz") lzma.decode(src, header, baseLen, base, base.size)
                else inflate(src, header, baseLen, base)
                subStart = header + baseLen
            }
            inflate(src, subStart, src.size - subStart, sub)
            for (f in 0 until framesPerHunk) {
                val dst = f * FRAME_SIZE
                System.arraycopy(base, f * RAW_SECTOR_SIZE, out, dst, RAW_SECTOR_SIZE)
                System.arraycopy(sub, f * SUBCODE_SIZE, out, dst + RAW_SECTOR_SIZE, SUBCODE_SIZE)
                if (eccBytes > 0 && (src[f / 8].toInt() shr (f % 8)) and 1 != 0) CdEcc.restore(out, dst)
            }
        }

        private fun inflate(src: ByteArray, off: Int, len: Int, dst: ByteArray) {
            inflater.reset()
            inflater.setInput(src, off, len)
            var n = 0
            while (n < dst.size) {
                val got = try {
                    inflater.inflate(dst, n, dst.size - n)
                } catch (e: java.util.zip.DataFormatException) {
                    corrupt("bad deflate data")
                }
                if (got == 0) corrupt("deflate data ends early")
                n += got
            }
        }

        fun close() = inflater.end()
    }

    companion object {
        private const val SUBCODE_SIZE = 96
        private const val FRAME_SIZE = RAW_SECTOR_SIZE + SUBCODE_SIZE
        private const val NONE = 4
        private const val SELF = 5
        private val SUPPORTED = setOf("cdlz", "cdzl", "cdfl")
        private val SUPPORTED_DVD = setOf("zlib", "lzma")

        private fun corrupt(what: String): Nothing = throw ConversionException("Corrupt CHD: $what")

        fun open(file: SourceFile): ChdFile = file.openChannel().use { ch ->
            val h = ByteBuffer.wrap(ch.readAt(0, 124))
            if (String(h.array(), 0, 8, Charsets.US_ASCII) != "MComprHD") {
                throw ConversionException("${file.name} is not a CHD file")
            }
            val version = h.getInt(12)
            if (version != 5) {
                throw ConversionException("${file.name} is CHD v$version; only v5 is supported (recreate it with chdman)")
            }
            val codecs = (0 until 4).map { h.getInt(16 + it * 4) }.filter { it != 0 }
                .map { String(ByteBuffer.allocate(4).putInt(it).array(), Charsets.US_ASCII) }
            val logicalBytes = h.getLong(32)
            val mapOffset = h.getLong(40)
            val metaOffset = h.getLong(48)
            val hunkBytes = h.getInt(56)
            if ((104 until 124).any { h.get(it).toInt() != 0 }) {
                throw ConversionException("${file.name} needs a parent CHD, which isn't supported")
            }
            val dvd = h.getInt(60) == IsoImage.SECTOR && hasTag(ch, metaOffset, "DVD ")
            if (dvd) {
                if (hunkBytes !in IsoImage.SECTOR..(1 shl 22) || hunkBytes % IsoImage.SECTOR != 0) corrupt("bad hunk size")
            } else if (h.getInt(60) != FRAME_SIZE || hunkBytes !in FRAME_SIZE..(1 shl 22) || hunkBytes % FRAME_SIZE != 0) {
                throw ConversionException("${file.name} is not a CD or DVD image")
            }
            if (!dvd) codecs.firstOrNull { it !in SUPPORTED }?.let {
                throw ConversionException("${file.name} uses the unsupported CHD codec \"$it\"")
            }
            val hunks = (logicalBytes + hunkBytes - 1) / hunkBytes
            if (hunks !in 1..8_000_000) corrupt("bad size")
            val hunkCount = hunks.toInt()
            val tracks = if (dvd) emptyList() else readTracks(ch, metaOffset)
            val dvdBytes = if (dvd) logicalBytes else null
            val types = ByteArray(hunkCount)
            val lengths = IntArray(hunkCount)
            val offsets = LongArray(hunkCount)

            if (codecs.isEmpty()) {
                val map = ByteBuffer.wrap(ch.readAt(mapOffset, hunkCount * 4))
                for (i in 0 until hunkCount) {
                    types[i] = NONE.toByte()
                    lengths[i] = hunkBytes
                    offsets[i] = (map.getInt(i * 4).toLong() and 0xFFFFFFFFL) * hunkBytes
                }
                return ChdFile(file, codecs, hunkBytes, hunkCount, types, lengths, offsets, null, tracks, dvdBytes)
            }

            val crcs = IntArray(hunkCount)
            readCompressedMap(ch, mapOffset, hunkBytes, codecs.size, types, lengths, offsets, crcs)
            // chdman lists codecs that a file may never use, so only the ones in use matter.
            if (dvd) types.filter { it < NONE }.distinct().map { codecs[it.toInt()] }.firstOrNull { it !in SUPPORTED_DVD }?.let {
                throw ConversionException("${file.name} uses the unsupported CHD codec \"$it\"")
            }
            ChdFile(file, codecs, hunkBytes, hunkCount, types, lengths, offsets, crcs, tracks, dvdBytes)
        }

        private fun readCompressedMap(
            ch: SeekableByteChannel, mapOffset: Long, hunkBytes: Int, codecCount: Int,
            types: ByteArray, lengths: IntArray, offsets: LongArray, crcs: IntArray,
        ) {
            val head = ByteBuffer.wrap(ch.readAt(mapOffset, 16))
            val mapBytes = head.getInt(0)
            if (mapBytes < 0 || mapBytes > 64 shl 20) corrupt("bad map")
            var cur = head.getLong(2) and 0xFFFFFFFFFFFFL
            val mapCrc = head.getShort(10).toInt() and 0xFFFF
            val lengthBits = head.get(12).toInt()
            val selfBits = head.get(13).toInt()
            val bits = BitReader(ch.readAt(mapOffset + 16, mapBytes))

            // Hunk types: 16-symbol Huffman tree (lengths are RLE coded), then RLE symbols.
            val codeLengths = IntArray(16)
            var n = 0
            while (n < 16) {
                val v = bits.read(4)
                if (v != 1) {
                    codeLengths[n++] = v
                } else {
                    val w = bits.read(4)
                    if (w == 1) codeLengths[n++] = 1
                    else repeat(bits.read(4) + 3) { if (n < 16) codeLengths[n++] = w }
                }
            }
            val nextCode = IntArray(17)
            var start = 0
            for (len in 16 downTo 1) {
                val next = (start + codeLengths.count { it == len }) shr 1
                nextCode[len] = start
                start = next
            }
            val codes = IntArray(16) { if (codeLengths[it] > 0) nextCode[codeLengths[it]]++ else -1 }
            fun symbol(): Int {
                var code = 0
                for (len in 1..15) {
                    code = (code shl 1) or bits.read(1)
                    for (s in 0 until 16) if (codeLengths[s] == len && codes[s] == code) return s
                }
                corrupt("bad map code")
            }

            var last = 0
            var repeat = 0
            for (i in types.indices) {
                if (repeat > 0) {
                    repeat--
                } else {
                    when (val s = symbol()) {
                        7 -> repeat = 2 + symbol()
                        8 -> repeat = 2 + 16 + (symbol() shl 4) + symbol()
                        else -> last = s
                    }
                }
                types[i] = last.toByte()
            }

            var lastSelf = 0L
            val raw = ByteBuffer.allocate(types.size * 12)
            for (i in types.indices) {
                offsets[i] = cur
                when (val t = types[i].toInt()) {
                    in 0..3 -> {
                        if (t >= codecCount) corrupt("bad codec index")
                        lengths[i] = bits.read(lengthBits)
                        crcs[i] = bits.read(16)
                        cur += lengths[i]
                    }
                    NONE -> {
                        lengths[i] = hunkBytes
                        crcs[i] = bits.read(16)
                        cur += hunkBytes
                    }
                    SELF -> { lastSelf = bits.read(selfBits).toLong() and 0xFFFFFFFFL; offsets[i] = lastSelf }
                    9, 10 -> {
                        if (t == 10) lastSelf++
                        types[i] = SELF.toByte()
                        offsets[i] = lastSelf
                    }
                    else -> corrupt("unsupported hunk type $t")
                }
                raw.putInt((types[i].toInt() shl 24) or lengths[i])
                raw.putShort((offsets[i] shr 32).toShort()).putInt(offsets[i].toInt()).putShort(crcs[i].toShort())
            }
            if (crc16(raw.array(), raw.capacity()) != mapCrc) corrupt("hunk map checksum mismatch")
        }

        private fun hasTag(ch: SeekableByteChannel, metaOffset: Long, wanted: String): Boolean {
            var pos = metaOffset
            var guard = 0
            while (pos != 0L && guard++ < 1000) {
                val head = ByteBuffer.wrap(ch.readAt(pos, 16))
                if (String(head.array(), 0, 4, Charsets.US_ASCII) == wanted) return true
                pos = head.getLong(8)
            }
            return false
        }

        private fun readTracks(ch: SeekableByteChannel, metaOffset: Long): List<Track> {
            val tracks = mutableListOf<Track>()
            var pos = metaOffset
            var frame = 0L
            var guard = 0
            while (pos != 0L && guard++ < 1000) {
                val head = ByteBuffer.wrap(ch.readAt(pos, 16))
                val tag = String(head.array(), 0, 4, Charsets.US_ASCII)
                val length = head.getInt(4) and 0xFFFFFF
                if (tag == "CHT2" || tag == "CHTR") {
                    val text = String(ch.readAt(pos + 16, length), Charsets.US_ASCII).trim('\u0000', ' ')
                    val f = text.split(' ').filter { ':' in it }.associate { it.substringBefore(':') to it.substringAfter(':') }
                    fun num(key: String) = f[key]?.toLongOrNull() ?: 0L
                    val frames = num("FRAMES")
                    tracks += Track(
                        num("TRACK").toInt(), f["TYPE"].orEmpty(), frames,
                        num("PREGAP"), f["PGTYPE"].orEmpty().startsWith("V"), num("POSTGAP"), frame,
                    )
                    frame += (frames + 3) / 4 * 4 // each track is padded to 4 frames
                }
                if (tag == "CHGD" || tag == "CHGT") {
                    throw ConversionException("This is a Dreamcast disc, which only works with M3U playlists")
                }
                pos = head.getLong(8)
            }
            if (tracks.isEmpty()) throw ConversionException("CHD has no CD tracks")
            return tracks.sortedBy { it.number }
        }

        private val CRC_TABLE = IntArray(256) { i ->
            var c = i shl 8
            repeat(8) { c = if (c and 0x8000 != 0) (c shl 1) xor 0x1021 else c shl 1 }
            c and 0xFFFF
        }

        internal fun crc16(data: ByteArray, size: Int, offset: Int = 0, start: Int = 0xFFFF): Int {
            var c = start
            for (i in offset until offset + size) c = ((c shl 8) and 0xFFFF) xor CRC_TABLE[(c ushr 8) xor (data[i].toInt() and 0xFF)]
            return c
        }
    }

    private class BitReader(private val data: ByteArray) {
        private var pos = 0L
        fun read(count: Int): Int {
            var v = 0
            repeat(count) {
                val i = (pos ushr 3).toInt()
                if (i >= data.size) corrupt("hunk map ends early")
                v = (v shl 1) or ((data[i].toInt() ushr (7 - (pos and 7).toInt())) and 1)
                pos++
            }
            return v
        }
    }
}

internal fun SeekableByteChannel.readAt(offset: Long, size: Int): ByteArray {
    val buf = ByteBuffer.allocate(size)
    position(offset)
    while (buf.hasRemaining()) if (read(buf) < 0) throw ConversionException("Unexpected end of file")
    return buf.array()
}

/** Regenerates the sync pattern and P/Q parity that chdman strips from data sectors. */
internal object CdEcc {
    private val F = IntArray(256) { (it shl 1) xor (if (it and 0x80 != 0) 0x11D else 0) }
    private val B = IntArray(256).also { b -> for (i in 0 until 256) b[i xor F[i]] = i }

    fun restore(s: ByteArray, off: Int) {
        s[off] = 0
        s.fill(-1, off + 1, off + 11)
        s[off + 11] = 0
        parity(s, off, 86, 24, 2, 86, off + 0x81C)
        parity(s, off, 52, 43, 86, 88, off + 0x8C8)
    }

    private fun parity(s: ByteArray, off: Int, major: Int, minor: Int, mult: Int, inc: Int, dest: Int) {
        val mode2 = s[off + 15].toInt() == 2
        val size = major * minor
        for (i in 0 until major) {
            var index = (i shr 1) * mult + (i and 1)
            var a = 0
            var b = 0
            repeat(minor) {
                // The sector address doesn't take part in mode 2 parity.
                val v = if (mode2 && index < 4) 0 else s[off + 12 + index].toInt() and 0xFF
                index += inc
                if (index >= size) index -= size
                a = F[a xor v]
                b = b xor v
            }
            a = B[F[a] xor b]
            s[dest + i] = a.toByte()
            s[dest + i + major] = (a xor b).toByte()
        }
    }
}
