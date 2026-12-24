package com.fileorganiser.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds a PARAM.SFO for a PlayStation (POPS, category "ME") game. */
object ParamSfo {

    private sealed class Value {
        data class Str(val text: String, val maxLen: Int) : Value()
        data class Int32(val value: Int) : Value()
    }

    fun build(title: String, discId: String): ByteArray {
        val entries = sortedMapOf<String, Value>(
            "BOOTABLE" to Value.Int32(1),
            "CATEGORY" to Value.Str("ME", 4),
            "DISC_ID" to Value.Str(discId, 16),
            "DISC_VERSION" to Value.Str("1.00", 8),
            "PARENTAL_LEVEL" to Value.Int32(1),
            "PSP_SYSTEM_VER" to Value.Str("3.01", 8),
            "REGION" to Value.Int32(0x8000),
            "TITLE" to Value.Str(truncateUtf8(title, 127), 128),
        )

        // Key table: NUL-terminated names, padded to a 4-byte boundary.
        val keyTable = ByteArrayOutputStream()
        val keyOffsets = entries.keys.map { key ->
            keyTable.size().also { keyTable.write(key.toByteArray(Charsets.US_ASCII)); keyTable.write(0) }
        }
        while (keyTable.size() % 4 != 0) keyTable.write(0)

        val data = ByteArrayOutputStream()
        val index = ByteBuffer.allocate(entries.size * 16).order(ByteOrder.LITTLE_ENDIAN)
        entries.values.forEachIndexed { i, value ->
            index.putShort(keyOffsets[i].toShort())
            when (value) {
                is Value.Str -> {
                    val bytes = value.text.toByteArray(Charsets.UTF_8)
                    index.putShort(0x0204)           // UTF-8, NUL terminated
                    index.putInt(bytes.size + 1)     // used length incl. NUL
                    index.putInt(value.maxLen)       // reserved length
                    index.putInt(data.size())
                    data.write(bytes)
                    repeat(value.maxLen - bytes.size) { data.write(0) }
                }
                is Value.Int32 -> {
                    index.putShort(0x0404)
                    index.putInt(4)
                    index.putInt(4)
                    index.putInt(data.size())
                    data.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value.value).array())
                }
            }
        }

        val headerSize = 20
        val keyTableStart = headerSize + index.capacity()
        val dataTableStart = keyTableStart + keyTable.size()
        val header = ByteBuffer.allocate(headerSize).order(ByteOrder.LITTLE_ENDIAN)
            .put(byteArrayOf(0, 'P'.code.toByte(), 'S'.code.toByte(), 'F'.code.toByte()))
            .putInt(0x00000101)
            .putInt(keyTableStart)
            .putInt(dataTableStart)
            .putInt(entries.size)

        return ByteArrayOutputStream().apply {
            write(header.array())
            write(index.array())
            write(keyTable.toByteArray())
            write(data.toByteArray())
        }.toByteArray()
    }

    private fun truncateUtf8(text: String, maxBytes: Int): String {
        var s = text
        while (s.toByteArray(Charsets.UTF_8).size > maxBytes) s = s.dropLast(1)
        return s
    }
}
