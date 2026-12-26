package com.fileorganiser.core

import kotlinx.coroutines.ensureActive
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import kotlin.coroutines.coroutineContext

/** Writes one disc as a single raw .bin with a matching .cue. */
object BinWriter {

    /** Returns the SHA-256 of the disc's sectors as read from the source. */
    suspend fun write(out: SeekableByteChannel, layout: DiscLayout, onBytes: (Long) -> Unit = {}): ByteArray {
        val writer = ChannelWriter(out)
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(RAW_SECTOR_SIZE * 256)
        var pos = 0L
        layout.openReader().use { reader ->
            while (true) {
                coroutineContext.ensureActive()
                val size = reader.read(buf) * RAW_SECTOR_SIZE
                if (size == 0) break
                digest.update(buf, 0, size)
                writer.writeAt(pos, buf, size)
                pos += size
                onBytes(pos)
            }
        }
        return digest.digest()
    }

    fun cueSheet(layout: DiscLayout, binName: String): String = buildString {
        append("FILE \"$binName\" BINARY\n")
        for (s in layout.trackSpans()) {
            val mode = if (s.track.type == TrackType.AUDIO) "AUDIO" else "MODE${layout.dataMode(s.track)}/2352"
            append("  TRACK %02d %s\n".format(java.util.Locale.ROOT, s.track.number, mode))
            if (s.first < s.track.start) append("    INDEX 00 ${msf(s.first)}\n")
            append("    INDEX 01 ${msf(s.track.start)}\n")
        }
    }

    private fun msf(sectors: Long) = "%02d:%02d:%02d".format(
        java.util.Locale.ROOT,
        sectors / (60 * FRAMES_PER_SECOND), sectors / FRAMES_PER_SECOND % 60, sectors % FRAMES_PER_SECOND,
    )
}
