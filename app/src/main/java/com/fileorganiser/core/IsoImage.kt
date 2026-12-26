package com.fileorganiser.core

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.channels.SeekableByteChannel
import java.security.MessageDigest
import java.util.zip.Deflater
import kotlin.coroutines.coroutineContext

/** A plain run of 2048-byte sectors: a PS2 or PSP .iso, or the same data inside a DVD CHD. */
class IsoImage(
    val name: String,
    val length: Long,
    /** PPSSPP reads one sector at a time, so PSP games get the smallest hunks. */
    val hunkSize: Int = 4096,
    private val open: () -> InputStream,
) {
    fun openStream(): InputStream = open()

    /** Throws unless [written] holds exactly the bytes that hash to [expected]. */
    suspend fun verify(written: IsoImage, expected: ByteArray, onProgress: (Float) -> Unit = {}) {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        var done = 0L
        if (written.length == length) written.openStream().use { input ->
            while (true) {
                coroutineContext.ensureActive()
                val n = input.readUpTo(buf)
                if (n == 0) break
                digest.update(buf, 0, n)
                done += n
                onProgress(done.toFloat() / length)
            }
        }
        if (done != length || !digest.digest().contentEquals(expected)) {
            throw ConversionException("Verification failed: the disc data is different; the originals were kept")
        }
    }

    /** Copies the image to a plain .iso; returns its SHA-256. */
    suspend fun writeIso(out: SeekableByteChannel, onBytes: (Long) -> Unit = {}): ByteArray {
        val writer = ChannelWriter(out)
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 20)
        var pos = 0L
        openStream().use { input ->
            while (pos < length) {
                coroutineContext.ensureActive()
                val n = input.readUpTo(buf, 0, minOf(buf.size.toLong(), length - pos).toInt())
                if (n == 0) throw ConversionException("$name ended early")
                digest.update(buf, 0, n)
                writer.writeAt(pos, buf, n)
                pos += n
                onBytes(pos)
            }
        }
        return digest.digest()
    }

    /**
     * Writes a DVD CHD like `chdman createdvd`, using only deflate because the CHD readers in
     * older emulators know no other DVD codec. Returns the SHA-256 of the image.
     */
    suspend fun writeChd(
        out: SeekableByteChannel, compressionLevel: Int,
        parallelism: Int = Runtime.getRuntime().availableProcessors().coerceIn(1, 8),
        onBytes: (Long) -> Unit = {},
    ): ByteArray {
        val writer = ChannelWriter(out)
        val hunkCount = ((length + hunkSize - 1) / hunkSize).toInt()
        val metadata = listOf(ChdFormat.Metadata("DVD ", ByteArray(1)))
        var pos = ChdFormat.writeMetadata(writer, ChdFormat.HEADER_SIZE.toLong(), metadata)
        val first = pos
        val types = ByteArray(hunkCount)
        val lengths = IntArray(hunkCount)
        val crcs = ShortArray(hunkCount)
        val sha256 = MessageDigest.getInstance("SHA-256")
        val sha1 = MessageDigest.getInstance("SHA-1")

        val perWorker = (256 shl 10) / hunkSize
        val buf = ByteArray(parallelism * perWorker * hunkSize)
        val deflaters = Array(parallelism) { Deflater(compressionLevel, true) }
        try {
            openStream().use { input ->
                var hunk = 0
                var done = 0L
                while (hunk < hunkCount) {
                    coroutineContext.ensureActive()
                    val size = minOf(buf.size.toLong(), length - done).toInt()
                    if (input.readUpTo(buf, 0, size) != size) throw ConversionException("$name ended early")
                    sha256.update(buf, 0, size)
                    sha1.update(buf, 0, size)
                    done += size
                    val hunks = (size + hunkSize - 1) / hunkSize
                    buf.fill(0, size, hunks * hunkSize)
                    val base = hunk
                    val parts = coroutineScope {
                        (0 until (hunks + perWorker - 1) / perWorker).map { w ->
                            async(Dispatchers.Default) {
                                val packed = ByteArrayOutputStream(perWorker * hunkSize)
                                val tmp = ByteArray(hunkSize)
                                for (i in w * perWorker until minOf(hunks, (w + 1) * perWorker)) {
                                    val off = i * hunkSize
                                    crcs[base + i] = ChdFile.crc16(buf, hunkSize, off).toShort()
                                    val n = if (compressionLevel == 0) hunkSize else deflate(deflaters[w], buf, off, tmp)
                                    if (n < hunkSize) packed.write(tmp, 0, n) else packed.write(buf, off, hunkSize)
                                    types[base + i] = if (n < hunkSize) 0 else ChdFormat.NONE.toByte()
                                    lengths[base + i] = n
                                }
                                packed.toByteArray()
                            }
                        }.awaitAll()
                    }
                    for (p in parts) {
                        writer.writeAt(pos, p)
                        pos += p.size
                    }
                    hunk += hunks
                    onBytes(done)
                }
            }
        } finally {
            deflaters.forEach { it.end() }
        }
        writer.writeAt(pos, ChdFormat.compressedMap(types, lengths, crcs, first))
        ChdFormat.writeHeader(writer, listOf("zlib"), length, pos, hunkSize, SECTOR, sha1.digest(), metadata)
        return sha256.digest()
    }

    /** Returns the packed size, or [hunkSize] when the hunk is better left as it is. */
    private fun deflate(deflater: Deflater, src: ByteArray, off: Int, dst: ByteArray): Int {
        deflater.reset()
        deflater.setInput(src, off, hunkSize)
        deflater.finish()
        var n = 0
        while (!deflater.finished() && n < dst.size) n += deflater.deflate(dst, n, dst.size - n)
        return if (deflater.finished()) n else hunkSize
    }

    companion object {
        const val SECTOR = 2048
        private const val LARGEST_CD = 450_000L * SECTOR

        /** True for images of 2048-byte sectors; the size alone can fit raw 2352-byte sectors too. */
        fun isCooked(file: SourceFile): Boolean {
            if (file.length == 0L || file.length % SECTOR != 0L) return false
            if (file.length % RAW_SECTOR_SIZE != 0L) return true
            return file.length > 17 * SECTOR && String(head(file, 16L * SECTOR + 1, 5), Charsets.US_ASCII) == "CD001"
        }

        /**
         * Opens a 2048-byte .iso as whatever its CHD should be: DVD games stay as they are, while
         * CD games get back the sector headers and checksums that CD emulators expect.
         */
        fun open(file: SourceFile): Either {
            fun ascii(offset: Long, size: Int) =
                if (file.length < offset + size) "" else String(head(file, offset, size), Charsets.ISO_8859_1)
            val start = ascii(0, 0x20)
            if (start.endsWith("\u00C2\u0033\u009F\u003D") || start.startsWith("\u005D\u001C\u009E\u00A3", 0x18)) {
                throw ConversionException("${file.name} is a GameCube or Wii game, and Dolphin can't open CHD")
            }
            if (ascii(0x10000, 20) == "MICROSOFT*XBOX*MEDIA") {
                throw ConversionException("${file.name} is an Xbox game, and its emulators can't open CHD")
            }
            val system = ascii(16L * SECTOR + 8, 32).trim(' ', '\u0000')
            if (system == "PSP GAME") return Either(null, IsoImage(file.name, file.length, 2048, file::openStream))
            val dvd = IsoImage(file.name, file.length, 4096, file::openStream)
            if (file.length > LARGEST_CD) return Either(null, dvd)
            val playStation = system.startsWith("PLAYSTATION")
            val cd = DiscLayout.fromIso(file, mode = if (playStation) 2 else 1)
            val ps2 = playStation && DiscSerial.isPs2(cd)
            return if (ps2) Either(null, dvd) else Either(cd, null)
        }

        private fun head(file: SourceFile, offset: Long, size: Int) = file.openChannel().use { it.readAt(offset, size) }
    }

    /** One disc, as CD tracks or as a DVD image. */
    class Either(val cd: DiscLayout?, val dvd: IsoImage?)
}

/** Turns 2048-byte sectors into full 2352-byte CD sectors. */
internal class CookedStream(private val input: InputStream, private var lba: Long, private val mode: Int) : InputStream() {
    private val sector = ByteArray(RAW_SECTOR_SIZE)
    private var pos = RAW_SECTOR_SIZE

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        if (pos == RAW_SECTOR_SIZE && !next()) return -1
        val n = minOf(len, RAW_SECTOR_SIZE - pos)
        System.arraycopy(sector, pos, b, off, n)
        pos += n
        return n
    }

    private fun next(): Boolean {
        sector.fill(0)
        val data = if (mode == 2) 24 else 16
        val got = input.readUpTo(sector, data, IsoImage.SECTOR)
        if (got == 0) return false
        if (got < IsoImage.SECTOR) throw ConversionException("Unexpected end of file")
        val time = lba++ + 150
        sector[12] = bcd(time / 4500); sector[13] = bcd(time / 75 % 60); sector[14] = bcd(time % 75)
        sector[15] = mode.toByte()
        if (mode == 2) { sector[18] = 8; sector[22] = 8 } // subheader: a data sector
        // Mode 1 checksums the sync and header too; mode 2 starts at the subheader.
        for (i in 1..10) sector[i] = -1
        var edc = 0
        for (i in (if (mode == 2) 16 else 0) until data + IsoImage.SECTOR) {
            edc = (edc ushr 8) xor EDC[(edc xor sector[i].toInt()) and 0xFF]
        }
        for (i in 0 until 4) sector[data + IsoImage.SECTOR + i] = (edc ushr (8 * i)).toByte()
        CdEcc.restore(sector, 0)
        pos = 0
        return true
    }

    private fun bcd(v: Long) = ((v / 10 shl 4) or (v % 10)).toByte()

    override fun close() = input.close()

    private companion object {
        val EDC = IntArray(256) { i ->
            var c = i
            repeat(8) { c = (c ushr 1) xor (if (c and 1 != 0) 0xD8018001.toInt() else 0) }
            c
        }
    }
}
