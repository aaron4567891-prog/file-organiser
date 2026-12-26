package com.fileorganiser.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import org.tukaani.xz.LZMA2Options
import org.tukaani.xz.LZMAOutputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.coroutines.coroutineContext

/**
 * Writes one disc as a CHD v5 CD image, laid out like `chdman createcd` output:
 * 8 frames per hunk, LZMA or deflate for data and FLAC for CD audio.
 */
class ChdWriter(
    /** 0 = uncompressed, 1..3 = deflate, 4..9 = LZMA (smaller, slower). */
    private val compressionLevel: Int = 6,
    private val parallelism: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
) {
    private class Packed(val type: Int, val data: ByteArray, val crc: Int)

    /** Returns the SHA-256 of the disc's sectors as read from the source. */
    suspend fun write(out: SeekableByteChannel, layout: DiscLayout, onBytes: (Long) -> Unit = {}): ByteArray {
        val writer = ChannelWriter(out)
        val spans = layout.trackSpans()
        val frames = spans.sumOf { padded(it.sectors) }
        val hunkCount = ((frames + HUNK_FRAMES - 1) / HUNK_FRAMES).toInt()
        val compressed = compressionLevel > 0

        // --- metadata: one entry per track
        val metadata = spans.map { s ->
            val type = if (s.track.type == TrackType.AUDIO) "AUDIO" else "MODE${layout.dataMode(s.track)}_RAW"
            val pregap = s.track.start - s.first
            ("TRACK:${s.track.number} TYPE:$type SUBTYPE:NONE FRAMES:${s.sectors} PREGAP:$pregap " +
                "PGTYPE:${if (pregap > 0) "V$type" else "MODE1"} PGSUB:RW POSTGAP:0\u0000").toByteArray(Charsets.US_ASCII)
        }
        val mapSize = if (compressed) 0 else hunkCount * 4
        val metaOffset = HEADER_SIZE + mapSize
        var pos = metaOffset.toLong()
        metadata.forEachIndexed { i, m ->
            val next = if (i < metadata.lastIndex) pos + 16 + m.size else 0L
            writer.writeAt(pos, ByteBuffer.allocate(16 + m.size).put(TAG).putInt((1 shl 24) or m.size).putLong(next).put(m).array())
            pos += 16 + m.size
        }
        if (!compressed) { // stored hunks are addressed in whole hunks
            val aligned = (pos + HUNK_SIZE - 1) / HUNK_SIZE * HUNK_SIZE
            writer.writeZeros(pos, aligned - pos)
            pos = aligned
        }
        val firstOffset = pos

        // --- hunks
        val sectorDigest = MessageDigest.getInstance("SHA-256")
        val rawDigest = MessageDigest.getInstance("SHA-1")
        val types = IntArray(hunkCount)
        val lengths = IntArray(hunkCount)
        val offsets = LongArray(hunkCount)
        val crcs = IntArray(hunkCount)
        val batch = parallelism * 4
        val buffers = Array(batch) { ByteArray(HUNK_SIZE) }
        val audio = BooleanArray(batch)
        val packers = if (compressed) Array(batch) { HunkPacker(compressionLevel) } else null
        try {
            layout.openReader().use { reader ->
                val source = FrameSource(reader, spans, sectorDigest)
                var hunk = 0
                while (hunk < hunkCount) {
                    coroutineContext.ensureActive()
                    val n = minOf(batch, hunkCount - hunk)
                    for (i in 0 until n) {
                        audio[i] = source.fill(buffers[i])
                        val used = minOf(HUNK_FRAMES.toLong(), frames - (hunk + i).toLong() * HUNK_FRAMES).toInt()
                        rawDigest.update(buffers[i], 0, used * FRAME_SIZE)
                    }
                    val packed = if (packers == null) (0 until n).map { Packed(NONE, buffers[it], 0) }
                    else coroutineScope {
                        (0 until n).map { i -> async(Dispatchers.Default) { packers[i].pack(buffers[i], audio[i]) } }.awaitAll()
                    }
                    for (p in packed) {
                        types[hunk] = p.type; lengths[hunk] = p.data.size; offsets[hunk] = pos; crcs[hunk] = p.crc
                        writer.writeAt(pos, p.data)
                        pos += p.data.size
                        hunk++
                    }
                    onBytes(source.sectorsRead * RAW_SECTOR_SIZE)
                }
            }
        } finally {
            packers?.forEach { it.close() }
        }

        // --- hunk map
        val mapOffset: Long
        if (compressed) {
            mapOffset = pos
            writer.writeAt(pos, compressedMap(types, lengths, offsets, crcs, firstOffset))
        } else {
            mapOffset = HEADER_SIZE.toLong()
            val map = ByteBuffer.allocate(mapSize)
            offsets.forEach { map.putInt((it / HUNK_SIZE).toInt()) }
            writer.writeAt(mapOffset, map.array())
        }

        // --- header; the overall hash covers the data plus every (sorted) metadata hash
        val rawSha1 = rawDigest.digest()
        val overall = MessageDigest.getInstance("SHA-1").apply { update(rawSha1) }
        metadata.map { TAG + MessageDigest.getInstance("SHA-1").digest(it) }
            .sortedBy { h -> h.joinToString("") { "%02x".format(it) } }
            .forEach { overall.update(it) }
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .put("MComprHD".toByteArray(Charsets.US_ASCII)).putInt(HEADER_SIZE).putInt(5)
        CODECS.forEach { header.put(if (compressed) it.toByteArray(Charsets.US_ASCII) else ByteArray(4)) }
        header.putInt(0)
            .putLong(frames * FRAME_SIZE).putLong(mapOffset).putLong(metaOffset.toLong())
            .putInt(HUNK_SIZE).putInt(FRAME_SIZE)
            .put(rawSha1).put(overall.digest())
        writer.writeAt(0, header.array())
        return sectorDigest.digest()
    }

    /** Turns the disc's sectors into CHD frames: big-endian audio, tracks padded to 4 frames. */
    private class FrameSource(
        private val reader: SectorReader,
        private val spans: List<DiscLayout.TrackSpan>,
        private val digest: MessageDigest,
    ) {
        private val sector = ByteArray(RAW_SECTOR_SIZE)
        private var span = 0
        private var frame = 0L
        var sectorsRead = 0L
            private set

        /** Fills one hunk; returns true when it holds nothing but audio. */
        fun fill(hunk: ByteArray): Boolean {
            hunk.fill(0)
            var allAudio = true
            for (f in 0 until HUNK_FRAMES) {
                while (span < spans.size && frame == padded(spans[span].sectors)) { span++; frame = 0 }
                val s = spans.getOrNull(span) ?: break
                val isAudio = s.track.type == TrackType.AUDIO
                if (!isAudio) allAudio = false
                if (frame++ >= s.sectors) continue
                if (reader.read(sector) != 1) throw ConversionException("Unexpected end of disc")
                digest.update(sector)
                sectorsRead++
                val dst = f * FRAME_SIZE
                if (isAudio) {
                    for (k in 0 until RAW_SECTOR_SIZE step 2) {
                        hunk[dst + k] = sector[k + 1]
                        hunk[dst + k + 1] = sector[k]
                    }
                } else {
                    System.arraycopy(sector, 0, hunk, dst, RAW_SECTOR_SIZE)
                }
            }
            return allAudio
        }
    }

    private class HunkPacker(private val level: Int) {
        private val base = ByteArray(HUNK_FRAMES * RAW_SECTOR_SIZE)
        private val check = ByteArray(RAW_SECTOR_SIZE)
        private val deflater = Deflater(level, true)
        private val flac by lazy { FlacEncoder() }
        private val subcode = deflate(ByteArray(HUNK_FRAMES * (FRAME_SIZE - RAW_SECTOR_SIZE)))

        fun pack(hunk: ByteArray, audio: Boolean): Packed {
            val crc = ChdFile.crc16(hunk, HUNK_SIZE)
            for (f in 0 until HUNK_FRAMES) {
                System.arraycopy(hunk, f * FRAME_SIZE, base, f * RAW_SECTOR_SIZE, RAW_SECTOR_SIZE)
            }
            val type: Int
            val data: ByteArray
            if (audio) {
                type = FLAC
                data = flac.encode(base, base.size) + subcode
            } else {
                val flags = stripEcc()
                val lzma = level >= 4
                type = if (lzma) LZMA else DEFLATE
                val packed = if (lzma) lzma(base) else deflate(base)
                if (packed.size > 0xFFFF) return Packed(NONE, hunk.copyOf(), crc)
                data = byteArrayOf(flags.toByte(), (packed.size shr 8).toByte(), packed.size.toByte()) + packed + subcode
            }
            return if (data.size >= HUNK_SIZE) Packed(NONE, hunk.copyOf(), crc) else Packed(type, data, crc)
        }

        /** Blanks the sync and parity of every sector where they can be rebuilt exactly. */
        private fun stripEcc(): Int {
            var flags = 0
            for (f in 0 until HUNK_FRAMES) {
                val off = f * RAW_SECTOR_SIZE
                System.arraycopy(base, off, check, 0, RAW_SECTOR_SIZE)
                CdEcc.restore(check, 0)
                if ((0 until 12).any { check[it] != base[off + it] }) continue
                if ((ECC_START until RAW_SECTOR_SIZE).any { check[it] != base[off + it] }) continue
                base.fill(0, off, off + 12)
                base.fill(0, off + ECC_START, off + RAW_SECTOR_SIZE)
                flags = flags or (1 shl f)
            }
            return flags
        }

        private fun lzma(src: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(src.size)
            val options = LZMA2Options(level).apply { dictSize = 1 shl 15 } // covers a whole hunk
            LZMAOutputStream(out, options, false).use { it.write(src) }
            return out.toByteArray()
        }

        private fun deflate(src: ByteArray): ByteArray {
            deflater.reset()
            deflater.setInput(src)
            deflater.finish()
            val out = ByteArrayOutputStream(src.size)
            val buf = ByteArray(8192)
            while (!deflater.finished()) out.write(buf, 0, deflater.deflate(buf))
            return out.toByteArray()
        }

        fun close() = deflater.end()
    }

    private fun compressedMap(types: IntArray, lengths: IntArray, offsets: LongArray, crcs: IntArray, first: Long): ByteArray {
        val lengthBits = 32 - Integer.numberOfLeadingZeros(lengths.maxOrNull() ?: 0)
        val out = ByteArrayOutputStream()
        var acc = 0L
        var count = 0
        fun put(v: Int, bits: Int) {
            acc = (acc shl bits) or (v.toLong() and ((1L shl bits) - 1))
            count += bits
            while (count >= 8) { count -= 8; out.write((acc ushr count).toInt()) }
        }
        repeat(16) { put(4, 4) }      // Huffman tree: all 16 symbols are 4 bits, so codes equal symbols
        types.forEach { put(it, 4) }
        val raw = ByteBuffer.allocate(types.size * 12)
        for (i in types.indices) {
            if (types[i] != NONE) put(lengths[i], lengthBits)
            put(crcs[i], 16)
            raw.putInt((types[i] shl 24) or lengths[i])
                .putShort((offsets[i] shr 32).toShort()).putInt(offsets[i].toInt()).putShort(crcs[i].toShort())
        }
        if (count > 0) put(0, 8 - count)
        val packed = out.toByteArray()
        return ByteBuffer.allocate(16 + packed.size).putInt(packed.size)
            .putShort((first shr 32).toShort()).putInt(first.toInt())
            .putShort(ChdFile.crc16(raw.array(), raw.capacity()).toShort())
            .put(lengthBits.toByte()).put(0).put(0).put(0).put(packed).array()
    }

    private companion object {
        const val FRAME_SIZE = RAW_SECTOR_SIZE + 96
        const val HUNK_FRAMES = 8
        const val HUNK_SIZE = HUNK_FRAMES * FRAME_SIZE
        const val HEADER_SIZE = 124
        const val ECC_START = 0x81C
        const val LZMA = 0
        const val DEFLATE = 1
        const val FLAC = 2
        const val NONE = 4
        val CODECS = listOf("cdlz", "cdzl", "cdfl")
        val TAG = "CHT2".toByteArray(Charsets.US_ASCII)

        fun padded(sectors: Long) = (sectors + 3) / 4 * 4
    }
}
