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

enum class DiscFamily(val label: String) {
    CUE("CUE/BIN"),
    CHD("CHD"),
    PBP("PBP"),
}

data class Disc<H>(
    val file: ScannedFile<H>,
    val number: Int?,
)

data class Game<H>(
    val title: String,
    val family: DiscFamily,
    val discs: List<Disc<H>>,
    /** The deepest folder that contains every disc; the .m3u goes here. */
    val commonDir: List<String>,
    val hasPbp: Boolean,
) {
    val id: String get() = (commonDir + title + family.name).joinToString("/")
    val isMultiDisc: Boolean get() = discs.size > 1
    /** True when two files claim to be the same disc (e.g. a second copy in another folder). */
    val hasDuplicateDiscs: Boolean get() = isMultiDisc && discs.map { it.number }.let { it.toSet().size != it.size }
    val playlistName: String get() = "${safeFileName(title)}.m3u"
    val pbpName: String get() = "${safeFileName(title)}.pbp"

    /** Why this game can't become a PBP, or null if it can. */
    val pbpBlocker: String?
        get() = when {
            family == DiscFamily.PBP -> "Already PBP"
            discs.size > PbpWriter.MAX_DISCS -> "More than ${PbpWriter.MAX_DISCS} discs"
            family == DiscFamily.CUE && discs.any { it.file.extension != "cue" && it.file.size % RAW_SECTOR_SIZE != 0L } ->
                "2048-byte ISO images can't be converted to PBP"
            else -> null
        }

    /** Playlist lines: each disc path relative to [commonDir]. */
    fun playlistLines(): List<String> = discs.map { d ->
        (d.file.dir.drop(commonDir.size) + d.file.name).joinToString("/")
    }
}

fun safeFileName(name: String): String =
    name.replace(Regex("""[\\/:*?"<>|]"""), "_").trim().trimEnd('.').ifEmpty { "game" }

object GameScanner {

    private val DISC_EXTENSIONS = setOf("cue", "chd", "pbp", "iso", "img", "bin")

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

    private fun clean(s: String) = s.replace(Regex("\\s+"), " ").trim().trim('-', '_', '.', ' ')

    /**
     * Groups disc images into games.
     *
     * @param cueReferences returns the file names a cue sheet references (or null if unreadable),
     *   so .bin files that belong to a cue aren't listed as separate discs.
     */
    fun <H> scan(files: List<ScannedFile<H>>, cueReferences: (ScannedFile<H>) -> List<String>?): List<Game<H>> {
        val namesByDir = files.groupBy({ it.dir }, { it.name.lowercase() }).mapValues { it.value.toSet() }

        // Files referenced by a cue in the same folder are tracks, not discs.
        val referenced = mutableSetOf<Pair<List<String>, String>>()
        for (cue in files.filter { it.extension == "cue" }) {
            cueReferences(cue)?.forEach { ref ->
                referenced += cue.dir to ref.substringAfterLast('/').substringAfterLast('\\').lowercase()
            }
        }

        data class Key(val title: String, val family: DiscFamily)
        val groups = linkedMapOf<Key, MutableList<Pair<String, Disc<H>>>>()
        for (f in files) {
            val ext = f.extension
            if (ext !in DISC_EXTENSIONS) continue
            if (ext != "cue" && (f.dir to f.name.lowercase()) in referenced) continue
            // A .bin/.img with a same-named .cue next to it is covered by the cue.
            if (ext != "cue" && "${f.baseName}.cue".lowercase() in namesByDir[f.dir].orEmpty()) continue
            if (ext == "bin" && f.size % RAW_SECTOR_SIZE != 0L) continue // not a disc image
            val family = when (ext) {
                "chd" -> DiscFamily.CHD
                "pbp" -> DiscFamily.PBP
                else -> DiscFamily.CUE
            }
            val (title, number) = parseDiscName(f.baseName)
            groups.getOrPut(Key(title.lowercase(), family)) { mutableListOf() } += title to Disc(f, number)
        }

        return groups.map { (key, entries) ->
            val discs = entries.map { it.second }
                .sortedWith(compareBy<Disc<H>>({ it.number ?: 0 }, { it.file.name.lowercase() }))
            val title = entries.first().first
            val common = commonPrefix(discs.map { it.file.dir })
            val dirNames = namesByDir[common].orEmpty()
            Game(
                title = title,
                family = key.family,
                discs = discs,
                commonDir = common,
                hasPbp = key.family != DiscFamily.PBP && "${safeFileName(title)}.pbp".lowercase() in dirNames,
            )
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
