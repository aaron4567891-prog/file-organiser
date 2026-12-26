package com.fileorganiser.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/** Reads the disc images inside a PS1 .pbp (see [PbpWriter] for the file layout). */
class PbpFile private constructor(private val file: SourceFile, val discs: List<Disc>) {

    val name: String get() = file.name

    class Disc internal constructor(
        private val file: SourceFile,
        private val dataStart: Long,
        private val offsets: LongArray,
        private val sizes: IntArray,
        val totalSectors: Long,
        val tracks: List<DiscLayout.TrackInfo>,
    ) {
        /** Streams raw 2352-byte sectors from [startSector] to the end of the disc. */
        internal fun openStream(startSector: Long): InputStream = BlockStream(startSector)

        private inner class BlockStream(startSector: Long) : InputStream() {
            private val channel = file.openChannel()
            private val inflater = Inflater(true)
            private var block = (startSector / PbpWriter.BLOCK_SECTORS).toInt()
            private val buf = ByteArray(PbpWriter.BLOCK_SIZE)
            private var pos = buf.size
            private var skip = (startSector % PbpWriter.BLOCK_SECTORS).toInt() * RAW_SECTOR_SIZE

            override fun read(): Int {
                val one = ByteArray(1)
                return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
            }

            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                if (pos == buf.size) {
                    if (block >= sizes.size) return -1
                    load(block++)
                    pos = skip
                    skip = 0
                }
                val n = minOf(len, buf.size - pos)
                System.arraycopy(buf, pos, b, off, n)
                pos += n
                return n
            }

            private fun load(i: Int) {
                val packed = channel.readAt(dataStart + offsets[i], sizes[i])
                if (packed.size == buf.size) {
                    System.arraycopy(packed, 0, buf, 0, buf.size)
                    return
                }
                inflater.reset()
                inflater.setInput(packed)
                var n = 0
                while (n < buf.size) {
                    val got = try {
                        inflater.inflate(buf, n, buf.size - n)
                    } catch (e: DataFormatException) {
                        throw ConversionException("${file.name} is damaged", e)
                    }
                    if (got == 0) throw ConversionException("${file.name} is damaged")
                    n += got
                }
            }

            override fun close() {
                inflater.end()
                channel.close()
            }
        }
    }

    companion object {
        private const val INDEX_START = 0x4000

        fun open(file: SourceFile): PbpFile = file.openChannel().use { ch ->
            val starts = discStarts(ch, file.name)
            PbpFile(file, starts.mapIndexed { i, s -> readDisc(ch, file, s, "disc ${i + 1} of ${file.name}") })
        }

        /** How many discs a PBP holds; 1 when it can't be read. */
        fun countDiscs(file: SourceFile): Int = try {
            file.openChannel().use { discStarts(it, file.name).size }.coerceAtLeast(1)
        } catch (e: Exception) {
            1
        }

        private fun discStarts(ch: SeekableByteChannel, name: String): List<Long> {
            val head = le(ch, 0, 40)
            if (head.getInt(0) != 0x50425000) throw ConversionException("$name is not a PBP file")
            val psar = u32(head, 36)
            return when {
                String(ch.readAt(psar, 12), Charsets.US_ASCII) == "PSISOIMG0000" -> listOf(psar)
                String(ch.readAt(psar, 10), Charsets.US_ASCII) == "PSTITLEIMG" -> {
                    val table = le(ch, psar + 0x200, PbpWriter.MAX_DISCS * 4)
                    (0 until PbpWriter.MAX_DISCS).map { u32(table, it * 4) }.takeWhile { it != 0L }.map { psar + it }
                }
                else -> throw ConversionException("$name doesn't hold a PlayStation 1 disc")
            }
        }

        private fun readDisc(ch: SeekableByteChannel, file: SourceFile, start: Long, what: String): Disc {
            if (String(ch.readAt(start, 12), Charsets.US_ASCII) != "PSISOIMG0000") {
                throw ConversionException("Can't read $what")
            }
            val head = le(ch, start, INDEX_START)
            if (head.getInt(0x400) == 0x44475000) { // "\0PGD"
                throw ConversionException("${file.name} is an encrypted PlayStation Store file, which can't be converted")
            }

            // --- block index
            val index = le(ch, start + INDEX_START, minOf(PbpWriter.MAX_INDEX_ENTRIES * 32L, file.length - start - INDEX_START).toInt())
            val offsets = ArrayList<Long>()
            val sizes = ArrayList<Int>()
            for (i in 0 until index.capacity() / 32) {
                val size = index.getInt(i * 32 + 4) and 0xFFFF // the upper half can hold flags
                if (size == 0) break
                if (size > PbpWriter.BLOCK_SIZE) throw ConversionException("Can't read the block index of $what")
                offsets += u32(index, i * 32)
                sizes += size
            }
            val stored = sizes.size.toLong() * PbpWriter.BLOCK_SECTORS
            if (stored == 0L) throw ConversionException("$what is empty")

            // --- table of contents
            fun bcd(off: Int) = head.get(off).toInt().let { ((it shr 4) and 0xF) * 10 + (it and 0xF) }
            fun msf(off: Int) = (bcd(off) * 60L + bcd(off + 1)) * FRAMES_PER_SECOND + bcd(off + 2) - 150
            val points = (0 until 3).map { head.get(0x800 + it * 10 + 2).toInt() and 0xFF }
            if (points != listOf(0xA0, 0xA1, 0xA2)) throw ConversionException("Can't read the track list of $what")
            val first = bcd(0x800 + 7)
            val last = bcd(0x800 + 17)
            val leadOut = msf(0x800 + 27)
            if (first !in 1..last || last > 99) throw ConversionException("Can't read the track list of $what")
            // The last block is padded, so the lead-out gives the exact length. PlayStation Store files
            // keep CD audio elsewhere, which leaves the blocks far short of the lead-out.
            val total = when {
                leadOut > stored + 150 -> throw ConversionException("$what keeps its CD audio in a format that can't be converted")
                leadOut > stored || leadOut <= stored - PbpWriter.BLOCK_SECTORS -> stored
                else -> leadOut
            }
            val tracks = mutableListOf<DiscLayout.TrackInfo>()
            for (i in 0..last - first) {
                val e = 0x800 + 30 + i * 10
                val number = bcd(e + 2)
                val index1 = msf(e + 7)
                val previous = tracks.lastOrNull()?.start ?: 0
                if (number != first + i || index1 !in previous until total) {
                    throw ConversionException("Can't read the track list of $what")
                }
                val index0 = msf(e + 3)
                val pregap = if (i == 0) 0 else if (index0 in previous..index1) index0 else index1
                val type = if (head.get(e).toInt() and 0x40 != 0) TrackType.DATA else TrackType.AUDIO
                tracks += DiscLayout.TrackInfo(number, type, pregap, index1)
            }
            val dataOffset = u32(head, 0xBFC).takeIf { it != 0L } ?: 0x100000L
            return Disc(file, start + dataOffset, offsets.toLongArray(), sizes.toIntArray(), total, tracks)
        }

        private fun le(ch: SeekableByteChannel, offset: Long, size: Int) =
            ByteBuffer.wrap(ch.readAt(offset, size)).order(ByteOrder.LITTLE_ENDIAN)

        private fun u32(b: ByteBuffer, off: Int) = b.getInt(off).toLong() and 0xFFFFFFFFL
    }
}
