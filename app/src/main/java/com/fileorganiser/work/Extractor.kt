package com.fileorganiser.work

import android.content.Context
import android.net.Uri
import com.fileorganiser.core.ArchiveEnd
import com.fileorganiser.core.ArchiveFinder
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.core.ConversionException
import com.fileorganiser.core.safeFileName
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafSourceFile
import com.fileorganiser.storage.SafStorage
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import kotlin.coroutines.coroutineContext

/**
 * Extracts one archive next to itself. Everything is written to a hidden folder first, which is only
 * given its real name when the whole archive has been read without errors.
 */
class Extractor(
    private val context: Context,
    private val open: (ArchiveSet<SafDoc>) -> ArchiveReader = { set ->
        LibArchiveReader(set, JoinedChannel(set.volumes.map { v -> v.size to { SafSourceFile(context.contentResolver, v).openChannel() } }))
    },
) {
    /** [keep] says why the archive must not be deleted, or is null when everything is out of it. */
    class Result(val name: String, val files: Int, val bytes: Long, val keep: String?, val skipped: Boolean = false)

    private class Written(val path: List<String>, val uri: Uri, val size: Long)

    suspend fun extract(set: ArchiveSet<SafDoc>, dir: Uri, onProgress: (Float, Long) -> Unit): Result {
        set.problem?.let { throw ConversionException(it) }
        val folderName = ArchiveFinder.safePath(safeFileName(set.title))!!.last().trimStart('.').ifEmpty { "archive" }
        if (SafStorage.findChild(context, dir, folderName) != null) return Result(folderName, 0, 0, keep = null, skipped = true)

        alreadyExtracted(set, dir)?.let { return Result(it, 0, 0, keep = null, skipped = true) }

        val workName = ".extracting-$folderName"
        SafStorage.findChild(context, dir, workName)?.let { SafStorage.delete(context, it) } // left by a crash
        val work = SafStorage.createFolder(context, dir, workName)
        var done = false
        try {
            val folders = hashMapOf<String, Uri>()
            val written = mutableListOf<Written>()
            val seen = hashSetOf<String>()
            var links = 0
            var bytes = 0L
            fun folder(path: List<String>): Uri {
                if (path.isEmpty()) return work
                val key = path.joinToString("/").lowercase()
                folders[key]?.let { return it }
                if (key in seen) throw ConversionException("Two things in the archive have the same name: ${path.last()}")
                return SafStorage.createFolder(context, folder(path.dropLast(1)), path.last()).also { folders[key] = it }
            }

            var end = ArchiveEnd.UNKNOWN
            open(set).use { reader ->
                end = reader.end
                if (end == ArchiveEnd.MORE_PARTS) throw ConversionException("The next part of this archive is missing")
                val buffer = ByteBuffer.allocateDirect(256 * 1024)
                while (true) {
                    coroutineContext.ensureActive()
                    val entry = reader.next() ?: break
                    val path = ArchiveFinder.safePath(entry.path) ?: continue
                    when (entry.kind) {
                        ArchiveReader.Kind.LINK -> { links++; continue }
                        ArchiveReader.Kind.FOLDER -> { folder(path); continue }
                        ArchiveReader.Kind.FILE -> {}
                    }
                    val key = path.joinToString("/").lowercase()
                    if (!seen.add(key) || key in folders) {
                        throw ConversionException("Two files in the archive have the same name: ${path.last()}")
                    }
                    val uri = SafStorage.createFile(context, folder(path.dropLast(1)), path.last())
                    var size = 0L
                    SafStorage.openWriteChannel(context, uri).use { out ->
                        while (true) {
                            coroutineContext.ensureActive()
                            val n = reader.read(buffer)
                            if (n == 0) break
                            while (buffer.hasRemaining()) out.write(buffer)
                            size += n
                            bytes += n
                            onProgress(reader.progress, bytes)
                        }
                    }
                    if (entry.size != null && entry.size != size) throw ConversionException("${path.last()} is incomplete; the archive may be damaged")
                    written += Written(path, uri, size)
                }
            }
            if (written.isEmpty()) throw ConversionException("There are no files in the archive")
            written.firstOrNull { SafStorage.sizeOf(context, it.uri) != it.size }?.let {
                throw ConversionException("${it.path.last()} wasn't saved completely")
            }

            // One file or one folder goes straight next to the archive; anything else gets a folder.
            val tops = (written.map { it.path[0] } + folders.keys.filter { '/' !in it }).distinctBy { it.lowercase() }
            val single = tops.singleOrNull()
            var name = folderName
            if (single != null) {
                if (SafStorage.findChild(context, dir, single) != null) throw ConversionException("$single already exists")
                val item = SafStorage.findChild(context, work, single) ?: throw ConversionException("$single wasn't saved")
                if (SafStorage.move(context, item, work, dir)) name = single
            }
            if (name == single) SafStorage.delete(context, work) else SafStorage.rename(context, work, folderName)
            val top = SafStorage.findChild(context, dir, name)
            done = true
            return Result(name, written.size, bytes, keep = when {
                links > 0 -> "it holds links, which can't be extracted"
                end != ArchiveEnd.COMPLETE -> "there's no way to be sure that it was complete"
                top == null -> "the new files couldn't be found again"
                else -> null
            })
        } finally {
            if (!done) withContext(NonCancellable) { SafStorage.delete(context, work) }
        }
    }

    /** The name of the only file in the archive if it's there already, to save unpacking gigabytes to find out. */
    private fun alreadyExtracted(set: ArchiveSet<SafDoc>, dir: Uri): String? = open(set).use { reader ->
        val entry = reader.next()?.takeIf { it.kind == ArchiveReader.Kind.FILE && it.size != null } ?: return null
        val name = ArchiveFinder.safePath(entry.path)?.singleOrNull() ?: return null
        val old = SafStorage.findChild(context, dir, name) ?: return null
        name.takeIf { SafStorage.sizeOf(context, old) == entry.size && reader.next() == null }
    }
}
