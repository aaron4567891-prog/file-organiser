package com.fileorganiser.work

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.Random
import java.util.zip.ZipFile

class ZipperTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val dir get() = tmp.root
    private fun put(path: String, text: String = path) = File(dir, path).apply { parentFile!!.mkdirs(); writeText(text) }
    private fun files() = dir.walk().filter { it.isFile }.map { it.relativeTo(dir).invariantSeparatorsPath }.sorted().toList()
    private fun zip(job: ZipJob, delete: Boolean) = runBlocking { Zipper.zip(job, delete) { _, _, _ -> } }
    private fun top() = dir.listFiles()!!.sortedBy { it.name }

    @Test
    fun filesThatBelongTogetherShareAZip() {
        put("G (Disc 1).cue", "FILE \"G (Track 1).bin\" BINARY\n TRACK 01 MODE2/2352\n  INDEX 01 00:00:00\nFILE \"G (Track 2).bin\" BINARY\n TRACK 02 AUDIO\n  INDEX 01 00:00:00\n")
        put("G (Track 1).bin"); put("G (Track 2).bin"); put("Mario.sfc"); put("mario.srm"); put("Zelda.sfc"); put("Zelda/x.txt")
        val jobs = Zipper.oneEach(dir, top())
        assertEquals(
            mapOf(
                "G (Disc 1)" to setOf("G (Disc 1).cue", "G (Track 1).bin", "G (Track 2).bin"),
                "Mario" to setOf("Mario.sfc", "mario.srm"), "Zelda" to setOf("Zelda.sfc"), "Zelda (2)" to setOf("Zelda"),
            ),
            jobs.associate { j -> j.name to j.items.map { it.name }.toSet() },
        )
    }

    @Test
    fun deletesOnlyWhatIsInTheZip() {
        val data = ByteArray(700_000).also { Random(1).nextBytes(it) }
        File(dir, "ゲーム.sfc").writeBytes(data)
        put("set/a/b.txt"); put("set/.hidden"); File(dir, "set/empty").mkdir(); put("other.txt")
        val items = top().filter { it.name != "other.txt" }

        zip(Zipper.together(dir, items).copy(name = "All"), delete = false)
        assertEquals(listOf("All.zip", "other.txt", "set/.hidden", "set/a/b.txt", "ゲーム.sfc").sorted(), files())
        // One that's there already is left alone, and so are the originals.
        assertTrue(zip(Zipper.together(dir, items).copy(name = "All"), delete = true).skipped)
        assertEquals(5, files().size)

        assertEquals("Deleted the originals", zip(ZipJob("Two", dir, items), delete = true).note)
        assertEquals(listOf("All.zip", "Two.zip", "other.txt"), files())
        assertTrue(!File(dir, "set").exists())
        ZipFile(File(dir, "Two.zip")).use { z ->
            assertEquals(setOf("set/", "set/a/", "set/empty/", "set/.hidden", "set/a/b.txt", "ゲーム.sfc"), z.entries().asSequence().map { it.name }.toSet())
            assertArrayEquals(data, z.getInputStream(z.getEntry("ゲーム.sfc")).readBytes())
        }
    }

    @Test
    fun stoppingOrFailingLeavesEverythingAsItWas() {
        File(dir, "a.bin").writeBytes(ByteArray(3_000_000).also { Random(2).nextBytes(it) }); put("b.txt")
        val before = files()
        for (phase in listOf("Zipping", "Checking")) {
            val e = runCatching { runBlocking { Zipper.zip(ZipJob("Z", dir, top()), true) { s, _, _ -> if (s == phase) throw CancellationException() } } }
            assertTrue(e.isFailure)
            assertEquals(before, files())
        }
        // Damage to the zip before it's checked must be noticed.
        val e = runCatching {
            runBlocking {
                var done = false
                Zipper.zip(ZipJob("Z", dir, top()), true) { s, _, _ ->
                    if (s == "Checking" && !done) { done = true; File(dir, "Z.zip.part").let { f -> java.io.RandomAccessFile(f, "rw").use { it.seek(f.length() * 2 / 3); it.write(ByteArray(40) { 0x55 }) } } }
                }
            }
        }
        assertTrue(e.isFailure)
        assertEquals(before, files())
        val gone = runCatching { zip(ZipJob("Z", dir, top() + File(dir, "missing")), true) }
        assertTrue(gone.isFailure)
        assertEquals(before, files())
    }
}
