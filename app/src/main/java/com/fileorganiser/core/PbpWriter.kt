package com.fileorganiser.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.coroutines.coroutineContext

/**
 * Writes PlayStation games (one or up to five discs) into a single EBOOT-style .pbp file,
 * in the popstation layout that RetroArch (PCSX ReARMed, Beetle PSX), DuckStation and
 * ePSXe read.
 *
 * File layout:
 * ```
 * 0x00          PBP header ("\0PBP", version, 8 section offsets)
 * 0x28          PARAM.SFO
 *               (ICON0/ICON1/PIC0/PIC1/SND0/DATA.PSP: empty)
 * DATA.PSAR     single disc : PSISOIMG0000 block
 *               multi disc  : PSTITLEIMG000000 header, disc offsets at +0x200,
 *                             then one PSISOIMG0000 block per disc
 * PSISOIMG block:
 *   +0x000      "PSISOIMG0000", +0x00C end-of-data offset
 *   +0x400      disc serial, e.g. "_SLUS_00594"
 *   +0x800      TOC (10-byte Q-subchannel style entries)
 *   +0xBFC      offset of the disc data from the block start (DuckStation relies on it)
 *   +0x4000     block index: 32-byte entries {u32 offset, u32 size, 24 x 0}
 *   +0x100000   disc data: blocks of 16 raw sectors (0x9300 bytes), raw-deflated;
 *               a block whose size is exactly 0x9300 is stored uncompressed
 * ```
 *
 * PBPs written here contain no PSP executable (DATA.PSP), so they are for emulators, not
 * for running on real PSP hardware.
 */
class PbpWriter(
    /** 0 = store uncompressed, 1..9 = deflate level. */
    private val compressionLevel: Int = 6,
    private val parallelism: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
) {
    data class Disc(val layout: DiscLayout, val serial: String)

    fun interface Progress {
        fun onProgress(discIndex: Int, bytesDone: Long, bytesTotal: Long)
    }

    /** Returns the SHA-256 of each disc's sectors as read from the source, for [DiscVerifier]. */
    suspend fun write(out: SeekableByteChannel, title: String, discs: List<Disc>, progress: Progress): List<ByteArray> {
        val digests = discs.map { MessageDigest.getInstance("SHA-256") }
        require(discs.isNotEmpty()) { "No discs" }
        if (discs.size > MAX_DISCS) {
            throw ConversionException("A PBP can hold at most $MAX_DISCS discs (this game has ${discs.size})")
        }
        for ((i, disc) in discs.withIndex()) {
            val blocks = blockCount(disc.layout)
            if (blocks >= MAX_INDEX_ENTRIES) throw ConversionException("Disc ${i + 1} is too large for a PBP")
        }

        val writer = ChannelWriter(out)
        val sfo = ParamSfo.build(title, discs.first().serial)
        val sfoOffset = PBP_HEADER_SIZE
        val afterSfo = sfoOffset + sfo.size
        val psarOffset = align(afterSfo.toLong(), 0x100)

        // --- PBP header + PARAM.SFO --------------------------------------------------
        val header = le(PBP_HEADER_SIZE)
            .put(byteArrayOf(0, 'P'.code.toByte(), 'B'.code.toByte(), 'P'.code.toByte()))
            .putInt(0x00010000)
            .putInt(sfoOffset)     // PARAM.SFO
            .putInt(afterSfo)      // ICON0.PNG
            .putInt(afterSfo)      // ICON1.PMF
            .putInt(afterSfo)      // PIC0.PNG
            .putInt(afterSfo)      // PIC1.PNG
            .putInt(afterSfo)      // SND0.AT3
            .putInt(afterSfo)      // DATA.PSP
            .putInt(psarOffset.toInt()) // DATA.PSAR
        writer.writeAt(0, header.array())
        writer.writeAt(sfoOffset.toLong(), sfo)
        writer.writeZeros(afterSfo.toLong(), psarOffset - afterSfo)

        val totalBytes = discs.sumOf { it.layout.totalBytes }
        var bytesBefore = 0L

        if (discs.size == 1) {
            writeDisc(writer, psarOffset, discs[0], digests[0]) { done ->
                progress.onProgress(0, done, totalBytes)
            }
        } else {
            // --- PSTITLEIMG header ----------------------------------------------------
            writer.writeZeros(psarOffset, TITLE_HEADER_SIZE)
            writer.writeAt(psarOffset, "PSTITLEIMG000000".toByteArray(Charsets.US_ASCII))
            var discStart = psarOffset + TITLE_HEADER_SIZE
            val discOffsets = IntArray(MAX_DISCS)
            for ((i, disc) in discs.withIndex()) {
                discStart = align(discStart, DISC_ALIGN)
                discOffsets[i] = (discStart - psarOffset).toInt()
                val base = bytesBefore
                discStart = writeDisc(writer, discStart, disc, digests[i]) { done ->
                    progress.onProgress(i, base + done, totalBytes)
                }
                bytesBefore += disc.layout.totalBytes
            }
            val table = le(MAX_DISCS * 4)
            discOffsets.forEach { table.putInt(it) }
            writer.writeAt(psarOffset + 0x200, table.array())
        }
        return digests.map { it.digest() }
    }

    /** Writes one PSISOIMG block at [start]; returns the file offset just past it. */
    private suspend fun writeDisc(
        writer: ChannelWriter,
        start: Long,
        disc: Disc,
        digest: MessageDigest,
        onBytes: (Long) -> Unit,
    ): Long {
        val layout = disc.layout
        writer.writeZeros(start, ISO_DATA_OFFSET.toLong())
        writer.writeAt(start, "PSISOIMG0000".toByteArray(Charsets.US_ASCII))
        writer.writeAt(start + 0x400, serialTag(disc.serial))
        writer.writeAt(start + 0x800, buildToc(layout))
        writer.writeAt(start + 0xBFC, le(4).putInt(ISO_DATA_OFFSET).array())

        val blockCount = blockCount(layout)
        val offsets = LongArray(blockCount)
        val sizes = IntArray(blockCount)
        var dataPos = 0L // relative to start + ISO_DATA_OFFSET

        val batchSize = parallelism * 4
        val buffers = Array(batchSize) { ByteArray(BLOCK_SIZE) }
        val deflaters = if (compressionLevel > 0) Array(batchSize) { Deflater(compressionLevel, true) } else null
        val outBuffers = Array(batchSize) { ByteArray(BLOCK_SIZE + 1024) }

        try {
            layout.openReader().use { reader ->
                var block = 0
                var sectorsDone = 0L
                while (block < blockCount) {
                    coroutineContext.ensureActive()
                    // Read a batch of blocks sequentially.
                    var n = 0
                    while (n < batchSize && block + n < blockCount) {
                        val buf = buffers[n]
                        val sectors = reader.read(buf)
                        if (sectors < BLOCK_SECTORS) buf.fill(0, sectors * RAW_SECTOR_SIZE, BLOCK_SIZE)
                        digest.update(buf, 0, sectors * RAW_SECTOR_SIZE)
                        sectorsDone += sectors
                        n++
                    }
                    // Compress the batch in parallel.
                    val results: List<Pair<ByteArray, Int>> = if (deflaters == null) {
                        (0 until n).map { buffers[it] to BLOCK_SIZE }
                    } else coroutineScope {
                        (0 until n).map { i ->
                            async(Dispatchers.Default) { compress(buffers[i], deflaters[i], outBuffers[i]) }
                        }.awaitAll()
                    }
                    // Write them in order.
                    for ((data, size) in results) {
                        offsets[block] = dataPos
                        sizes[block] = size
                        writer.writeAt(start + ISO_DATA_OFFSET + dataPos, data, size)
                        dataPos += size
                        block++
                    }
                    onBytes(minOf(sectorsDone, layout.totalSectors) * RAW_SECTOR_SIZE)
                }
            }
        } finally {
            deflaters?.forEach { it.end() }
        }

        // Block index, plus a terminating entry (size 0) whose offset marks the end of
        // the data so readers can size the final block.
        val index = le((blockCount + 1) * INDEX_ENTRY_SIZE)
        for (i in 0 until blockCount) {
            index.putInt(offsets[i].toInt()).putInt(sizes[i]).put(ByteArray(INDEX_ENTRY_SIZE - 8))
        }
        index.putInt(dataPos.toInt()).putInt(0).put(ByteArray(INDEX_ENTRY_SIZE - 8))
        writer.writeAt(start + INDEX_OFFSET, index.array())

        val end = start + ISO_DATA_OFFSET + dataPos
        if (end > 0xFFFFFFFFL) throw ConversionException("The PBP would be larger than 4 GB, which the format can't address")
        writer.writeAt(start + 0x0C, le(4).putInt((end - start).toInt()).array())
        return end
    }

    /** Raw-deflates one block; falls back to storing it when compression doesn't help. */
    private fun compress(input: ByteArray, deflater: Deflater, out: ByteArray): Pair<ByteArray, Int> {
        deflater.reset()
        deflater.setInput(input, 0, BLOCK_SIZE)
        deflater.finish()
        var size = 0
        while (!deflater.finished() && size < out.size) {
            size += deflater.deflate(out, size, out.size - size)
        }
        return if (!deflater.finished() || size >= BLOCK_SIZE) input to BLOCK_SIZE else out to size
    }

    companion object {
        const val MAX_DISCS = 5
        const val BLOCK_SECTORS = 16
        const val BLOCK_SIZE = BLOCK_SECTORS * RAW_SECTOR_SIZE // 0x9300
        private const val PBP_HEADER_SIZE = 0x28
        private const val TITLE_HEADER_SIZE = 0x8000L
        private const val DISC_ALIGN = 0x8000L
        private const val ISO_DATA_OFFSET = 0x100000
        private const val INDEX_OFFSET = 0x4000
        private const val INDEX_ENTRY_SIZE = 32
        const val MAX_INDEX_ENTRIES = (ISO_DATA_OFFSET - INDEX_OFFSET) / INDEX_ENTRY_SIZE

        fun blockCount(layout: DiscLayout): Int =
            ((layout.totalSectors + BLOCK_SECTORS - 1) / BLOCK_SECTORS).toInt()

        /** "SLUS00594" -> "_SLUS_00594" */
        fun serialTag(serial: String): ByteArray {
            val tag = if (serial.length == 9) "_" + serial.substring(0, 4) + "_" + serial.substring(4) else serial
            return tag.take(16).toByteArray(Charsets.US_ASCII)
        }

        /** Builds the PSISOIMG TOC: A0/A1/A2 points followed by one entry per track. */
        fun buildToc(layout: DiscLayout): ByteArray {
            val tracks = layout.tracks
            val out = ByteArrayOutputStream()
            fun ctrl(t: DiscLayout.TrackInfo) = if (t.type == TrackType.DATA) 0x41 else 0x01
            fun entry(control: Int, point: Int, msf: IntArray, pmsf: IntArray) {
                out.write(control); out.write(0); out.write(point)
                msf.forEach { out.write(it) }
                out.write(0)
                pmsf.forEach { out.write(it) }
            }
            val zero = intArrayOf(0, 0, 0)
            val first = tracks.first()
            val last = tracks.last()
            entry(ctrl(first), 0xA0, zero, intArrayOf(bcd(first.number), 0x20, 0)) // 0x20 = CD-ROM XA
            entry(ctrl(last), 0xA1, zero, intArrayOf(bcd(last.number), 0, 0))
            entry(ctrl(last), 0xA2, zero, bcdMsf(layout.totalSectors + 150))       // lead-out
            for ((i, t) in tracks.withIndex()) {
                val pregap = if (i == 0) zero else bcdMsf(t.pregapStart + 150)
                entry(ctrl(t), bcd(t.number), pregap, bcdMsf(t.start + 150))
            }
            return out.toByteArray()
        }

        private fun bcd(v: Int) = ((v / 10) shl 4) or (v % 10)

        private fun bcdMsf(sectors: Long): IntArray {
            val m = (sectors / (60 * FRAMES_PER_SECOND)).toInt()
            val s = ((sectors / FRAMES_PER_SECOND) % 60).toInt()
            val f = (sectors % FRAMES_PER_SECOND).toInt()
            return intArrayOf(bcd(m), bcd(s), bcd(f))
        }

        private fun align(v: Long, a: Long) = (v + a - 1) / a * a

        private fun le(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)
    }
}

/** Positional writes on top of a SeekableByteChannel. */
internal class ChannelWriter(private val channel: SeekableByteChannel) {
    private val zeros = ByteArray(64 * 1024)

    fun writeAt(position: Long, data: ByteArray, length: Int = data.size) {
        channel.position(position)
        val buf = ByteBuffer.wrap(data, 0, length)
        while (buf.hasRemaining()) channel.write(buf)
    }

    fun writeZeros(position: Long, count: Long) {
        var pos = position
        var remaining = count
        while (remaining > 0) {
            val n = minOf(remaining, zeros.size.toLong()).toInt()
            writeAt(pos, zeros, n)
            pos += n
            remaining -= n
        }
    }
}
