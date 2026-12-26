package com.fileorganiser.core

/** A file found while scanning, with its folder path relative to the scanned root. */
data class ScannedFile<H>(
    val dir: List<String>,
    val name: String,
    val size: Long,
    val handle: H,
) {
    val extension: String get() = name.substringAfterLast('.', "").lowercase()
    val baseName: String get() = name.substringBeforeLast('.')
}

/** What the app can make out of a game. */
enum class Target(val label: String) {
    PBP("PBP"),
    CHD("CHD"),
    BIN("BIN/CUE or ISO"),
    M3U("M3U"),
}

enum class DiscFamily(val label: String) {
    CUE("CUE/BIN/ISO"),
    CHD("CHD"),
    PBP("PBP"),
    GDI("Dreamcast GDI"),
    CDI("Dreamcast CDI"),
}

data class Disc<H>(
    val file: ScannedFile<H>,
    val number: Int?,
    /** Discs inside this one file; only a PBP can hold more than one. */
    val count: Int = 1,
)

data class Game<H>(
    val title: String,
    val family: DiscFamily,
    val discs: List<Disc<H>>,
    /** The deepest folder that contains every disc; the .m3u goes here. */
    val commonDir: List<String>,
    val hasPbp: Boolean,
    /** Extra copies of discs already in [discs]. They're shown, but never used or deleted. */
    val duplicates: List<ScannedFile<H>> = emptyList(),
    /** Folders holding another complete copy, listed as a game of its own. */
    val otherCopies: List<List<String>> = emptyList(),
) {
    val id: String get() = discs.first().file.let { (it.dir + it.name).joinToString("/") }
    val discCount: Int get() = discs.sumOf { it.count }
    val isMultiDisc: Boolean get() = discCount > 1
    val playlistName: String get() = "${safeFileName(title)}.m3u"
    val pbpName: String get() = "${safeFileName(title)}.pbp"

    /** Why this game can't be turned into [target], or null if it can. */
    fun blockerFor(target: Target): String? = when {
        target == Target.M3U -> null
        family == DiscFamily.GDI || family == DiscFamily.CDI -> "Dreamcast discs only work with M3U"
        target == Target.PBP && family == DiscFamily.CUE &&
            discs.any { it.file.extension != "cue" && it.file.size % RAW_SECTOR_SIZE != 0L } -> "2048-byte ISOs can't become PBP"
        target == Target.PBP && family == DiscFamily.PBP && discs.size == 1 -> "Already PBP"
        target == Target.PBP && discCount > PbpWriter.MAX_DISCS -> "A PBP holds at most ${PbpWriter.MAX_DISCS} discs"
        target == Target.CHD && family == DiscFamily.CHD -> "Already CHD"
        target == Target.BIN && family == DiscFamily.CUE -> "Already BIN/CUE or ISO"
        else -> null
    }

    /** File name (without extension) for every disc when each becomes a file of its own. */
    fun discNames(): List<String> {
        var n = 0
        return discs.flatMap { d ->
            (1..d.count).map {
                n++
                when {
                    d.count == 1 && !GameScanner.isGenericName(d.file.baseName) -> d.file.baseName
                    discCount == 1 -> safeFileName(title)
                    else -> "${safeFileName(title)} (Disc ${if (d.count == 1) d.number ?: n else n})"
                }
            }
        }
    }

    /** Playlist lines: each disc path relative to [commonDir]. */
    fun playlistLines(): List<String> = discs.map { d ->
        (d.file.dir.drop(commonDir.size) + d.file.name).joinToString("/")
    }
}

fun safeFileName(name: String): String =
    name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().trimEnd('.').ifEmpty { "game" }

object GameScanner {

    private val DISC_EXTENSIONS = setOf("cue", "chd", "pbp", "iso", "img", "bin", "gdi", "cdi")

    private val BRACKETED = Regex(
        """\s*[(\[]\s*(?:disc|disk|cd)\s*([0-9]{1,2}|[a-d])(?:\s*(?:of|/)\s*[0-9]{1,2})?\s*[)\]]""",
        RegexOption.IGNORE_CASE,
    )
    private val LOOSE = Regex(
        """[\s_.\-]+(?:disc|disk|cd)[\s_.\-]*([0-9]{1,2})(?:\s*of\s*[0-9]{1,2})?(?=$|[\s_.\-(\[])""",
        RegexOption.IGNORE_CASE,
    )

    /** Splits "Game (USA) (Disc 2)" into ("Game (USA)", 2). */
    fun parseDiscName(baseName: String): Pair<String, Int?> {
        for (regex in listOf(BRACKETED, LOOSE)) {
            val m = regex.find(baseName) ?: continue
            val raw = m.groupValues[1]
            val number = raw.toIntOrNull() ?: (raw.lowercase()[0] - 'a' + 1)
            val title = baseName.removeRange(m.range)
            return clean(title) to number
        }
        return clean(baseName) to null
    }

    private val GENERIC = Regex("""(?:disc|disk|cd|game|image|track)[\s_.\-]*(\d{1,2})?""", RegexOption.IGNORE_CASE)
    private val COPY = Regex("""\s*(?:\(\d{1,2}\)|-\s*copy(?:\s*\(\d{1,2}\))?)$""", RegexOption.IGNORE_CASE)

    /** "disc.gdi" or "cd2.cue" say nothing about the game; its folder does. */
    fun isGenericName(baseName: String) = GENERIC.matches(baseName.trim())

    private fun <H> nameOf(f: ScannedFile<H>): Pair<String, Int?> {
        val generic = GENERIC.matchEntire(f.baseName.trim())
        val folder = f.dir.lastOrNull()
        if (generic == null || folder == null) return parseDiscName(f.baseName)
        val (title, number) = parseDiscName(folder)
        return title to (generic.groupValues[1].toIntOrNull() ?: number)
    }

    private fun clean(s: String) = s.replace(Regex("\\s+"), " ").trim().trim('-', '_', '.', ' ')

    /**
     * Groups disc images into games.
     *
     * @param trackReferences returns the file names a .cue or .gdi references (or null if unreadable),
     *   so the tracks that belong to it aren't listed as separate discs.
     * @param pbpDiscs returns how many discs a .pbp holds.
     */
    fun <H> scan(
        files: List<ScannedFile<H>>,
        pbpDiscs: (ScannedFile<H>) -> Int = { 1 },
        trackReferences: (ScannedFile<H>) -> List<String>?,
    ): List<Game<H>> {
        val filesByDir = files.groupBy { it.dir }.mapValues { (_, l) -> l.associateBy { it.name.lowercase() } }

        // Files referenced by a cue or gdi in the same folder are tracks, not discs.
        val referenced = mutableSetOf<Pair<List<String>, String>>()
        for (sheet in files.filter { it.extension == "cue" || it.extension == "gdi" }) {
            trackReferences(sheet)?.forEach { ref ->
                referenced += sheet.dir to ref.substringAfterLast('/').substringAfterLast('\\').lowercase()
            }
        }

        data class Key(val title: String, val family: DiscFamily)
        data class Entry(val title: String, val disc: Disc<H>, val copy: Boolean)
        val groups = linkedMapOf<Key, MutableList<Entry>>()
        for (f in files) {
            val ext = f.extension
            if (ext !in DISC_EXTENSIONS) continue
            val siblings = filesByDir.getValue(f.dir)
            if (ext != "cue" && (f.dir to f.name.lowercase()) in referenced) continue
            // A .bin/.img with a same-named .cue next to it is covered by the cue.
            if (ext != "cue" && "${f.baseName}.cue".lowercase() in siblings) continue
            if (ext == "bin" && f.size % RAW_SECTOR_SIZE != 0L) continue // not a disc image
            val family = when (ext) {
                "chd" -> DiscFamily.CHD
                "pbp" -> DiscFamily.PBP
                "gdi" -> DiscFamily.GDI
                "cdi" -> DiscFamily.CDI
                else -> DiscFamily.CUE
            }
            // "Game (1).chd" of the same size as "Game.chd" is a second download of it.
            val original = COPY.find(f.baseName)
                ?.let { siblings["${f.baseName.removeRange(it.range)}.$ext".lowercase()] }
                ?.takeIf { it.size == f.size }
            val (title, number) = nameOf(original ?: f)
            val count = if (family == DiscFamily.PBP) pbpDiscs(f) else 1
            groups.getOrPut(Key(title.lowercase(), family)) { mutableListOf() } +=
                Entry(title, Disc(f, number, count), original != null)
        }

        return groups.flatMap { (key, entries) ->
            // A disc may sit in a folder of its own; what matters is the folder around that.
            val places = entries.groupBy { e ->
                val dir = e.disc.file.dir
                val own = dir.isNotEmpty() && parseDiscName(dir.last()).first.equals(e.title, ignoreCase = true)
                if (own) dir.dropLast(1) else dir
            }
            // The same disc in two places means two copies (or two systems' versions) of the game.
            val numbers = places.values.flatMap { p -> p.map { it.disc.number }.distinct() }
            val sets = if (numbers.size == numbers.distinct().size) listOf(entries) else places.values.toList()
            val games = sets.map { set ->
                val perDir = set.groupingBy { it.disc.file.dir }.eachCount()
                val best = compareBy<Entry>(
                    { it.copy }, { -perDir.getValue(it.disc.file.dir) }, { it.disc.file.extension != "cue" },
                    { it.disc.file.name.length }, { it.disc.file.name.lowercase() },
                )
                val byNumber = set.groupBy { it.disc.number }.values.map { it.sortedWith(best) }
                val discs = byNumber.map { it.first().disc }.sortedBy { it.number ?: 0 }
                val title = byNumber.first().first().title
                val common = commonPrefix(discs.map { it.file.dir })
                Game(
                    title = title,
                    family = key.family,
                    discs = discs,
                    commonDir = common,
                    hasPbp = key.family != DiscFamily.PBP &&
                        "${safeFileName(title)}.pbp".lowercase() in filesByDir[common].orEmpty(),
                    duplicates = byNumber.flatMap { l -> l.drop(1).map { it.disc.file } },
                )
            }
            if (games.size == 1) games
            else games.map { g -> g.copy(otherCopies = games.filter { it !== g }.map { it.commonDir }) }
        }.sortedBy { it.title.lowercase() }
    }

    private fun commonPrefix(paths: List<List<String>>): List<String> {
        if (paths.isEmpty()) return emptyList()
        var prefix = paths.first()
        for (p in paths.drop(1)) {
            var i = 0
            while (i < prefix.size && i < p.size && prefix[i] == p[i]) i++
            prefix = prefix.take(i)
        }
        return prefix
    }
}
