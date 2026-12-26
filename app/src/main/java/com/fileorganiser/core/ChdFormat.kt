package com.fileorganiser.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** The parts of a CHD v5 file that CD and DVD images share. */
internal object ChdFormat {
    const val HEADER_SIZE = 124
    const val NONE = 4

    class Metadata(tag: String, val data: ByteArray) {
        val tag = tag.toByteArray(Charsets.US_ASCII)
    }

    /** Writes the metadata as a linked list at [start]; returns the offset just past it. */
    fun writeMetadata(writer: ChannelWriter, start: Long, metadata: List<Metadata>): Long {
        var pos = start
        metadata.forEachIndexed { i, m ->
            val end = pos + 16 + m.data.size
            writer.writeAt(
                pos,
                ByteBuffer.allocate(16 + m.data.size).put(m.tag).putInt((1 shl 24) or m.data.size)
                    .putLong(if (i < metadata.lastIndex) end else 0L).put(m.data).array(),
            )
            pos = end
        }
        return pos
    }

    /** The overall hash covers the data plus every (sorted) metadata hash. */
    fun writeHeader(
        writer: ChannelWriter, codecs: List<String>, logicalBytes: Long, mapOffset: Long,
        hunkSize: Int, unitSize: Int, rawSha1: ByteArray, metadata: List<Metadata>, metaOffset: Long = HEADER_SIZE.toLong(),
    ) {
        val overall = MessageDigest.getInstance("SHA-1").apply { update(rawSha1) }
        metadata.map { it.tag + MessageDigest.getInstance("SHA-1").digest(it.data) }
            .sortedBy { h -> h.joinToString("") { "%02x".format(it) } }
            .forEach { overall.update(it) }
        val header = ByteBuffer.allocate(HEADER_SIZE)
            .put("MComprHD".toByteArray(Charsets.US_ASCII)).putInt(HEADER_SIZE).putInt(5)
        for (i in 0 until 4) header.put(codecs.getOrNull(i)?.toByteArray(Charsets.US_ASCII) ?: ByteArray(4))
        header.putLong(logicalBytes).putLong(mapOffset).putLong(metaOffset)
            .putInt(hunkSize).putInt(unitSize).put(rawSha1).put(overall.digest())
        writer.writeAt(0, header.array())
    }

    /** The map of hunks stored back to back from offset [first]. */
    fun compressedMap(types: ByteArray, lengths: IntArray, crcs: ShortArray, first: Long): ByteArray {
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
        types.forEach { put(it.toInt(), 4) }
        val entry = ByteBuffer.allocate(12)
        var crc = 0xFFFF
        var offset = first
        for (i in types.indices) {
            if (types[i].toInt() != NONE) put(lengths[i], lengthBits)
            put(crcs[i].toInt(), 16)
            entry.clear()
            entry.putInt((types[i].toInt() shl 24) or lengths[i])
                .putShort((offset shr 32).toShort()).putInt(offset.toInt()).putShort(crcs[i])
            crc = ChdFile.crc16(entry.array(), 12, 0, crc)
            offset += lengths[i]
        }
        if (count > 0) put(0, 8 - count)
        val packed = out.toByteArray()
        return ByteBuffer.allocate(16 + packed.size).putInt(packed.size)
            .putShort((first shr 32).toShort()).putInt(first.toInt())
            .putShort(crc.toShort())
            .put(lengthBits.toByte()).put(0).put(0).put(0).put(packed).array()
    }
}
