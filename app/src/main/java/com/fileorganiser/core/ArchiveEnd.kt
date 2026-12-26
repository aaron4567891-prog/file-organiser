package com.fileorganiser.core

import java.nio.channels.SeekableByteChannel
import java.util.zip.CRC32

/**
 * Looks at the end of an archive to see whether all of it is there. Unpacking alone can't tell: a RAR
 * cut off between two files, or without its last part, unpacks without any error.
 */
enum class ArchiveEnd {
    /** The archive has its proper ending. */
    COMPLETE,

    /** Another part should follow. */
    MORE_PARTS,

    /** Can't be told: it may be cut off, made by a very old program, or have no checksums. */
    UNKNOWN;

    companion object {
        private const val TAIL = 1024

        fun of(set: ArchiveSet<*>, source: SeekableByteChannel): ArchiveEnd {
            val size = minOf(source.size(), TAIL.toLong()).toInt()
            val tail = source.readAt(source.size() - size, size)
            val start = source.readAt(0, minOf(source.size(), 8L).toInt())
            source.position(0)
            val magic = String(start, Charsets.ISO_8859_1)
            return when {
                magic.startsWith("Rar!\u001A\u0007\u0001\u0000") -> rar5(tail)
                magic.startsWith("Rar!\u001A\u0007\u0000") -> rar4(tail)
                // A plain tar ends with empty blocks. Everything else can't be read without its end.
                set.volumes.first().extension == "tar" && !magic.startsWith("PK") && !magic.startsWith("7z") ->
                    if (size == TAIL && tail.all { it.toInt() == 0 }) COMPLETE else UNKNOWN
                // The library stops at the end of the tar, before the last checksum of these.
                magic.startsWith("BZh") && !set.isSingleFile -> UNKNOWN
                magic.startsWith("\u0028\u00B5\u002F\u00FD") -> UNKNOWN // zstd checksums are optional
                else -> COMPLETE
            }
        }

        /** End block: CRC32, size, type 5, flags, then a value whose lowest bit means "more parts". */
        internal fun rar5(tail: ByteArray): ArchiveEnd {
            for (i in tail.size - 8 downTo maxOf(0, tail.size - 64)) {
                val length = tail[i + 4].toInt()
                if (tail[i + 5].toInt() != 5 || length !in 3..32 || i + 5 + length > tail.size) continue
                val crc = CRC32().apply { update(tail, i + 4, 1 + length) }.value
                if (crc != (0 until 4).sumOf { (tail[i + it].toLong() and 0xFF) shl (8 * it) }) continue
                return if (tail[i + 4 + length].toInt() and 1 != 0) MORE_PARTS else COMPLETE
            }
            return UNKNOWN
        }

        /** End block: CRC16, type 0x7B, flags (lowest bit means "more parts"), size. */
        internal fun rar4(tail: ByteArray): ArchiveEnd {
            fun u16(i: Int) = (tail[i].toInt() and 0xFF) or ((tail[i + 1].toInt() and 0xFF) shl 8)
            for (i in tail.size - 7 downTo maxOf(0, tail.size - 64)) {
                val length = u16(i + 5)
                if (tail[i + 2].toInt() != 0x7B || length !in 7..32 || i + length > tail.size) continue
                val crc = CRC32().apply { update(tail, i + 2, length - 2) }.value.toInt() and 0xFFFF
                if (crc != u16(i)) continue
                return if (u16(i + 3) and 1 != 0) MORE_PARTS else COMPLETE
            }
            return UNKNOWN
        }
    }
}
