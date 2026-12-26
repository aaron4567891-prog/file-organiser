package com.fileorganiser.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.RandomAccessFile
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE
import java.util.Random
import kotlin.math.sin

/** Converts discs between every format and compares sectors and track lists. */
class ConversionTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private fun sector(lba: Int, mode: Int, rnd: Random, validEcc: Boolean): ByteArray {
        val s = ByteArray(RAW_SECTOR_SIZE)
        s[13] = (lba / 75).toByte(); s[14] = (lba % 75).toByte(); s[15] = mode.toByte()
        for (i in 24 until 2072) s[i] = if (lba % 5 == 0) rnd.nextInt().toByte() else (lba + i / 40).toByte()
        if (validEcc) CdEcc.restore(s, 0) else { s.fill(-1, 1, 11); s[2300] = 77 }
        return s
    }

    /** Smooth music, loud noise, silence, and extreme values. */
    private fun audio(sectors: Int, rnd: Random) = ByteArray(sectors * RAW_SECTOR_SIZE).also { b ->
        for (i in 0 until sectors * 588) {
            val (l, r) = when (i / 588 / 12 % 5) {
                0 -> (12000 * sin(i / 40.0)).toInt() + rnd.nextInt(30) to (11000 * sin(i / 40.0 + .2)).toInt()
                1 -> rnd.nextInt(65536) - 32768 to rnd.nextInt(65536) - 32768
                2 -> 0 to 0
                3 -> (if (i % 2 == 0) 32767 else -32768) to (if (i % 2 == 0) -32768 else 32767)
                else -> (12000 * sin(i / 9.0)).toInt() to (12000 * sin(i / 9.0)).toInt() + rnd.nextInt(3)
            }
            b[i * 4] = l.toByte(); b[i * 4 + 1] = (l shr 8).toByte()
            b[i * 4 + 2] = r.toByte(); b[i * 4 + 3] = (r shr 8).toByte()
        }
    }

    private fun fromCue(cue: File) = DiscLayout.fromCue(CueParser.parse(cue.readText())) { n ->
        File(cue.parentFile, n).takeIf { it.exists() }?.let(::FileSource)
    }

    /** Data + audio with awkward track lengths, one pregap in the file and one only in the cue. */
    private fun disc(mode: Int = 2, audioFirst: Boolean = false): DiscLayout {
        val rnd = Random(3)
        val dir = tmp.newFolder()
        val data = (0 until 203).map { sector(it, mode, rnd, it % 7 != 3) }.reduce { a, b -> a + b }
        val first = if (audioFirst) audio(91, rnd) else data
        val second = if (audioFirst) data else audio(91, rnd)
        File(dir, "a.bin").writeBytes(first)
        File(dir, "b.bin").writeBytes(second)
        File(dir, "c.bin").writeBytes(audio(130, rnd))
        val names = if (audioFirst) listOf("AUDIO", "MODE$mode/2352") else listOf("MODE$mode/2352", "AUDIO")
        val cue = File(dir, "d.cue")
        cue.writeText(
            """
            FILE "a.bin" BINARY
              TRACK 01 ${names[0]}
                INDEX 01 00:00:00
            FILE "b.bin" BINARY
              TRACK 02 ${names[1]}
                PREGAP 00:02:00
                INDEX 01 00:00:00
            FILE "c.bin" BINARY
              TRACK 03 AUDIO
                INDEX 00 00:00:00
                INDEX 01 00:01:10
            """.trimIndent()
        )
        return fromCue(cue)
    }

    private fun <T> writing(f: File, block: suspend (FileChannel) -> T): T =
        FileChannel.open(f.toPath(), CREATE, WRITE).use { runBlocking { block(it) } }

    private fun toChd(d: DiscLayout, level: Int, f: File = File(tmp.newFolder(), "x.chd")): Pair<DiscLayout, ByteArray> {
        val digest = writing(f) { ChdWriter(level, 3).write(it, d) }
        return DiscLayout.fromChd(ChdFile.open(FileSource(f))) to digest
    }

    private fun toBin(d: DiscLayout): Pair<DiscLayout, ByteArray> {
        val dir = tmp.newFolder()
        val digest = writing(File(dir, "x.bin")) { BinWriter.write(it, d) }
        File(dir, "x.cue").writeText(BinWriter.cueSheet(d, "x.bin"))
        return fromCue(File(dir, "x.cue")) to digest
    }

    private fun toPbp(discs: List<DiscLayout>): Pair<List<DiscLayout>, List<ByteArray>> {
        val f = File(tmp.newFolder(), "x.pbp")
        val digests = writing(f) { PbpWriter(6, 3).write(it, "X", discs.map { d -> PbpWriter.Disc(d, "SLUS00594") }) { _, _, _ -> } }
        assertEquals(discs.size, PbpFile.countDiscs(FileSource(f)))
        return PbpFile.open(FileSource(f)).discs.map { DiscLayout.fromPbp(it) } to digests
    }

    private fun check(written: Pair<DiscLayout, ByteArray>, source: DiscLayout): DiscLayout {
        runBlocking { DiscVerifier.verify(written.first, source, written.second) }
        // Byte for byte as well, so the test doesn't lean on the verifier alone.
        val a = ByteArray(RAW_SECTOR_SIZE * 16)
        val b = ByteArray(RAW_SECTOR_SIZE * 16)
        written.first.openReader().use { x ->
            source.openReader().use { y ->
                do {
                    val n = x.read(a)
                    assertEquals(n, y.read(b))
                    assertTrue(a.contentEquals(b))
                } while (n > 0)
            }
        }
        return written.first
    }

    @Test
    fun everyFormatKeepsEverySector() {
        val source = disc()
        for (level in listOf(0, 2, 6, 9)) check(toChd(source, level), source)
        val chd = toChd(source, 6).first
        val (pbp, digests) = toPbp(listOf(chd, source))
        for (i in 0..1) check(pbp[i] to digests[i], source)
        val bin = check(toBin(pbp[1]), source)
        check(toChd(bin, 6), source)
        check(toBin(chd), source)
        assertEquals(2, bin.dataMode(bin.tracks[0]))
    }

    @Test
    fun otherConsolesConvertButNotToPbp() {
        val source = disc(mode = 1, audioFirst = true) // laid out like a PC Engine CD
        val chd = check(toChd(source, 6), source)
        val bin = check(toBin(chd), source)
        assertEquals(1, bin.dataMode(bin.tracks[1]))
        assertNotNull(DiscSerial.ps1Problem(source))
        assertNotNull(DiscSerial.ps1Problem(disc()))
    }

    /** CD sectors made from an .iso must equal ones checked against real pressed discs' rules. */
    @Test
    fun cookedSectorsHaveValidChecksums() {
        val f = File(tmp.newFolder(), "x.iso").apply { writeBytes(ByteArray(2048 * 3) { (it * 7).toByte() }) }
        for (mode in 1..2) {
            val s = DiscLayout.fromIso(FileSource(f), mode).readSector(2)!!
            assertEquals(listOf(0, 2, 2, mode), (12..15).map { s[it].toInt() })
            // A CRC over data followed by its own checksum comes out as zero.
            var c = 0
            val range = if (mode == 1) 0 until 2068 else 16 until 2076
            for (i in range) { c = c xor (s[i].toInt() and 0xFF); repeat(8) { c = (c ushr 1) xor (if (c and 1 != 0) 0xD8018001.toInt() else 0) } }
            assertEquals(0, c)
        }
    }

    @Test
    fun verifierNoticesDamage() {
        val source = disc()
        val f = File(tmp.newFolder(), "x.chd")
        val digest = toChd(source, 0, f).second
        RandomAccessFile(f, "rw").use { it.seek(100_000); val v = it.read(); it.seek(100_000); it.write(v xor 1) }
        val written = DiscLayout.fromChd(ChdFile.open(FileSource(f)))
        assertThrows(ConversionException::class.java) { runBlocking { DiscVerifier.verify(written, source, digest) } }
        val other = toBin(DiscLayout.fromRawImage(FileSource(File(tmp.newFolder(), "r.bin").apply { writeBytes(ByteArray(2352 * 20)) })))
        assertThrows(ConversionException::class.java) { runBlocking { DiscVerifier.verify(other.first, source, digest) } }
    }

    /** Opt-in: writes CHDs of the test discs to CHD_OUT_DIR, to check with other CHD readers. */
    @Test
    fun exportForOtherReaders() {
        val dir = System.getenv("CHD_OUT_DIR")
        assumeTrue(dir != null)
        for (level in listOf(0, 2, 6)) {
            val f = File(dir!!, "level$level.chd")
            f.delete()
            toChd(disc(), level, f)
            val data = ByteArray(2048 * 333).also { Random(5).nextBytes(it) }
            data.fill(7, 100_000, 400_000)
            File(dir, "dvd.iso").writeBytes(data)
            for (hunk in listOf(2048, 4096)) {
                val dvd = File(dir, "dvd$hunk-$level.chd").apply { delete() }
                writing(dvd) { IsoImage("x", data.size.toLong(), hunk) { data.inputStream() }.writeChd(it, level) }
            }
        }
    }

    /** Opt-in: takes the smallest CHD in CHD_TEST_DIR through every format. */
    @Test
    fun realDisc() {
        val dir = System.getenv("CHD_TEST_DIR")
        assumeTrue(dir != null)
        val f = File(dir!!).listFiles { x -> x.extension == "chd" }!!.minByOrNull { it.length() }!!
        val source = DiscLayout.fromChd(ChdFile.open(FileSource(f)))
        assertNull(DiscSerial.ps1Problem(source))
        val t0 = System.nanoTime()
        val out = File(System.getenv("CHD_OUT_DIR") ?: tmp.newFolder().path, "real.chd").apply { delete() }
        val chd = check(toChd(source, 6, out), source)
        println("${f.name}: ${f.length()} -> ${out.length()} bytes in ${(System.nanoTime() - t0) / 1_000_000} ms")
        val (pbp, digests) = toPbp(listOf(chd))
        check(toBin(check(pbp[0] to digests[0], source)), source)
    }
}
