package com.fileorganiser.core

import kotlinx.coroutines.ensureActive
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Reads a finished conversion back from storage and compares it with its source. */
object DiscVerifier {

    /** Throws unless [written] has the same tracks as [source] and sectors that hash to [expected]. */
    suspend fun verify(written: DiscLayout, source: DiscLayout, expected: ByteArray, onProgress: (Float) -> Unit = {}) {
        fun fail(what: String): Nothing = throw ConversionException("Verification failed: $what; the originals were kept")
        if (written.totalSectors != source.totalSectors) fail("the length is different")
        if (outline(written) != outline(source)) fail("the track list is different")
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(RAW_SECTOR_SIZE * 512)
        var done = 0L
        written.openReader().use { reader ->
            while (true) {
                coroutineContext.ensureActive()
                val n = reader.read(buf)
                if (n == 0) break
                digest.update(buf, 0, n * RAW_SECTOR_SIZE)
                done += n
                onProgress(done.toFloat() / written.totalSectors)
            }
        }
        if (!digest.digest().contentEquals(expected)) fail("the disc data is different")
    }

    private fun outline(layout: DiscLayout) =
        layout.trackSpans().map { listOf(it.track.number, it.track.type, it.first, it.track.start) }
}
