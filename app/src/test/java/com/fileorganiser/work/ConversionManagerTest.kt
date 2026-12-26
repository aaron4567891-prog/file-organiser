package com.fileorganiser.work

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.fileorganiser.core.ArchiveEnd
import com.fileorganiser.core.ConversionException
import com.fileorganiser.core.RAW_SECTOR_SIZE
import com.fileorganiser.core.Target
import com.fileorganiser.storage.FilesProvider
import com.fileorganiser.storage.Library
import com.fileorganiser.storage.SafStorage
import com.fileorganiser.storage.StorageFiles
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.File
import java.nio.ByteBuffer
import java.util.Random

/** Runs the real queue against real files, above all to see what "Delete originals" removes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25]) // Robolectric can only query a DocumentsProvider in its pre-Android 8 form
class ConversionManagerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    private val context: Context get() = ApplicationProvider.getApplicationContext()
    private val tree: Uri get() = StorageFiles.treeUri(tmp.root)

    @Before
    fun setUp() {
        shadowOf(context as Application).grantPermissions(*StorageFiles.OLD_PERMISSIONS)
        ConversionManager.clearResults()
    }

    @After
    fun tearDown() = ConversionManager.cancelAll()

    /** A small raw disc; [ps1] puts a PlayStation volume descriptor on it. */
    private fun disc(path: String, seed: Long, ps1: Boolean = true) {
        val rnd = Random(seed)
        val data = ByteArray(60 * RAW_SECTOR_SIZE)
        for (s in 0 until 60) {
            val o = s * RAW_SECTOR_SIZE
            data[o + 15] = 2
            for (i in 24 until 200) data[o + i] = rnd.nextInt().toByte()
        }
        if (ps1) "\u0001CD001\u0001\u0000PLAYSTATION".toByteArray().copyInto(data, 16 * RAW_SECTOR_SIZE + 24)
        val f = File(tmp.root, path)
        f.parentFile!!.mkdirs()
        File(f.path + ".bin").writeBytes(data)
        File(f.path + ".cue").writeText("FILE \"${f.name}.bin\" BINARY\n  TRACK 01 MODE2/2352\n    INDEX 01 00:00:00\n")
    }

    private fun put(path: String, text: String) = File(tmp.root, path).writeText(text)
    private fun scan(): Library = SafStorage.scan(context, tree)
    private fun files() = tmp.root.walk().filter { it.isFile }.map { it.relativeTo(tmp.root).invariantSeparatorsPath }.sorted().toList()

    private fun run(target: Target, delete: Boolean, overwrite: Boolean = false, title: String? = null): List<TaskResult> {
        val library = scan()
        val games = library.games.filter { it.blockerFor(target) == null && (title == null || it.title == title) }
        ConversionManager.clearResults()
        ConversionManager.enqueue(context, target, games, library, ConversionOptions(6, overwrite, null, delete))
        val end = System.currentTimeMillis() + 30_000
        while (ConversionManager.state.value.running && System.currentTimeMillis() < end) Thread.sleep(20)
        assertFalse("timed out", ConversionManager.state.value.running)
        return ConversionManager.state.value.results
    }

    @Test
    fun convertsAroundTheHouseAndDeletesOnlyOriginals() {
        disc("G (Disc 1)", 1); disc("G (Disc 2)", 2)
        val original = File(tmp.root, "G (Disc 2).bin").readBytes()
        put("G.m3u", "G (Disc 1).cue\nG (Disc 2).cue\n")
        put("mixed.m3u", "G (Disc 1).cue\nOther.chd\n")
        put("notes.txt", "keep")

        val pbp = run(Target.PBP, delete = true).single()
        assertTrue(pbp.message, pbp.success)
        assertEquals(listOf("G.pbp", "mixed.m3u", "notes.txt"), files())

        assertTrue(run(Target.CHD, delete = true).single().success)
        assertEquals(listOf("G (Disc 1).chd", "G (Disc 2).chd", "mixed.m3u", "notes.txt"), files())

        assertTrue(run(Target.BIN, delete = true).single().success)
        assertEquals(
            listOf("G (Disc 1).bin", "G (Disc 1).cue", "G (Disc 2).bin", "G (Disc 2).cue", "mixed.m3u", "notes.txt"), files(),
        )
        assertTrue(original.contentEquals(File(tmp.root, "G (Disc 2).bin").readBytes()))
    }

    /** Every kind of input, two discs each, holding the same data track and audio track. */
    private fun makeInput(kind: String) {
        val rnd = Random(9)
        val audio = ByteArray(40 * RAW_SECTOR_SIZE).also { rnd.nextBytes(it) }
        for (n in 1..2) {
            disc("tmp", n.toLong())
            val data = File(tmp.root, "tmp.bin").readBytes()
            File(tmp.root, "tmp.bin").delete(); File(tmp.root, "tmp.cue").delete()
            val name = "G (Disc $n)"
            val sheet = "FILE \"$name.bin\" BINARY\n TRACK 01 MODE2/2352\n  INDEX 01 00:00:00\n TRACK 02 AUDIO\n  INDEX 00 00:00:60\n  INDEX 01 00:00:70\n"
            when (kind) {
                "split" -> {
                    File(tmp.root, "$name (Track 1).bin").writeBytes(data)
                    File(tmp.root, "$name (Track 2).bin").writeBytes(audio)
                    put(
                        "$name.cue",
                        "FILE \"$name (Track 1).bin\" BINARY\n TRACK 01 MODE2/2352\n  INDEX 01 00:00:00\n" +
                            "FILE \"$name (Track 2).bin\" BINARY\n TRACK 02 AUDIO\n  INDEX 00 00:00:00\n  INDEX 01 00:00:10\n",
                    )
                }
                "ccd" -> {
                    File(tmp.root, "$name.img").writeBytes(data + audio)
                    put("$name.ccd", "[CloneCD]\r\nVersion=3\r\n[TRACK 1]\r\nMODE=2\r\nINDEX 1=0\r\n[TRACK 2]\r\nMODE=0\r\nINDEX 0=60\r\nINDEX 1=70\r\n")
                    put("$name.sub", "x")
                }
                "bin", "img", "iso" -> File(tmp.root, "$name.$kind").writeBytes(data) // no track list: data only
                else -> { File(tmp.root, "$name.bin").writeBytes(data + audio); put("$name.cue", sheet) }
            }
        }
        val target = mapOf("chd" to Target.CHD, "pbp" to Target.PBP)[kind] ?: return
        assertTrue(run(target, delete = true).single().success)
    }

    @Test
    fun everyInputTypeConvertsToEveryOutput() {
        for (kind in listOf("cue", "split", "ccd", "bin", "img", "iso", "chd", "pbp")) {
            for (target in listOf(Target.PBP, Target.CHD, Target.BIN)) {
                tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
                makeInput(kind)
                val source = scan().games.single()
                assertEquals("$kind discs", 2, source.discCount)
                if (source.blockerFor(target) != null) continue
                assertTrue("$kind to $target", run(target, delete = true).single().let { it.success && "deleted" in it.message })
                val expected = when (target) {
                    Target.PBP -> listOf("G.pbp")
                    Target.CHD -> listOf("G (Disc 1).chd", "G (Disc 2).chd")
                    else -> listOf("G (Disc 1).bin", "G (Disc 1).cue", "G (Disc 2).bin", "G (Disc 2).cue")
                }
                assertEquals("$kind to $target", expected, files())
                // Back to BIN, where the bytes and the tracks can be checked directly.
                if (target != Target.BIN) assertTrue(run(Target.BIN, delete = true).single().success)
                val made = (1..2).map { n -> File(tmp.root, "G (Disc $n).bin").readBytes() to File(tmp.root, "G (Disc $n).cue").readText() }
                tmp.root.listFiles()!!.forEach { it.delete() }
                val plain = kind in listOf("bin", "img", "iso")
                makeInput("cue")
                for (n in 1..2) {
                    val want = File(tmp.root, "G (Disc $n).bin").readBytes().let { if (plain) it.copyOf(60 * RAW_SECTOR_SIZE) else it }
                    assertTrue("$kind to $target, disc $n", want.contentEquals(made[n - 1].first))
                    assertEquals(!plain, "INDEX 00 00:00:60\n    INDEX 01 00:00:70" in made[n - 1].second)
                }
            }
        }
    }

    @Test
    fun everyInputTypeMakesAPlaylist() {
        for (kind in listOf("cue", "split", "ccd", "bin", "img", "iso", "chd", "gdi", "cdi")) {
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            if (kind == "gdi" || kind == "cdi") for (n in 1..2) put("G (Disc $n).$kind", "x") else makeInput(kind)
            assertTrue(run(Target.M3U, delete = true).single().success)
            val ext = when (kind) { "split" -> "cue"; "ccd" -> "img"; else -> kind }
            assertEquals("G (Disc 1).$ext\nG (Disc 2).$ext\n", File(tmp.root, "G.m3u").readText())
            assertTrue(scan().brokenPlaylists.isEmpty())
        }
    }

    /** A 2048-byte .iso; [sectors] = 147 * n also fits raw sectors, which must not confuse anything. */
    private fun iso(name: String, system: String, sectors: Int): ByteArray {
        val b = ByteArray(sectors * 2048).also { Random(4).nextBytes(it) }
        b.fill(0, 40 * 2048, 60 * 2048)
        b.fill(0, 16 * 2048, 17 * 2048)
        "\u0001CD001\u0001\u0000$system".toByteArray().copyInto(b, 16 * 2048)
        File(tmp.root, name).writeBytes(b)
        return b
    }

    @Test
    fun isosBecomeChdsAndBack() {
        for (sectors in listOf(147 * 2, 301)) {
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            val psp = iso("Psp.iso", "PSP GAME", sectors)
            assertTrue(run(Target.PBP, delete = true).none { it.success })
            assertEquals(listOf("Psp.iso"), files())
            assertTrue(run(Target.CHD, delete = true).single().let { it.success && "deleted" in it.message })
            assertEquals(listOf("Psp.chd"), files())
            assertTrue(run(Target.PBP, delete = true).none { it.success })
            assertTrue(run(Target.BIN, delete = true).single().success)
            assertEquals(listOf("Psp.iso"), files())
            assertTrue(psp.contentEquals(File(tmp.root, "Psp.iso").readBytes()))

            // A CD game gets full CD sectors around the same data.
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            val cd = iso("Cd.iso", "SEGA", sectors)
            assertTrue(run(Target.CHD, delete = true).single().success)
            assertTrue(run(Target.BIN, delete = true).single().success)
            assertEquals(listOf("Cd.bin", "Cd.cue"), files())
            val raw = File(tmp.root, "Cd.bin").readBytes()
            assertEquals(sectors * RAW_SECTOR_SIZE, raw.size)
            for (s in 0 until sectors) for (i in 0 until 2048) assertEquals(cd[s * 2048 + i], raw[s * RAW_SECTOR_SIZE + 16 + i])
        }
    }

    @Test
    fun unsupportedFilesFailWithoutLosingAnything() {
        put("W.wav", "x")
        put("W.cue", "FILE \"W.wav\" WAVE\n TRACK 01 AUDIO\n  INDEX 01 00:00:00\n")
        put("Bad.chd", "not a chd"); put("Bad2.pbp", "not a pbp")
        File(tmp.root, "Wii.iso").writeBytes(ByteArray(2048 * 20).also { byteArrayOf(0x5D, 0x1C, 0x9E.toByte(), 0xA3.toByte()).copyInto(it, 0x18) })
        File(tmp.root, "Cube.iso").writeBytes(ByteArray(2048 * 20).also { byteArrayOf(0xC2.toByte(), 0x33, 0x9F.toByte(), 0x3D).copyInto(it, 0x1C) })
        val before = files()
        for (t in listOf(Target.PBP, Target.CHD, Target.BIN)) {
            assertTrue(run(t, delete = true).none { it.success })
            assertEquals(before, files())
        }
    }

    @Test
    fun keepsOriginalsByDefaultAndSkipsExisting() {
        disc("G (Disc 1)", 1); disc("G (Disc 2)", 2)
        put("G.m3u", "G (Disc 1).cue\nG (Disc 2).cue\n")
        val before = files()
        assertTrue(run(Target.PBP, delete = false).single().success)
        assertEquals((before + "G.pbp").sorted(), files())
        // A skipped game must not lose its originals.
        assertTrue("skipped" in run(Target.PBP, delete = true, title = "G").single().message)
        assertEquals((before + "G.pbp").sorted(), files())
    }

    @Test
    fun otherConsolesAreRefusedAsPbpWithNothingLost() {
        disc("Sat (Disc 1)", 1, ps1 = false); disc("Sat (Disc 2)", 2, ps1 = false)
        val before = files()
        assertFalse(run(Target.PBP, delete = true).single().success)
        assertEquals(before, files())
        assertTrue(run(Target.CHD, delete = true).single().success)
        assertEquals(listOf("Sat (Disc 1).chd", "Sat (Disc 2).chd"), files())
    }

    @Test
    fun duplicatesAndSharedTracksSurvive() {
        disc("G (Disc 1)", 1); disc("G (Disc 2)", 2)
        File(tmp.root, "G (Disc 1).cue").copyTo(File(tmp.root, "G [Disc 1].cue")) // same .bin
        assertTrue(run(Target.PBP, delete = true).single().success)
        assertEquals(listOf("G (Disc 1).bin", "G [Disc 1].cue", "G.pbp"), files())
    }

    @Test
    fun aSecondCopyNeverReplacesTheFirstOnesFile() {
        disc("a/G", 1); disc("b/G", 2)
        assertEquals(2, scan().games.size)
        val out = File(tmp.root, "out").apply { mkdir() }
        val library = scan()
        val outTree = StorageFiles.treeUri(out)
        ConversionManager.enqueue(context, Target.CHD, library.games, library, ConversionOptions(6, true, outTree, true))
        while (ConversionManager.state.value.running) Thread.sleep(20)
        assertEquals(1, ConversionManager.state.value.results.count { it.success })
        assertEquals(listOf("b/G.bin", "b/G.cue", "out/G.chd"), files())
        assertTrue(out.list()!!.size == 1)
    }

    @Test
    fun findsPlaylistsThatNoLongerWork() {
        disc("G (Disc 1)", 1)
        put("G.m3u", "G (Disc 1).cue\nG (Disc 2).cue\n")
        put("Dead.m3u", "Dead (Disc 1).chd\nDead (Disc 2).chd\n")
        put("Abs.m3u", "/storage/emulated/0/x.chd\n")
        assertEquals(listOf("Dead.m3u"), scan().brokenPlaylists.map { it.name })
    }

    /** Stands in for the native library, which only runs on Android. */
    private class FakeReader(names: List<String>, override val end: ArchiveEnd, private val damaged: Boolean) : ArchiveReader {
        private val left = names.toMutableList()
        private var unread = false
        override val progress = 0f
        override fun next(): ArchiveReader.Entry? {
            unread = true
            return left.removeFirstOrNull()?.let { ArchiveReader.Entry(it, ArchiveReader.Kind.FILE, 4) }
        }

        override fun read(buffer: ByteBuffer): Int {
            buffer.clear()
            if (unread) buffer.put("data".toByteArray())
            buffer.flip()
            if (!unread && damaged && left.isEmpty()) throw ConversionException("damaged")
            unread = false
            return buffer.remaining()
        }

        override fun close() = Unit
    }

    private fun extract(vararg names: String, end: ArchiveEnd = ArchiveEnd.COMPLETE, damaged: Boolean = false, delete: Boolean = true): TaskResult {
        ConversionManager.extractor = { c -> Extractor(c) { FakeReader(names.toList(), end, damaged) } }
        val library = scan()
        ConversionManager.clearResults()
        ConversionManager.extract(context, library.archives, library, ConversionOptions(6, false, null, delete))
        val stop = System.currentTimeMillis() + 30_000
        while (ConversionManager.state.value.running && System.currentTimeMillis() < stop) Thread.sleep(20)
        assertFalse("timed out", ConversionManager.state.value.running)
        ConversionManager.extractor = { Extractor(it) }
        return ConversionManager.state.value.results.single()
    }

    @Test
    fun archivesAreOnlyDeletedOnceEverythingIsOut() {
        fun reset() {
            tmp.root.listFiles()!!.forEach { it.deleteRecursively() }
            put("G.part1.rar", "x"); put("G.part2.rar", "x"); put("notes.txt", "keep")
        }
        val before = listOf("G.part1.rar", "G.part2.rar", "notes.txt")
        val made = listOf("G/a.bin", "G/a.cue")

        reset()
        assertTrue(extract("a.bin", "a.cue", delete = false).success)
        assertEquals(before.take(2) + made + "notes.txt", files())
        // Already there: skipped, and the archive stays even with deleting on.
        assertTrue("skipped" in extract("a.bin", "a.cue").message)
        assertEquals(before.take(2) + made + "notes.txt", files())

        reset()
        assertTrue("Deleted the archive" in extract("a.bin", "a.cue").message)
        assertEquals(made + "notes.txt", files())

        reset()
        assertTrue("Archive kept" in extract("a.bin", "a.cue", end = ArchiveEnd.UNKNOWN).message)
        assertEquals(before.take(2) + made + "notes.txt", files())

        // A file that's there already only counts when it's all the archive holds.
        reset(); put("a.bin", "data")
        assertTrue("skipped" in extract("a.bin").message)
        assertEquals((before + "a.bin").sorted(), files())
        assertTrue("Deleted the archive" in extract("a.bin", "a.cue").message)
        assertEquals((made + "a.bin" + "notes.txt").sorted(), files())

        for (bad in listOf<() -> TaskResult>(
            { extract("a.bin", "a.cue", damaged = true) },
            { extract("a.bin", "a.cue", end = ArchiveEnd.MORE_PARTS) },
            { extract("a.bin", "../a.cue") },
        )) {
            reset()
            assertFalse(bad().success)
            assertEquals(before, files())
        }
    }

    @Test
    fun pickedFilesLeadToTheirGameOrArchive() {
        disc("G (Disc 1)", 1); disc("G (Disc 2)", 2); disc("Other", 3)
        put("A.part1.rar", "x"); put("A.part2.rar", "x"); put("notes.txt", "x")
        val library = scan()
        fun pick(name: String) = library.containing(context, setOf(File(tmp.root, name))).let { (games, archives) ->
            library.games.filter { it.id in games }.map { it.title } + library.archives.filter { it.id in archives }.map { it.title }
        }
        assertEquals(listOf("G"), pick("G (Disc 2).cue"))
        assertEquals(listOf("G"), pick("G (Disc 1).bin")) // through its cue
        assertEquals(listOf("Other"), pick("Other.cue"))
        assertEquals(listOf("A"), pick("A.part2.rar"))
        assertEquals(emptyList<String>(), pick("notes.txt"))
    }

    @Test
    fun plainFilesAreNeverOverwrittenOrReachedFromOutsideTheFolder() {
        put("a.txt", "a"); put("b.txt", "b"); File(tmp.root, "sub").mkdir(); put("sub/a.txt", "old")
        val root = SafStorage.treeRoot(tree)
        val a = SafStorage.findChild(context, root, "a.txt")!!
        assertTrue(runCatching { SafStorage.rename(context, a, "b.txt") }.isFailure)
        assertFalse(SafStorage.move(context, a, root, SafStorage.findChild(context, root, "sub")!!))
        assertTrue(runCatching { SafStorage.createFile(context, root, "../evil.txt") }.isFailure)
        assertEquals("b", File(tmp.root, "b.txt").readText())
        assertEquals("old", File(tmp.root, "sub/a.txt").readText())
        val provider = FilesProvider()
        assertTrue(provider.isChildDocument("/s/ROMs", "/s/ROMs/x/y"))
        assertFalse(provider.isChildDocument("/s/ROMs", "/s/ROMs2/x"))
        assertFalse(provider.isChildDocument("/s/ROMs", "/s/ROMs/../x"))
    }
}
