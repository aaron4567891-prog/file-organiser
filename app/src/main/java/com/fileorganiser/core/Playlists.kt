package com.fileorganiser.core

/** Decides whether an .m3u only points at files that are gone. */
object Playlists {
    private val DISC_FILES = setOf("cue", "chd", "pbp", "iso", "img", "bin", "gdi", "cdi", "ccd", "mds", "cso", "ecm")

    fun entries(text: String): List<String> = text.removePrefix("\uFEFF").lineSequence()
        .map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("#") }
        .map { it.substringBefore('|').trim() }.toList() // RetroArch allows "path|label"

    /**
     * Resolves an entry to (folder, file name) below the scanned root, or null when that can't be
     * done for certain: absolute paths, URLs, hidden or too deep folders, or not a disc image.
     */
    fun resolve(playlistDir: List<String>, entry: String, maxDepth: Int): Pair<List<String>, String>? {
        if (entry.startsWith("/") || entry.startsWith("\\") || ':' in entry) return null
        if ('\uFFFD' in entry || Regex("%[0-9a-fA-F]{2}").containsMatchIn(entry)) return null
        if (entry.substringAfterLast('.', "").lowercase() !in DISC_FILES) return null
        val parts = entry.split('/', '\\').filter { it.isNotEmpty() && it != "." }
        val dir = playlistDir.toMutableList()
        for (p in parts.dropLast(1)) {
            if (p != "..") dir += p else if (dir.removeLastOrNull() == null) return null
        }
        if (dir.size > maxDepth || dir.any { it.startsWith(".") }) return null
        return dir to (parts.lastOrNull() ?: return null)
    }

    /** True only when every entry is certain to be missing. */
    fun isBroken(
        playlistDir: List<String>, text: String, maxDepth: Int, exists: (List<String>, String) -> Boolean,
    ): Boolean {
        val entries = entries(text)
        return entries.isNotEmpty() && entries.all { e ->
            val (dir, name) = resolve(playlistDir, e, maxDepth) ?: return false
            !exists(dir, name)
        }
    }
}
