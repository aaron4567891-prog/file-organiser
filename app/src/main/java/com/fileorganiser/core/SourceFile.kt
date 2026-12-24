package com.fileorganiser.core

import java.io.EOFException
import java.io.InputStream
import java.nio.channels.SeekableByteChannel

/**
 * A readable file, independent of where it lives (java.io.File in tests,
 * a Storage Access Framework document on Android).
 */
interface SourceFile {
    val name: String
    val length: Long
    fun openStream(): InputStream

    /** Random access, needed for compressed images (CHD). */
    fun openChannel(): SeekableByteChannel
}

/** Resolves a file name referenced by a cue sheet (relative to the cue's folder). */
fun interface FileResolver {
    fun resolve(name: String): SourceFile?
}

internal fun InputStream.skipFully(count: Long) {
    var remaining = count
    while (remaining > 0) {
        val skipped = skip(remaining)
        if (skipped > 0) {
            remaining -= skipped
        } else {
            // skip() may legally return 0; fall back to reading.
            if (read() < 0) throw EOFException("Unexpected end of file while seeking")
            remaining--
        }
    }
}

/** Reads until [buf] is full or the stream ends; returns the number of bytes read. */
internal fun InputStream.readUpTo(buf: ByteArray, off: Int = 0, len: Int = buf.size - off): Int {
    var total = 0
    while (total < len) {
        val n = read(buf, off + total, len - total)
        if (n < 0) break
        total += n
    }
    return total
}

class ConversionException(message: String, cause: Throwable? = null) : Exception(message, cause)
