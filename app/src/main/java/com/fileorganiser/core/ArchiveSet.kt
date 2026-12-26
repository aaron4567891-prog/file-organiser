package com.fileorganiser.core

/** One archive to extract; [volumes] has every part in order when it's split over several files. */
data class ArchiveSet<H>(
    val title: String,
    val format: String,
    val dir: List<String>,
    val volumes: List<ScannedFile<H>>,
    /** Why it can't be extracted, or null if it can. */
    val problem: String? = null,
) {
    val id: String get() = (dir + volumes.first().name).joinToString("/")
    val size: Long get() = volumes.sumOf { it.size }

    /** A single compressed file (game.iso.gz), which has no list of names inside. */
    val isSingleFile: Boolean get() = format in ArchiveFinder.SINGLE.values
}

object ArchiveFinder {
    internal val SINGLE = mapOf("gz" to "GZ", "bz2" to "BZ2", "xz" to "XZ", "zst" to "ZST")
    private val PART_RAR = Regex("""(.+)\.part(\d{1,4})\.rar""", RegexOption.IGNORE_CASE)
    private val NUMBERED = Regex("""(.+)\.(zip|7z|rar)\.(\d{3})""", RegexOption.IGNORE_CASE)
    private val OLD_RAR = Regex("""(.+)\.([r-z])(\d{2})""", RegexOption.IGNORE_CASE)
    private val TAR = Regex("""(.+)\.(tar|tgz|tbz2?|txz|tzst|tar\.(?:gz|bz2|xz|zst))""", RegexOption.IGNORE_CASE)
    private val PLAIN = Regex("""(.+)\.(zip|7z|rar|gz|bz2|xz|zst)""", RegexOption.IGNORE_CASE)

    fun <H> find(files: List<ScannedFile<H>>): List<ArchiveSet<H>> =
        files.groupBy { it.dir }.flatMap { (dir, l) -> inFolder(dir, l) }.sortedBy { it.title.lowercase() }

    private fun <H> inFolder(dir: List<String>, files: List<ScannedFile<H>>): List<ArchiveSet<H>> {
        val out = mutableListOf<ArchiveSet<H>>()
        val split = linkedMapOf<Triple<String, String, Int>, MutableList<Triple<Int, String, ScannedFile<H>>>>()
        val names = files.map { it.name.lowercase() }.toSet()
        for (f in files) {
            PART_RAR.matchEntire(f.name)?.destructured?.let { (base, n) ->
                split.getOrPut(Triple(base.lowercase(), "RAR", 0)) { mutableListOf() } += Triple(n.toInt(), base, f)
                return@let true
            } ?: NUMBERED.matchEntire(f.name)?.destructured?.let { (base, ext, n) ->
                split.getOrPut(Triple(base.lowercase(), ext.uppercase(), 1)) { mutableListOf() } += Triple(n.toInt(), base, f)
                true
            } ?: TAR.matchEntire(f.name)?.destructured?.let { (base) ->
                out += ArchiveSet(base, "TAR", dir, listOf(f))
                true
            } ?: PLAIN.matchEntire(f.name)?.destructured?.let { (base, ext) ->
                val format = ext.uppercase()
                out += when {
                    format == "RAR" -> oldRar(base, f, files)
                    format == "ZIP" && "$base.z01".lowercase() in names ->
                        ArchiveSet(base, format, dir, listOf(f), "Zips split into .z01 files aren't supported")
                    else -> ArchiveSet(base, format, dir, listOf(f))
                }
            }
        }
        for ((key, parts) in split) {
            val sorted = parts.distinctBy { it.first }.sortedBy { it.first }
            val missing = (1..sorted.last().first).firstOrNull { n -> sorted.none { it.first == n } }
            out += ArchiveSet(sorted.first().second, key.second, dir, sorted.map { it.third }, missing?.let { "Part $it is missing" })
        }
        return out
    }

    /** game.rar, game.r00, game.r01 … game.r99, game.s00 … */
    private fun <H> oldRar(base: String, first: ScannedFile<H>, files: List<ScannedFile<H>>): ArchiveSet<H> {
        val rest = files.mapNotNull { f ->
            val (b, letter, n) = OLD_RAR.matchEntire(f.name)?.destructured ?: return@mapNotNull null
            if (b.equals(base, ignoreCase = true)) (letter.lowercase()[0] - 'r') * 100 + n.toInt() to f else null
        }.sortedBy { it.first }
        val missing = rest.indices.firstOrNull { rest[it].first != it }
        return ArchiveSet(
            base, "RAR", first.dir, listOf(first) + rest.map { it.second },
            missing?.let { "Part .r%02d is missing".format(java.util.Locale.ROOT, it) },
        )
    }

    /**
     * Folder and file names for an entry, made safe to create: nothing can land outside the
     * target folder. Null for entries that name nothing, like "./".
     */
    fun safePath(entry: String): List<String>? {
        val parts = entry.split('/', '\\').map { it.trim() }.filter { it.isNotEmpty() && it != "." }
        if (".." in parts) throw ConversionException("The archive tries to write outside its folder")
        return parts.map { p ->
            p.replace(Regex("""[:*?"<>|\u0000-\u001F\u007F]"""), "_").trimEnd('.', ' ').ifEmpty { "_" }
        }.takeIf { it.isNotEmpty() }
    }
}
