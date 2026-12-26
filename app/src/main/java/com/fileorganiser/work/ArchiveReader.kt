package com.fileorganiser.work

import com.fileorganiser.core.ArchiveEnd
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.core.ConversionException
import com.fileorganiser.core.readAt
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.channels.Channels
import java.nio.channels.SeekableByteChannel
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.util.zip.GZIPInputStream
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import me.zhanghai.android.libarchive.ArchiveException
import org.tukaani.xz.XZInputStream

/** Reads the entries of an archive one after the other. */
interface ArchiveReader : Closeable {
    /** [size] is null when the archive doesn't say. */
    class Entry(val path: String, val kind: Kind, val size: Long?)
    enum class Kind { FILE, FOLDER, LINK }

    fun next(): Entry?

    /** Fills [buffer] with data of the current entry; returns 0 at its end. Damaged data throws. */
    fun read(buffer: ByteBuffer): Int

    /** Whether the archive has a proper ending; see [ArchiveEnd]. */
    val end: ArchiveEnd

    /** How far into the archive reading has got, 0 to 1. */
    val progress: Float
}

/** [ArchiveReader] on top of libarchive: zip, 7z, RAR 4 and 5, tar, and single compressed files. */
class LibArchiveReader(private val set: ArchiveSet<*>, private val source: SeekableByteChannel) : ArchiveReader {
    private val total = source.size().coerceAtLeast(1)
    private val input = ByteBuffer.allocateDirect(256 * 1024)
    private var opened = false

    // Must come before the readers below, because it moves around in the source.
    override val end = ArchiveEnd.of(set, source)

    /** Unpacks gzip and xz before libarchive sees them, because these readers check the checksums. */
    private val unpacked: InputStream? = run {
        val magic = source.readAt(0, minOf(source.size(), 6L).toInt())
        source.position(0)
        fun starts(vararg b: Int) = magic.size >= b.size && b.indices.all { magic[it] == b[it].toByte() }
        fun raw() = Channels.newInputStream(source).buffered(256 * 1024)
        when {
            starts(0x1F, 0x8B) -> damaged { GZIPInputStream(raw(), 64 * 1024) }
            starts(0xFD, 0x37, 0x7A, 0x58, 0x5A, 0) -> damaged { XZInputStream(raw(), 256 shl 10) }
            else -> null
        }
    }
    private val archive: Long
    private val chunk = ByteArray(64 * 1024)
    private var sourceError: Exception? = null

    init {
        archive = Archive.readNew()
        try {
            guarded {
                Archive.setCharset(archive, "UTF-8".toByteArray())
                Archive.readSupportFilterBzip2(archive)
                Archive.readSupportFilterZstd(archive)
                if (set.isSingleFile) {
                    Archive.readSupportFormatRaw(archive)
                } else {
                    // By content rather than by extension, since archives are often misnamed.
                    // The zip reader that works without the list at the end would accept half a zip.
                    Archive.readSupportFormatZipSeekable(archive)
                    Archive.readSupportFormat7zip(archive)
                    Archive.readSupportFormatRar(archive)
                    Archive.readSupportFormatRar5(archive)
                    Archive.readSupportFormatTar(archive)
                }
                Archive.readSetCallbackData(archive, this)
                Archive.readSetReadCallback<LibArchiveReader>(archive) { _, _ ->
                    fromSource {
                        input.clear()
                        if (unpacked == null) source.read(input) else {
                            val n = damaged { unpacked.read(chunk) }
                            if (n > 0) input.put(chunk, 0, n)
                        }
                        input.flip()
                        input
                    }
                }
                if (unpacked == null) Archive.readSetSkipCallback<LibArchiveReader>(archive) { _, _, request ->
                    fromSource {
                        val target = minOf(source.position() + request, source.size())
                        val skipped = target - source.position()
                        source.position(target)
                        skipped
                    }
                }
                if (unpacked == null) Archive.readSetSeekCallback<LibArchiveReader>(archive) { _, _, offset, whence ->
                    fromSource {
                        val base = when (whence) { 0 -> 0L; 1 -> source.position(); else -> source.size() }
                        source.position((base + offset).coerceIn(0, source.size()))
                        source.position()
                    }
                }
                Archive.readOpen1(archive)
            }
            opened = true
        } finally {
            if (!opened) Archive.free(archive)
        }
    }

    override val progress: Float get() = (source.position().toFloat() / total).coerceIn(0f, 1f)

    override fun next(): ArchiveReader.Entry? = guarded {
        val entry = Archive.readNextHeader(archive)
        if (entry == 0L) {
            // Read what's left, since the checksum comes last.
            if (unpacked != null) damaged { while (unpacked.read(chunk) >= 0) Unit }
            return@guarded null
        }
        if (ArchiveEntry.isEncrypted(entry)) throw ConversionException(ENCRYPTED)
        val path = when {
            set.isSingleFile -> set.title
            else -> ArchiveEntry.pathnameUtf8(entry) ?: decode(ArchiveEntry.pathname(entry) ?: ByteArray(0))
        }
        val kind = when {
            ArchiveEntry.hardlinkIsSet(entry) || ArchiveEntry.symlinkUtf8(entry) != null -> ArchiveReader.Kind.LINK
            ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFDIR -> ArchiveReader.Kind.FOLDER
            else -> ArchiveReader.Kind.FILE
        }
        ArchiveReader.Entry(path, kind, if (ArchiveEntry.sizeIsSet(entry)) ArchiveEntry.size(entry) else null)
    }

    override fun read(buffer: ByteBuffer): Int = guarded {
        buffer.clear()
        Archive.readData(archive, buffer)
        val n = buffer.position()
        buffer.flip()
        n
    }

    override fun close() {
        if (opened) Archive.free(archive)
        opened = false
        source.close()
    }

    private fun <T> damaged(block: () -> T): T = try {
        block()
    } catch (e: IOException) {
        throw ConversionException("The archive is damaged or incomplete" + (e.message?.let { " ($it)" } ?: ""), e)
    }

    private fun <T> fromSource(block: () -> T): T = try {
        block()
    } catch (e: Exception) {
        sourceError = e
        throw ArchiveException(Archive.ERRNO_FATAL, "Can't read the archive", e)
    }

    /** Turns the library's errors into ones that say what to do. */
    private fun <T> guarded(block: () -> T): T = try {
        block()
    } catch (e: ArchiveException) {
        (sourceError as? ConversionException)?.let { throw it }
        sourceError?.let { throw ConversionException("Can't read the archive: ${it.message}", it) }
        val text = e.message.orEmpty()
        throw ConversionException(
            when {
                listOf("encrypt", "passphrase", "password").any { it in text.lowercase() } -> ENCRYPTED
                "Unrecognized archive format" in text -> "This isn't an archive the app can open, or it's damaged"
                "nsupported" in text -> "It uses a kind of compression that isn't supported ($text)"
                else -> "The archive is damaged or incomplete" + if (text.isEmpty()) "" else " ($text)"
            },
            e,
        )
    }

    private companion object {
        const val ENCRYPTED = "It's protected with a password, which isn't supported"

        /** Old zips store names in whatever the maker's computer used. */
        fun decode(raw: ByteArray): String {
            for (name in listOf("UTF-8", "Shift_JIS")) try {
                val text: CharBuffer = Charset.forName(name).newDecoder().decode(ByteBuffer.wrap(raw))
                return text.toString()
            } catch (_: CharacterCodingException) {
            }
            return String(raw, Charsets.ISO_8859_1)
        }
    }
}

/** Several files read as one, for archives split into parts. */
class JoinedChannel(private val parts: List<Pair<Long, () -> SeekableByteChannel>>) : SeekableByteChannel {
    private val total = parts.sumOf { it.first }
    private var pos = 0L
    private var index = -1
    private var current: SeekableByteChannel? = null

    override fun read(dst: ByteBuffer): Int {
        if (pos >= total) return -1
        if (!dst.hasRemaining()) return 0
        var i = 0
        var start = 0L
        while (pos >= start + parts[i].first) start += parts[i++].first
        if (i != index) {
            current?.close()
            index = i
            current = parts[i].second()
        }
        val channel = current!!
        val inside = pos - start
        if (channel.position() != inside) channel.position(inside)
        val limit = dst.limit()
        dst.limit(minOf(limit.toLong(), dst.position() + parts[i].first - inside).toInt())
        val n = channel.read(dst)
        dst.limit(limit)
        if (n <= 0) throw ConversionException("Part ${i + 1} ended early")
        pos += n
        return n
    }

    override fun position() = pos
    override fun position(newPosition: Long) = apply { pos = newPosition }
    override fun size() = total
    override fun isOpen() = index != -2
    override fun close() {
        current?.close()
        current = null
        index = -2
    }

    override fun write(src: ByteBuffer): Int = throw UnsupportedOperationException()
    override fun truncate(size: Long): SeekableByteChannel = throw UnsupportedOperationException()
}
