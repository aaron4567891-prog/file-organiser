package com.fileorganiser.core

/** Frames (sectors) per second on a CD. */
const val FRAMES_PER_SECOND = 75
const val RAW_SECTOR_SIZE = 2352

enum class TrackType { DATA, AUDIO }

data class CueTrack(
    val number: Int,
    val type: TrackType,
    /** Bytes per sector as declared by the cue (2352, 2048, 2336...). */
    val sectorSize: Int,
    val modeText: String,
    /** INDEX 00 in sectors, relative to the start of its FILE. */
    val index0: Long?,
    /** INDEX 01 in sectors, relative to the start of its FILE. */
    val index1: Long,
    /** PREGAP length in sectors (silence that is NOT stored in the file). */
    val pregap: Long,
)

data class CueFile(val name: String, val tracks: List<CueTrack>)

data class CueSheet(val files: List<CueFile>) {
    val tracks: List<CueTrack> get() = files.flatMap { it.tracks }

    /** All file names referenced by FILE lines. */
    val referencedFiles: List<String> get() = files.map { it.name }
}

object CueParser {

    fun parse(text: String): CueSheet {
        val files = mutableListOf<CueFile>()
        var fileName: String? = null
        var tracks = mutableListOf<CueTrack>()

        var trackNumber = -1
        var trackMode = ""
        var index0: Long? = null
        var index1: Long? = null
        var pregap = 0L

        fun flushTrack() {
            if (trackNumber < 0) return
            val idx1 = index1 ?: throw ConversionException("Track $trackNumber has no INDEX 01")
            val (type, size) = modeInfo(trackMode)
            tracks += CueTrack(trackNumber, type, size, trackMode, index0, idx1, pregap)
            trackNumber = -1
            index0 = null
            index1 = null
            pregap = 0
        }

        fun flushFile() {
            flushTrack()
            val name = fileName ?: return
            files += CueFile(name, tracks)
            tracks = mutableListOf()
            fileName = null
        }

        for (rawLine in text.removePrefix("\uFEFF").lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            val keyword = line.substringBefore(' ').uppercase()
            val rest = line.substringAfter(' ', "").trim()
            when (keyword) {
                "FILE" -> {
                    flushFile()
                    fileName = parseFileName(rest)
                }
                "TRACK" -> {
                    flushTrack()
                    if (fileName == null) throw ConversionException("TRACK before FILE in cue sheet")
                    val parts = rest.split(Regex("\\s+"))
                    trackNumber = parts.getOrNull(0)?.toIntOrNull()
                        ?: throw ConversionException("Bad TRACK line: $line")
                    trackMode = parts.getOrNull(1)?.uppercase() ?: "MODE2/2352"
                }
                "INDEX" -> {
                    val parts = rest.split(Regex("\\s+"))
                    val num = parts.getOrNull(0)?.toIntOrNull() ?: continue
                    val pos = parseMsf(parts.getOrNull(1) ?: continue)
                    when (num) {
                        0 -> index0 = pos
                        1 -> index1 = pos
                        // Higher indexes are sub-indexes and don't affect layout.
                    }
                }
                "PREGAP" -> pregap = parseMsf(rest.split(Regex("\\s+")).first())
                // POSTGAP, REM, CATALOG, PERFORMER, TITLE, FLAGS, ISRC, SONGWRITER: ignored.
            }
        }
        flushFile()
        if (files.isEmpty() || files.all { it.tracks.isEmpty() }) {
            throw ConversionException("Cue sheet has no tracks")
        }
        return CueSheet(files)
    }

    private fun parseFileName(rest: String): String {
        if (rest.startsWith("\"")) {
            val end = rest.indexOf('"', 1)
            if (end > 0) return rest.substring(1, end)
        }
        // Unquoted: FILE name.bin BINARY  -> drop the trailing file type keyword.
        val lastSpace = rest.lastIndexOf(' ')
        return if (lastSpace > 0) rest.substring(0, lastSpace).trim() else rest
    }

    /** mm:ss:ff -> sectors */
    fun parseMsf(text: String): Long {
        val parts = text.split(':')
        if (parts.size != 3) throw ConversionException("Bad time value: $text")
        val (m, s, f) = parts.map { it.trim().toLongOrNull() ?: throw ConversionException("Bad time value: $text") }
        return (m * 60 + s) * FRAMES_PER_SECOND + f
    }

    private fun modeInfo(mode: String): Pair<TrackType, Int> = when (mode) {
        "AUDIO" -> TrackType.AUDIO to 2352
        "MODE1/2352", "MODE2/2352" -> TrackType.DATA to 2352
        "MODE1/2048", "MODE2/2048" -> TrackType.DATA to 2048
        "MODE2/2336" -> TrackType.DATA to 2336
        "MODE2/2324" -> TrackType.DATA to 2324
        "CDG" -> TrackType.AUDIO to 2448
        "CDI/2352" -> TrackType.DATA to 2352
        else -> TrackType.DATA to (mode.substringAfter('/', "").toIntOrNull() ?: 2352)
    }
}

/** The track list of a CloneCD .ccd, which describes the .img next to it. */
object CcdParser {
    fun parse(text: String, imageName: String): CueSheet {
        val sections = mutableListOf<Pair<String, MutableMap<String, String>>>()
        for (line in text.removePrefix("\uFEFF").lineSequence().map { it.trim().uppercase() }) {
            if (line.startsWith("[")) sections += line.trim('[', ']') to mutableMapOf()
            else if ('=' in line) sections.lastOrNull()?.second?.put(line.substringBefore('=').trim(), line.substringAfter('=').trim())
        }
        val tracks = sections.filter { it.first.startsWith("TRACK ") }.map { (name, keys) ->
            val number = name.removePrefix("TRACK ").trim().toIntOrNull()
            val index1 = keys["INDEX 1"]?.toLongOrNull()
            if (number == null || index1 == null) throw ConversionException("Can't read the .ccd of $imageName")
            val mode = keys["MODE"]?.toIntOrNull() ?: 2
            CueTrack(
                number, if (mode == 0) TrackType.AUDIO else TrackType.DATA, RAW_SECTOR_SIZE,
                if (mode == 0) "AUDIO" else "MODE$mode/2352", keys["INDEX 0"]?.toLongOrNull(), index1, 0,
            )
        }
        if (tracks.isEmpty()) throw ConversionException("The .ccd of $imageName has no track list")
        return CueSheet(listOf(CueFile(imageName, tracks.sortedBy { it.number })))
    }
}

/** The track list of a Dreamcast .gdi: a count, then "number lba type sectorsize file offset" lines. */
object GdiParser {
    private val LINE = Regex("""^\s*\d+\s+\d+\s+\d+\s+\d+\s+(?:"([^"]+)"|(.+?))\s+-?\d+\s*$""")

    fun trackFiles(text: String): List<String> = text.removePrefix("\uFEFF").lines().mapNotNull { line ->
        LINE.find(line)?.let { m -> m.groupValues[1].ifEmpty { m.groupValues[2] } }
    }
}
