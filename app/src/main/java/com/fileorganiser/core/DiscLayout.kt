package com.fileorganiser.core

import java.io.InputStream

/**
 * A disc flattened into one contiguous run of raw 2352-byte sectors, the way it is
 * stored inside a PBP: logical sector 0 = MSF 00:02:00.
 */
class DiscLayout private constructor(
    val segments: List<Segment>,
    val tracks: List<TrackInfo>,
) {
    sealed class Segment {
        abstract val sectors: Long

        /** [sectors] sectors of [file], starting at sector [startSector] of that file. */
        data class FileRange(val file: SourceFile, val startSector: Long, override val sectors: Long) : Segment()

        /** [sectors] sectors of a CHD track; [swap] converts its big-endian audio. */
        data class ChdRange(
            val chd: ChdFile, val startSector: Long, override val sectors: Long, val swap: Boolean,
        ) : Segment()

        /** Silence / empty sectors that exist on the disc but not in any file (cue PREGAP). */
        data class Zero(override val sectors: Long) : Segment()
    }

    data class TrackInfo(
        val number: Int,
        val type: TrackType,
        /** Logical sector where this track's pregap (INDEX 00) starts. */
        val pregapStart: Long,
        /** Logical sector of INDEX 01. */
        val start: Long,
    )

    val totalSectors: Long = segments.sumOf { it.sectors }
    val totalBytes: Long get() = totalSectors * RAW_SECTOR_SIZE

    /** Opens a sequential reader over every logical sector of the disc. */
    fun openReader(): SectorReader = SectorReader(segments)

    /** Reads one logical sector (random access, opens the underlying file each time). */
    fun readSector(lba: Long): ByteArray? {
        if (lba < 0 || lba >= totalSectors) return null
        var base = 0L
        for (seg in segments) {
            if (lba < base + seg.sectors) {
                val buf = ByteArray(RAW_SECTOR_SIZE)
                if (seg is Segment.ChdRange) {
                    seg.chd.openStream(seg.startSector + (lba - base), 1, seg.swap).use { it.readUpTo(buf) }
                } else if (seg is Segment.FileRange) {
                    seg.file.openStream().use { input ->
                        input.skipFully((seg.startSector + (lba - base)) * RAW_SECTOR_SIZE)
                        input.readUpTo(buf)
                    }
                }
                return buf
            }
            base += seg.sectors
        }
        return null
    }

    companion object {

        /** Builds a layout from a cue sheet; every track must use raw 2352-byte sectors. */
        fun fromCue(cue: CueSheet, resolver: FileResolver): DiscLayout {
            val segments = mutableListOf<Segment>()
            val tracks = mutableListOf<TrackInfo>()
            var position = 0L

            for (cueFile in cue.files) {
                if (cueFile.tracks.isEmpty()) continue
                val file = resolver.resolve(cueFile.name)
                    ?: throw ConversionException("Missing file referenced by cue: ${cueFile.name}")
                cueFile.tracks.firstOrNull { it.sectorSize != RAW_SECTOR_SIZE }?.let {
                    throw ConversionException(
                        "Track ${it.number} is ${it.modeText}; PBP needs raw 2352-byte sectors (MODE2/2352 / AUDIO)"
                    )
                }
                val fileSectors = file.length / RAW_SECTOR_SIZE
                if (fileSectors == 0L) throw ConversionException("${cueFile.name} is empty")

                for ((i, track) in cueFile.tracks.withIndex()) {
                    // The range of the file that belongs to this track.
                    val rangeStart = if (i == 0) 0L else (track.index0 ?: track.index1)
                    val rangeEnd = if (i == cueFile.tracks.lastIndex) {
                        fileSectors
                    } else {
                        val next = cueFile.tracks[i + 1]
                        next.index0 ?: next.index1
                    }
                    if (rangeEnd < rangeStart || rangeStart > fileSectors) {
                        throw ConversionException("Track ${track.number} positions are outside ${cueFile.name}")
                    }

                    var pregapStart = position + ((track.index0 ?: track.index1) - rangeStart).coerceAtLeast(0)
                    if (track.pregap > 0) {
                        // PREGAP: silence that isn't in the file. Insert it so timings stay right.
                        pregapStart = position
                        segments += Segment.Zero(track.pregap)
                        position += track.pregap
                    }
                    val start = position + (track.index1 - rangeStart)
                    tracks += TrackInfo(track.number, track.type, pregapStart, start)

                    val count = (rangeEnd - rangeStart).coerceAtMost(fileSectors - rangeStart)
                    if (count > 0) {
                        segments += Segment.FileRange(file, rangeStart, count)
                        position += count
                    }
                }
            }
            if (tracks.isEmpty()) throw ConversionException("Cue sheet has no tracks")
            if (tracks.first().type != TrackType.DATA) {
                throw ConversionException("Track 1 is not a data track; not a PlayStation disc")
            }
            return DiscLayout(mergeAdjacent(segments), tracks)
        }

        /** Builds a layout from the track list stored in a CHD. */
        fun fromChd(chd: ChdFile): DiscLayout {
            val segments = mutableListOf<Segment>()
            val tracks = mutableListOf<TrackInfo>()
            var position = 0L
            for ((i, t) in chd.tracks.withIndex()) {
                val audio = t.type == "AUDIO"
                if (!audio && t.type !in setOf("MODE2_RAW", "MODE1_RAW")) {
                    throw ConversionException("Track ${t.number} of ${chd.name} is ${t.type}; PBP needs raw 2352-byte sectors")
                }
                val pregapStart = position
                // Track 1's own 2-second lead-in is implied and never part of the image.
                if (!t.pregapStored && t.pregap > 0 && i > 0) {
                    segments += Segment.Zero(t.pregap)
                    position += t.pregap
                }
                val start = position + if (t.pregapStored) t.pregap else 0
                tracks += TrackInfo(t.number, if (audio) TrackType.AUDIO else TrackType.DATA, pregapStart, start)
                segments += Segment.ChdRange(chd, t.startFrame, t.frames, audio)
                position += t.frames
                if (t.postgap > 0) {
                    segments += Segment.Zero(t.postgap)
                    position += t.postgap
                }
            }
            if (tracks.first().type != TrackType.DATA) {
                throw ConversionException("Track 1 is not a data track; not a PlayStation disc")
            }
            return DiscLayout(mergeAdjacent(segments), tracks)
        }

        /** A bare .bin/.img/.iso with no cue: one raw MODE2/2352 data track. */
        fun fromRawImage(file: SourceFile): DiscLayout {
            if (file.length == 0L || file.length % RAW_SECTOR_SIZE != 0L) {
                throw ConversionException(
                    "${file.name} is not a raw 2352-byte sector image (a 2048-byte .iso can't be turned into a PBP)"
                )
            }
            val sectors = file.length / RAW_SECTOR_SIZE
            return DiscLayout(
                listOf(Segment.FileRange(file, 0, sectors)),
                listOf(TrackInfo(1, TrackType.DATA, 0, 0)),
            )
        }

        private fun mergeAdjacent(segments: List<Segment>): List<Segment> {
            val out = mutableListOf<Segment>()
            for (seg in segments) {
                val last = out.lastOrNull()
                if (last is Segment.FileRange && seg is Segment.FileRange &&
                    last.file === seg.file && last.startSector + last.sectors == seg.startSector
                ) {
                    out[out.lastIndex] = last.copy(sectors = last.sectors + seg.sectors)
                } else if (last is Segment.Zero && seg is Segment.Zero) {
                    out[out.lastIndex] = Segment.Zero(last.sectors + seg.sectors)
                } else {
                    out += seg
                }
            }
            return out
        }
    }
}

/** Streams the logical sectors of a [DiscLayout] in order. */
class SectorReader internal constructor(private val segments: List<DiscLayout.Segment>) : AutoCloseable {
    private var segIndex = -1
    private var remainingInSegment = 0L
    private var stream: InputStream? = null

    /**
     * Fills [buf] with up to buf.size / 2352 sectors. Returns the number of sectors read
     * (0 at the end of the disc). Short files are padded with zeros.
     */
    fun read(buf: ByteArray): Int {
        val maxSectors = buf.size / RAW_SECTOR_SIZE
        var done = 0
        while (done < maxSectors) {
            if (remainingInSegment == 0L && !nextSegment()) break
            val n = minOf((maxSectors - done).toLong(), remainingInSegment).toInt()
            val off = done * RAW_SECTOR_SIZE
            val len = n * RAW_SECTOR_SIZE
            val s = stream
            if (s == null) {
                buf.fill(0, off, off + len)
            } else {
                val got = s.readUpTo(buf, off, len)
                if (got < len) buf.fill(0, off + got, off + len)
            }
            done += n
            remainingInSegment -= n
        }
        return done
    }

    private fun nextSegment(): Boolean {
        stream?.close()
        stream = null
        segIndex++
        if (segIndex >= segments.size) return false
        val seg = segments[segIndex]
        remainingInSegment = seg.sectors
        if (seg is DiscLayout.Segment.ChdRange) {
            stream = seg.chd.openStream(seg.startSector, seg.sectors, seg.swap)
        } else if (seg is DiscLayout.Segment.FileRange) {
            stream = seg.file.openStream().buffered(1 shl 20).also {
                it.skipFully(seg.startSector * RAW_SECTOR_SIZE)
            }
        }
        return true
    }

    override fun close() {
        stream?.close()
        stream = null
    }
}
