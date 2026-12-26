package com.fileorganiser.work

import com.fileorganiser.core.ConversionException
import com.fileorganiser.core.CueParser
import com.fileorganiser.core.GdiParser
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.CRC32
import java.util.zip.Deflater
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.coroutines.coroutineContext

/** One zip to make: "[name].zip" in [dir], holding [items], which are files and folders in [dir]. */
data class ZipJob(val name: String, val dir: File, val items: List<File>)

object Zipper {
    class Result(val files: Int, val from: Long, val size: Long, val note: String, val skipped: Boolean = false)

    private class Entry(val file: File, val path: String, val size: Long, val modified: Long) {
        var crc = 0L
    }

    /** These don't get smaller, so trying only costs time. */
    private val PACKED = setOf("chd", "cso", "zso", "rvz", "pbp", "zip", "7z", "rar", "gz", "xz", "zst", "png", "jpg", "jpeg", "mp3", "mp4", "ogg", "flac")

    /** All of [items] in one zip named after the folder, or after the item when there's only one. */
    fun together(dir: File, items: List<File>): ZipJob =
        ZipJob(items.singleOrNull()?.let { nameOf(it) } ?: dir.name.ifEmpty { "Files" }, dir, items)

    /** A zip for each item, keeping files that need each other together: the same name, or a cue and its tracks. */
    fun oneEach(dir: File, items: List<File>): List<ZipJob> {
        val (folders, files) = items.partition { it.isDirectory }
        val group = files.associateWithTo(linkedMapOf()) { it.nameWithoutExtension.lowercase() }
        val leaders = hashMapOf<String, File>()
        for (sheet in files.filter { it.extension.lowercase() in setOf("cue", "gdi") && it.length() < 256 * 1024 }) {
            val names = runCatching {
                val text = sheet.readText()
                if (sheet.extension.equals("gdi", true)) GdiParser.trackFiles(text) else CueParser.parse(text).referencedFiles
            }.getOrDefault(emptyList()).map { it.lowercase() }.toSet()
            val target = group.getValue(sheet)
            val joined = files.filter { it.name.lowercase() in names }.map { group.getValue(it) }.toSet()
            group.entries.forEach { if (it.value in joined) it.setValue(target) }
            leaders.putIfAbsent(target, sheet)
        }
        val jobs = group.entries.groupBy({ it.value }, { it.key })
            .map { (key, members) -> ZipJob(nameOf(leaders[key] ?: members.first()), dir, members) } +
            folders.map { ZipJob(it.name, dir, listOf(it)) }
        // A folder and a file can have the same name.
        val used = hashSetOf<String>()
        return jobs.map { job ->
            val name = generateSequence(1) { it + 1 }.map { if (it == 1) job.name else "${job.name} ($it)" }.first { used.add(it.lowercase()) }
            job.copy(name = name)
        }
    }

    private fun nameOf(f: File) = if (f.isDirectory) f.name else f.nameWithoutExtension.ifEmpty { f.name.trimStart('.') }

    fun size(items: List<File>): Long = items.sumOf { i -> i.walkTopDown().filter { it.isFile }.sumOf { it.length() } }

    suspend fun zip(job: ZipJob, deleteOriginals: Boolean, onProgress: (String, Float, Long) -> Unit): Result {
        val target = File(job.dir, "${job.name}.zip")
        if (target.exists()) return Result(0, 0, 0, "", skipped = true)

        val folders = mutableListOf<File>()
        val entries = mutableListOf<Entry>()
        fun add(f: File, path: String) {
            if (f.isDirectory) {
                folders += f
                val children = f.listFiles() ?: throw ConversionException("Can't open the folder ${f.name}")
                children.sortedBy { it.name.lowercase() }.forEach { add(it, "$path/${it.name}") }
            } else {
                if (!f.isFile) throw ConversionException("${f.name} is gone")
                entries += Entry(f, path, f.length(), f.lastModified())
            }
        }
        job.items.forEach { add(it, it.name) }
        if (entries.isEmpty()) throw ConversionException("There are no files to zip")
        val folderPaths = folders.map { it.relativeTo(job.dir).invariantSeparatorsPath + "/" }

        val total = entries.sumOf { it.size }.coerceAtLeast(1)
        val buffer = ByteArray(256 * 1024)
        var done = 0L
        /** Reads all of [input], returning its size and checksum. */
        suspend fun read(input: InputStream, status: String, use: (Int) -> Unit = {}): Pair<Long, Long> {
            val crc = CRC32()
            var size = 0L
            while (true) {
                coroutineContext.ensureActive()
                val n = input.read(buffer)
                if (n < 0) return size to crc.value
                crc.update(buffer, 0, n)
                use(n)
                size += n
                done += n
                onProgress(status, (done.toFloat() / total).coerceAtMost(1f), done)
            }
        }

        val part = File(job.dir, "${job.name}.zip.part")
        try {
            FileOutputStream(part).use { raw ->
                val zip = ZipOutputStream(raw.buffered(256 * 1024))
                folderPaths.forEach { zip.putNextEntry(ZipEntry(it)); zip.closeEntry() }
                for (e in entries) {
                    zip.setLevel(if (e.file.extension.lowercase() in PACKED) Deflater.NO_COMPRESSION else 6)
                    zip.putNextEntry(ZipEntry(e.path).apply { time = e.modified })
                    val (size, crc) = e.file.inputStream().use { read(it, "Zipping") { n -> zip.write(buffer, 0, n) } }
                    zip.closeEntry()
                    if (size != e.size) throw ConversionException("${e.file.name} changed while it was being zipped")
                    e.crc = crc
                }
                zip.finish()
                zip.flush()
                raw.fd.sync()
            }
            if (deleteOriginals) {
                done = 0
                ZipFile(part).use { zip ->
                    if (zip.size() != entries.size + folderPaths.size) throw ConversionException("The zip is incomplete")
                    for (e in entries) {
                        val entry = zip.getEntry(e.path) ?: throw ConversionException("${e.path} is missing from the zip")
                        if (zip.getInputStream(entry).use { read(it, "Checking") } != e.size to e.crc) {
                            throw ConversionException("${e.path} is different in the zip")
                        }
                    }
                }
            }
            if (target.exists() || !part.renameTo(target)) throw ConversionException("Couldn't save ${target.name}")
        } finally {
            part.delete()
        }

        var note = ""
        if (deleteOriginals) {
            note = when {
                !target.isFile -> "Originals kept: the zip couldn't be found again"
                entries.any { it.file.length() != it.size || it.file.lastModified() != it.modified } -> "Originals kept: they have changed"
                else -> {
                    val left = entries.count { !it.file.delete() }
                    // Only succeeds for empty folders, so anything added meanwhile stays.
                    folders.asReversed().forEach { it.delete() }
                    if (left == 0) "Deleted the originals" else "Couldn't delete $left of ${entries.size} originals"
                }
            }
        }
        return Result(entries.size, entries.sumOf { it.size }, target.length(), note)
    }
}
