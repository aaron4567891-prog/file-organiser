package com.fileorganiser.core

/**
 * Finds a PlayStation game's serial (e.g. SLUS00594) by reading SYSTEM.CNF from the
 * ISO9660 filesystem on the disc's data track.
 */
object DiscSerial {

    private val BOOT_REGEX = Regex(
        """BOOT\s*=\s*cdrom0?:\\*/*([A-Z]{4})[_\-]?(\d{3})\.?(\d{2})""",
        RegexOption.IGNORE_CASE,
    )
    private val NAME_REGEX = Regex("""\b([A-Z]{4})[_\- ]?(\d{3})\.?(\d{2})\b""", RegexOption.IGNORE_CASE)

    /** Returns e.g. "SLUS00594", or null when it can't be found. */
    fun detect(layout: DiscLayout): String? = try {
        readSystemCnf(layout)?.let { parseBoot(it) }
    } catch (e: Exception) {
        null
    }

    fun isPs2(layout: DiscLayout): Boolean = try {
        readSystemCnf(layout)?.let { Regex("""BOOT2\s*=""").containsMatchIn(it) } ?: false
    } catch (e: Exception) {
        false
    }

    /** Why this disc can't be a PBP (which only holds PS1 games), or null when it's a PS1 disc. */
    fun ps1Problem(layout: DiscLayout): String? {
        val other = "isn't a PlayStation 1 disc, and PBP only works for those"
        if (layout.tracks.first().type != TrackType.DATA) return other
        val cnf = try { readSystemCnf(layout) } catch (e: Exception) { null }
        if (cnf != null && Regex("""BOOT2\s*=""").containsMatchIn(cnf)) return "is a PlayStation 2 disc, and PBP only works for PlayStation 1"
        if (cnf != null && Regex("""BOOT\s*=""").containsMatchIn(cnf)) return null
        fun text(lba: Long) = layout.readSector(lba)?.let { String(it, Charsets.ISO_8859_1) }.orEmpty()
        // The volume descriptor names the system; the licence text sits in sector 4.
        val ps1 = "PLAYSTATION" in text(16).take(100) || "Sony Computer" in text(4)
        return if (ps1) null else other
    }

    /** Looks for a serial in a file name like "Game (SLUS-00594).cue". */
    fun fromFileName(name: String): String? =
        NAME_REGEX.find(name)?.let { m -> m.groupValues[1].uppercase() + m.groupValues[2] + m.groupValues[3] }

    fun parseBoot(systemCnf: String): String? =
        BOOT_REGEX.find(systemCnf)?.let { m -> m.groupValues[1].uppercase() + m.groupValues[2] + m.groupValues[3] }

    private fun readSystemCnf(layout: DiscLayout): String? {
        fun userData(lba: Long): ByteArray? {
            val raw = layout.readSector(lba) ?: return null
            // Raw sector: 12 sync bytes, 3 address bytes, mode byte.
            val offset = when (raw[15].toInt()) {
                1 -> 16       // Mode 1
                2 -> 24       // Mode 2 XA (form 1), skip the 8-byte subheader
                else -> return null
            }
            return raw.copyOfRange(offset, offset + 2048)
        }

        val pvd = userData(16) ?: return null
        if (pvd[0].toInt() != 1 || String(pvd, 1, 5, Charsets.US_ASCII) != "CD001") return null

        // Root directory record lives at byte 156 of the primary volume descriptor.
        val rootLba = le32(pvd, 156 + 2)
        val rootSize = le32(pvd, 156 + 10)
        val record = findInDirectory(::userData, rootLba, rootSize, "SYSTEM.CNF") ?: return null
        val (fileLba, fileSize) = record
        val sectors = ((fileSize + 2047) / 2048).coerceIn(1, 4)
        val out = StringBuilder()
        for (i in 0 until sectors) {
            val data = userData(fileLba + i) ?: break
            out.append(String(data, Charsets.ISO_8859_1))
        }
        return out.toString().take(fileSize.toInt().coerceAtMost(8192))
    }

    private fun findInDirectory(
        read: (Long) -> ByteArray?,
        lba: Long,
        size: Long,
        wanted: String,
    ): Pair<Long, Long>? {
        val sectors = ((size + 2047) / 2048).coerceIn(1, 64)
        for (s in 0 until sectors) {
            val data = read(lba + s) ?: return null
            var pos = 0
            while (pos < 2048) {
                val len = data[pos].toInt() and 0xFF
                if (len == 0) break // rest of this sector is padding
                if (pos + 33 > 2048) break
                val nameLen = data[pos + 32].toInt() and 0xFF
                if (pos + 33 + nameLen > 2048) break
                val name = String(data, pos + 33, nameLen, Charsets.US_ASCII).substringBefore(';')
                if (name.equals(wanted, ignoreCase = true)) {
                    return le32(data, pos + 2) to le32(data, pos + 10)
                }
                pos += len
            }
        }
        return null
    }

    private fun le32(b: ByteArray, off: Int): Long =
        (b[off].toLong() and 0xFF) or
            ((b[off + 1].toLong() and 0xFF) shl 8) or
            ((b[off + 2].toLong() and 0xFF) shl 16) or
            ((b[off + 3].toLong() and 0xFF) shl 24)
}
