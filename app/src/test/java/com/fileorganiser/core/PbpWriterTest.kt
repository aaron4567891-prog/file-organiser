package com.fileorganiser.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.StandardOpenOption
import java.util.Random
import java.util.zip.Inflater

class FileSource(private val f: File) : SourceFile {
    override val name: String get() = f.name
    override val length: Long get() = f.length()
    override fun openStream() = f.inputStream()
    override fun openChannel() = java.nio.file.Files.newByteChannel(f.toPath())
}

class PbpWriterTest {
    @get:Rule
    val tmp = TemporaryFolder()

    // ---- synthetic disc helpers ------------------------------------------------------

    private fun dataSector(lba: Int, userData: ByteArray? = null, rnd: Random? = null): ByteArray {
        val s = ByteArray(RAW_SECTOR_SIZE)
        for (i in 1..10) s[i] = 0xFF.toByte()
        s[15] = 2 // mode 2
        if (userData != null) System.arraycopy(userData, 0, s, 24, userData.size)
        else if (rnd != null) { val b = ByteArray(2048); rnd.nextBytes(b); System.arraycopy(b, 0, s, 24, 2048) }
        else for (i in 24 until 2072) s[i] = (lba + i / 64).toByte()
        return s
    }

    private fun le32(b: ByteArray, off: Int, v: Int) {
        b[off] = v.toByte(); b[off + 1] = (v shr 8).toByte(); b[off + 2] = (v shr 16).toByte(); b[off + 3] = (v shr 24).toByte()
    }

    private fun dirRecord(name: String, lba: Int, size: Int, dir: Boolean): ByteArray {
        val n = name.toByteArray()
        val len = 33 + n.size + (if (n.size % 2 == 0) 1 else 0)
        val r = ByteArray(len)
        r[0] = len.toByte(); le32(r, 2, lba); le32(r, 10, size)
        r[25] = if (dir) 2 else 0; r[32] = n.size.toByte(); System.arraycopy(n, 0, r, 33, n.size)
        return r
    }

    /** A data track with a real ISO9660 PVD and SYSTEM.CNF. */
    private fun dataTrack(sectors: Int, serialBoot: String, seed: Long): ByteArray {
        val rnd = Random(seed)
        val out = ByteArrayOutputStream()
        val cnf = "BOOT = cdrom:\\$serialBoot;1\r\nTCB = 4\r\nEVENT = 10\r\n".toByteArray()
        for (lba in 0 until sectors) {
            val sector = when (lba) {
                16 -> {
                    val pvd = ByteArray(2048); pvd[0] = 1; "CD001".toByteArray().copyInto(pvd, 1)
                    dirRecord("\u0000", 22, 2048, true).copyInto(pvd, 156)
                    dataSector(lba, pvd)
                }
                22 -> {
                    val d = ByteArrayOutputStream()
                    d.write(dirRecord("\u0000", 22, 2048, true)); d.write(dirRecord("\u0001", 22, 2048, true))
                    d.write(dirRecord("SLUS_005.94;1", 30, 1000, false)); d.write(dirRecord("SYSTEM.CNF;1", 23, cnf.size, false))
                    dataSector(lba, d.toByteArray().copyOf(2048))
                }
                23 -> dataSector(lba, cnf.copyOf(2048))
                in 100 until 140 -> dataSector(lba, rnd = rnd) // incompressible -> stored blocks
                else -> dataSector(lba)
            }
            out.write(sector)
        }
        return out.toByteArray()
    }

    private fun audio(sectors: Int, seed: Int): ByteArray =
        ByteArray(sectors * RAW_SECTOR_SIZE) { i -> ((i * seed) shr 5).toByte() }

    // ---- independent reader (follows DuckStation / PCSX ReARMed parsing) --------------

    private class ParsedDisc(val serialTag: String, val numTracks: Int, val leadout: Int, val tracks: List<IntArray>, val image: ByteArray)

    private fun u32(b: ByteBuffer, off: Int) = b.getInt(off)

    private fun parsePbp(file: File): Triple<Map<String, Any>, Boolean, List<ParsedDisc>> {
        val raf = RandomAccessFile(file, "r")
        fun read(off: Long, len: Int): ByteBuffer {
            val b = ByteArray(len); raf.seek(off); raf.readFully(b); return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        }
        val hdr = read(0, 0x28)
        assertEquals(0x50425000, hdr.getInt(0))
        val sfoOff = u32(hdr, 8); val psar = u32(hdr, 36).toLong()

        // PARAM.SFO
        val sfo = read(sfoOff.toLong(), u32(hdr, 12) - sfoOff)
        assertEquals(0x46535000, sfo.getInt(0))
        val keyStart = sfo.getInt(8); val dataStart = sfo.getInt(12); val count = sfo.getInt(16)
        val params = mutableMapOf<String, Any>()
        for (i in 0 until count) {
            val e = 20 + i * 16
            val keyOff = sfo.getShort(e).toInt(); val fmt = sfo.getShort(e + 2).toInt()
            val len = sfo.getInt(e + 4); val dOff = sfo.getInt(e + 12)
            val keyBytes = ByteArrayOutputStream(); var k = keyStart + keyOff
            while (sfo.get(k).toInt() != 0) keyBytes.write(sfo.get(k++).toInt())
            params[keyBytes.toString()] = if (fmt == 0x0404) sfo.getInt(dataStart + dOff)
            else String(sfo.array(), dataStart + dOff, len - 1)
        }

        val sig = String(read(psar, 16).array())
        val multi = sig == "PSTITLEIMG000000"
        val discOffsets = if (multi) {
            val t = read(psar + 0x200, 32)
            (0 until 8).map { t.getInt(it * 4) }.takeWhile { it != 0 }
        } else listOf(0)

        val discs = discOffsets.map { off ->
            val base = psar + off
            assertEquals("PSISOIMG0000", String(read(base, 12).array()))
            val tag = String(read(base + 0x400, 11).array())
            val toc = read(base + 0x800, 10 * 103).array()
            fun bcd(b: Byte) = (b.toInt() shr 4 and 0xF) * 10 + (b.toInt() and 0xF)
            fun msf(o: Int) = (bcd(toc[o]) * 60 + bcd(toc[o + 1])) * 75 + bcd(toc[o + 2])
            assertEquals(0xA0, toc[2].toInt() and 0xFF)
            assertEquals(0xA1, toc[12].toInt() and 0xFF)
            assertEquals(0xA2, toc[22].toInt() and 0xFF)
            val numTracks = bcd(toc[17])
            val leadout = msf(27)
            val tracks = (0 until numTracks).map { i ->
                val e = 30 + i * 10
                intArrayOf(toc[e].toInt(), bcd(toc[e + 2]), msf(e + 3), msf(e + 7))
            }
            // DuckStation locates the disc data through this field instead of assuming 0x100000.
            val isoOffset = read(base + 0xBFC, 4).getInt(0)
            assertEquals(0x100000, isoOffset)
            // Block index
            val idx = read(base + 0x4000, 0x100000 - 0x4000)
            val img = ByteArrayOutputStream()
            var i = 0
            while (true) {
                val o = idx.getInt(i * 32); val size = idx.getInt(i * 32 + 4)
                if (size == 0) break
                val block = read(base + isoOffset + o, size).array()
                if (size == 0x9300) img.write(block) else {
                    val inf = Inflater(true); inf.setInput(block)
                    val outBlock = ByteArray(0x9300); var n = 0
                    while (n < 0x9300 && !inf.finished()) n += inf.inflate(outBlock, n, 0x9300 - n)
                    assertEquals(0x9300, n); inf.end(); img.write(outBlock)
                }
                i++
            }
            ParsedDisc(tag, numTracks, leadout, tracks, img.toByteArray())
        }
        raf.close()
        return Triple(params, multi, discs)
    }

    // ---- tests ---------------------------------------------------------------------

    @Test
    fun multiDiscRoundTrip() = runBlocking {
        val dir = tmp.newFolder("Game")
        // Disc 1: one bin, data + audio track with an in-file pregap (INDEX 00).
        val d1data = dataTrack(300, "SLUS_005.94", 1)
        val d1audio = audio(450, 7)
        File(dir, "Game (USA) (Disc 1).bin").writeBytes(d1data + d1audio)
        File(dir, "Game (USA) (Disc 1).cue").writeText(
            """
            FILE "Game (USA) (Disc 1).bin" BINARY
              TRACK 01 MODE2/2352
                INDEX 01 00:00:00
              TRACK 02 AUDIO
                INDEX 00 00:04:00
                INDEX 01 00:06:00
            """.trimIndent()
        )
        // Disc 2: split files (one per track) and a PREGAP that isn't in the file.
        val d2data = dataTrack(260, "SLUS_011.02", 2)
        val d2audio = audio(200, 3)
        File(dir, "Game (USA) (Disc 2) (Track 1).bin").writeBytes(d2data)
        File(dir, "Game (USA) (Disc 2) (Track 2).bin").writeBytes(d2audio)
        File(dir, "Game (USA) (Disc 2).cue").writeText(
            """
            FILE "Game (USA) (Disc 2) (Track 1).bin" BINARY
              TRACK 01 MODE2/2352
                INDEX 01 00:00:00
            FILE "Game (USA) (Disc 2) (Track 2).bin" BINARY
              TRACK 02 AUDIO
                PREGAP 00:02:00
                INDEX 01 00:00:00
            """.trimIndent()
        )

        // Scanner groups both cues into one game and ignores the bins.
        val scanned = dir.listFiles()!!.map { ScannedFile(emptyList(), it.name, it.length(), it) }
        val games = GameScanner.scan(scanned) { f -> CueParser.parse(f.handle.readText()).referencedFiles }
        assertEquals(1, games.size)
        val game = games.single()
        assertEquals("Game (USA)", game.title)
        assertEquals(listOf(1, 2), game.discs.map { it.number })
        assertNull(game.blockerFor(Target.PBP))
        assertEquals(listOf("Game (USA) (Disc 1).cue", "Game (USA) (Disc 2).cue"), game.playlistLines())

        val discs = game.discs.map { d ->
            val cue = CueParser.parse(d.file.handle.readText())
            val layout = DiscLayout.fromCue(cue) { n -> File(dir, n).takeIf { it.exists() }?.let(::FileSource) }
            PbpWriter.Disc(layout, DiscSerial.detect(layout)!!)
        }
        assertEquals("SLUS00594", discs[0].serial)
        assertEquals("SLUS01102", discs[1].serial)

        val out = File(tmp.root, "out.pbp")
        val digests = java.nio.channels.FileChannel.open(out.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
            PbpWriter(compressionLevel = 6, parallelism = 3).write(it, game.title, discs) { _, _, _ -> }
        }

        // The check that guards deleting originals: passes as written, fails on any damage.
        fun verifies() = runCatching {
            val written = PbpFile.open(FileSource(out)).discs
            assertEquals(2, written.size)
            runBlocking { written.forEachIndexed { i, d -> DiscVerifier.verify(DiscLayout.fromPbp(d), discs[i].layout, digests[i]) } }
        }.isSuccess
        assertTrue(verifies())
        RandomAccessFile(out, "rw").use { f ->
            for (pos in listOf(out.length() - 40, out.length() / 2)) {
                f.seek(pos); val old = f.read()
                f.seek(pos); f.write(old xor 0x55)
                assertTrue("damage at $pos not noticed", !verifies())
                f.seek(pos); f.write(old)
            }
        }
        assertTrue(verifies())

        val (params, multi, parsed) = parsePbp(out)
        assertEquals("ME", params["CATEGORY"])
        assertEquals("Game (USA)", params["TITLE"])
        assertEquals("SLUS00594", params["DISC_ID"])
        assertTrue(multi)
        assertEquals(2, parsed.size)

        // Disc 1
        val p1 = parsed[0]
        assertEquals("_SLUS_00594", p1.serialTag)
        assertEquals(2, p1.numTracks)
        assertEquals(750 + 150, p1.leadout)
        assertArrayEquals(intArrayOf(0x41, 1, 0, 150), p1.tracks[0])
        assertArrayEquals(intArrayOf(0x01, 2, 300 + 150, 450 + 150), p1.tracks[1])
        assertArrayEquals(padToBlock(d1data + d1audio), p1.image)

        // Disc 2: PREGAP inserted as 150 empty sectors between the files.
        val p2 = parsed[1]
        assertEquals("_SLUS_01102", p2.serialTag)
        assertEquals(260 + 150 + 200 + 150, p2.leadout)
        assertArrayEquals(intArrayOf(0x01, 2, 260 + 150, 410 + 150), p2.tracks[1])
        assertArrayEquals(padToBlock(d2data + ByteArray(150 * RAW_SECTOR_SIZE) + d2audio), p2.image)
    }

    @Test
    fun singleDiscUncompressed() = runBlocking {
        val bin = tmp.newFile("Solo (Europe).bin")
        val data = dataTrack(77, "SCES_123.45", 5)
        bin.writeBytes(data)
        val layout = DiscLayout.fromRawImage(FileSource(bin))
        val out = File(tmp.root, "solo.pbp")
        java.nio.channels.FileChannel.open(out.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE).use {
            PbpWriter(compressionLevel = 0).write(it, "Solo", listOf(PbpWriter.Disc(layout, DiscSerial.detect(layout)!!))) { _, _, _ -> }
        }
        val (params, multi, parsed) = parsePbp(out)
        assertEquals("SCES12345", params["DISC_ID"])
        assertTrue(!multi)
        assertArrayEquals(padToBlock(data), parsed.single().image)
    }

    @Test
    fun discNameParsing() {
        assertEquals("Final Fantasy VII (USA)" to 2, GameScanner.parseDiscName("Final Fantasy VII (USA) (Disc 2)"))
        assertEquals("Metal Gear Solid (USA) (Rev 1)" to 1, GameScanner.parseDiscName("Metal Gear Solid (USA) (Disc 1) (Rev 1)"))
        assertEquals("Parasite Eve" to 2, GameScanner.parseDiscName("Parasite Eve [Disc 2 of 2]"))
        assertEquals("Xenogears" to 1, GameScanner.parseDiscName("Xenogears - CD1"))
        assertEquals("Riven" to 3, GameScanner.parseDiscName("Riven (Disc C)"))
        assertEquals("Crash Bandicoot (USA)" to null, GameScanner.parseDiscName("Crash Bandicoot (USA)"))
    }

    private fun padToBlock(b: ByteArray): ByteArray {
        val bs = PbpWriter.BLOCK_SIZE
        return b.copyOf((b.size + bs - 1) / bs * bs)
    }
}
