package com.fileorganiser.core

import kotlinx.coroutines.ensureActive
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.zip.Inflater
import kotlin.coroutines.coroutineContext

/** Reads a finished PBP back from storage and hashes the disc data in it. */
object PbpVerifier {

    /** Throws unless [input] holds exactly the discs whose digests [PbpWriter.write] returned. */
    suspend fun verify(input: SeekableByteChannel, expected: List<ByteArray>, onProgress: (Float) -> Unit = {}) {
        fun le(offset: Long, size: Int) = ByteBuffer.wrap(input.readAt(offset, size)).order(ByteOrder.LITTLE_ENDIAN)
        fun fail(what: String): Nothing = throw ConversionException("Verification failed: $what")

        val psar = le(36, 4).int.toLong() and 0xFFFFFFFFL
        val starts = if (String(input.readAt(psar, 10), Charsets.US_ASCII) == "PSTITLEIMG") {
            val table = le(psar + 0x200, PbpWriter.MAX_DISCS * 4)
            List(PbpWriter.MAX_DISCS) { table.int.toLong() and 0xFFFFFFFFL }.takeWhile { it != 0L }.map { psar + it }
        } else {
            listOf(psar)
        }
        if (starts.size != expected.size) fail("wrong number of discs")

        val inflater = Inflater(true)
        val block = ByteArray(PbpWriter.BLOCK_SIZE)
        try {
            for ((disc, start) in starts.withIndex()) {
                if (String(input.readAt(start, 12), Charsets.US_ASCII) != "PSISOIMG0000") fail("disc ${disc + 1} header")
                val data = start + (le(start + 0xBFC, 4).int.toLong() and 0xFFFFFFFFL)
                val index = le(start + 0x4000, PbpWriter.MAX_INDEX_ENTRIES * 32)
                val count = (0 until PbpWriter.MAX_INDEX_ENTRIES).firstOrNull { index.getInt(it * 32 + 4) == 0 } ?: 0
                val digest = MessageDigest.getInstance("SHA-256")
                for (i in 0 until count) {
                    val offset = index.getInt(i * 32).toLong() and 0xFFFFFFFFL
                    val size = index.getInt(i * 32 + 4)
                    if (size !in 1..block.size) fail("disc ${disc + 1} index")
                    val packed = input.readAt(data + offset, size)
                    if (size == block.size) {
                        digest.update(packed)
                    } else {
                        inflater.reset()
                        inflater.setInput(packed)
                        var n = 0
                        while (n < block.size) {
                            val got = try {
                                inflater.inflate(block, n, block.size - n)
                            } catch (e: java.util.zip.DataFormatException) {
                                fail("disc ${disc + 1} is damaged")
                            }
                            if (got == 0) fail("disc ${disc + 1} is damaged")
                            n += got
                        }
                        digest.update(block)
                    }
                    if (i % 256 == 0) {
                        coroutineContext.ensureActive()
                        onProgress((disc + i.toFloat() / count) / starts.size)
                    }
                }
                if (!digest.digest().contentEquals(expected[disc])) fail("disc ${disc + 1} doesn't match the original")
            }
        } finally {
            inflater.end()
        }
    }
}
