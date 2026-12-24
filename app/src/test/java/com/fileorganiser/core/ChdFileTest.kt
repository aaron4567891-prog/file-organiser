package com.fileorganiser.core

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class ChdFileTest {
    @get:Rule
    val tmp = TemporaryFolder()

    /** Built by tools/make_test_chd.py: LZMA, deflate, FLAC, stored and repeated hunks. */
    private fun fixture() = tmp.newFile().apply {
        writeBytes(ChdFileTest::class.java.getResourceAsStream("/test.chd")!!.readBytes())
    }

    private fun sha1(layout: DiscLayout): String {
        val md = MessageDigest.getInstance("SHA-1")
        val buf = ByteArray(RAW_SECTOR_SIZE * 160)
        layout.openReader().use { r ->
            while (true) {
                val n = r.read(buf)
                if (n == 0) break
                md.update(buf, 0, n * RAW_SECTOR_SIZE)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    @Test
    fun decodesEveryHunkType() {
        val layout = DiscLayout.fromChd(ChdFile.open(FileSource(fixture())))
        assertEquals(90, layout.totalSectors)
        assertEquals(
            listOf(
                DiscLayout.TrackInfo(1, TrackType.DATA, 0, 0),
                DiscLayout.TrackInfo(2, TrackType.AUDIO, 40, 50),
            ),
            layout.tracks,
        )
        assertEquals("fa37691bd5c68c9e81cf363c952f7c6f47dc67f6", sha1(layout))
        // Random access must agree with streaming.
        val all = ByteArray(90 * RAW_SECTOR_SIZE)
        layout.openReader().use { it.read(all) }
        for (lba in listOf(0, 17, 39, 40, 89)) {
            assertArrayEquals(
                all.copyOfRange(lba * RAW_SECTOR_SIZE, (lba + 1) * RAW_SECTOR_SIZE), layout.readSector(lba.toLong())
            )
        }
    }

    @Test
    fun detectsCorruption() {
        val f = fixture()
        val bytes = f.readBytes()
        bytes[2000] = (bytes[2000] + 1).toByte()
        f.writeBytes(bytes)
        assertThrows(Exception::class.java) { sha1(DiscLayout.fromChd(ChdFile.open(FileSource(f)))) }
    }

    /** Opt-in: set CHD_TEST_DIR to a folder of real CHDs. Every hunk's CRC is checked. */
    @Test
    fun realFiles() = runBlocking {
        val dir = System.getenv("CHD_TEST_DIR")
        assumeTrue(dir != null)
        for (f in File(dir!!).listFiles { x -> x.extension == "chd" }!!.sortedBy { it.length() }) {
            val chd = ChdFile.open(FileSource(f))
            val layout = DiscLayout.fromChd(chd)
            val t0 = System.nanoTime()
            val original = sha1(layout)
            val t1 = System.nanoTime()
            val serial = DiscSerial.detect(layout)
            println("${f.name}: $serial, ${chd.tracks.size} tracks, ${layout.totalBytes shr 20} MB decoded in ${(t1 - t0) / 1_000_000} ms, $original")
            chd.tracks.take(3).forEach { println("   $it") }
        }
    }
}
