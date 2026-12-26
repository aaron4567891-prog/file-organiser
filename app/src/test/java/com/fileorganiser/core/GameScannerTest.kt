package com.fileorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class GameScannerTest {
    private fun f(path: String, size: Long = RAW_SECTOR_SIZE * 100L): ScannedFile<String> {
        val parts = path.split('/')
        return ScannedFile(parts.dropLast(1), parts.last(), size, path)
    }

    private val cues = mapOf(
        "PSX/FF7/Final Fantasy VII (USA) (Disc 1).cue" to listOf("Final Fantasy VII (USA) (Disc 1).bin"),
        "PSX/FF7/Final Fantasy VII (USA) (Disc 2).cue" to listOf("Final Fantasy VII (USA) (Disc 2).bin"),
        "PSX/MGS (Disc 1)/MGS (Disc 1).cue" to listOf("MGS (Disc 1) (Track 1).bin", "MGS (Disc 1) (Track 2).bin"),
        "PSX/MGS (Disc 2)/MGS (Disc 2).cue" to listOf("MGS (Disc 2).bin"),
    )

    private fun scan(files: List<ScannedFile<String>>) = GameScanner.scan(files) { cues[it.handle] }

    @Test
    fun groupsDiscsAcrossFoldersAndBuildsRelativePlaylists() {
        val games = scan(
            listOf(
                f("PSX/FF7/Final Fantasy VII (USA) (Disc 2).cue", 200),
                f("PSX/FF7/Final Fantasy VII (USA) (Disc 1).cue", 200),
                f("PSX/FF7/Final Fantasy VII (USA) (Disc 1).bin"),
                f("PSX/FF7/Final Fantasy VII (USA) (Disc 2).bin"),
                f("PSX/FF7/Final Fantasy VII (USA).m3u", 80),
                f("PSX/MGS (Disc 1)/MGS (Disc 1).cue", 200),
                f("PSX/MGS (Disc 1)/MGS (Disc 1) (Track 1).bin"),
                f("PSX/MGS (Disc 1)/MGS (Disc 1) (Track 2).bin"),
                f("PSX/MGS (Disc 2)/MGS (Disc 2).cue", 200),
                f("PSX/MGS (Disc 2)/MGS (Disc 2).bin"),
                f("PSX/Crash Bandicoot (USA).chd", 5000),
                f("PSX/Riven (Disc 1).chd", 5000),
                f("PSX/Riven (Disc 2).chd", 5000),
                f("PSX/notes.txt", 10),
            )
        )
        assertEquals(listOf("Crash Bandicoot (USA)", "Final Fantasy VII (USA)", "MGS", "Riven"), games.map { it.title })

        val ff7 = games[1]
        assertEquals(listOf("PSX", "FF7"), ff7.commonDir)
        assertEquals(listOf("Final Fantasy VII (USA) (Disc 1).cue", "Final Fantasy VII (USA) (Disc 2).cue"), ff7.playlistLines())
        assertNull(ff7.blockerFor(Target.PBP))

        val mgs = games[2]
        assertEquals(listOf("PSX"), mgs.commonDir)
        assertEquals(listOf("MGS (Disc 1)/MGS (Disc 1).cue", "MGS (Disc 2)/MGS (Disc 2).cue"), mgs.playlistLines())

        val riven = games[3]
        assertEquals(DiscFamily.CHD, riven.family)
        assertEquals(listOf("Riven (Disc 1).chd", "Riven (Disc 2).chd"), riven.playlistLines())
        assertNull(riven.blockerFor(Target.PBP))

        assertTrue(!games[0].isMultiDisc)
    }

    @Test
    fun cookedIsoIsNotPbpEligible() {
        val games = scan(listOf(f("A (Disc 1).iso", 2048L * 1000), f("A (Disc 2).iso", 2048L * 1000)))
        assertEquals(1, games.size)
        assertNotNull(games[0].blockerFor(Target.PBP))
    }

    @Test
    fun cueParsingHandlesUnquotedNamesAndBom() {
        val cue = CueParser.parse("\uFEFFFILE game.bin BINARY\r\n  TRACK 01 MODE2/2352\r\n    INDEX 01 00:00:00\r\n")
        assertEquals(listOf("game.bin"), cue.referencedFiles)
        assertEquals(TrackType.DATA, cue.tracks.single().type)
    }

    @Test
    fun safeNames() {
        assertEquals("What_ Me_ (USA)", safeFileName("What? Me: (USA)"))
    }

    @Test
    fun spotsDuplicatesInsteadOfExtraDiscs() {
        val g = scan(
            listOf(
                f("Riven (Disc 1).chd", 5000), f("Riven (Disc 2).chd", 6000),
                f("Riven (Disc 1) (1).chd", 5000), f("Riven [Disc 2].chd", 6001),
                f("Crash.chd", 10), f("Crash (1).chd", 10), f("Crash (2).chd", 11),
            )
        )
        val riven = g.single { it.title == "Riven" }
        assertEquals(listOf("Riven (Disc 1).chd", "Riven (Disc 2).chd"), riven.discs.map { it.file.name })
        assertEquals(listOf("Riven (Disc 1) (1).chd", "Riven [Disc 2].chd"), riven.duplicates.map { it.name })
        assertEquals(1, g.single { it.title == "Crash" }.discCount)
        assertEquals(listOf("Crash (1).chd"), g.single { it.title == "Crash" }.duplicates.map { it.name })
        // Another size means another game, so it stays separate.
        assertEquals(1, g.count { it.title == "Crash (2)" })
    }

    @Test
    fun copiesInOtherFoldersAreSeparateGames() {
        val g = scan(
            listOf(
                f("psx/RE2 (Disc 1).chd"), f("psx/RE2 (Disc 2).chd"),
                f("dc/RE2/RE2 (Disc 1).chd"), f("dc/RE2/RE2 (Disc 2).chd"),
                f("a/Split (Disc 1).chd"), f("b/Split (Disc 2).chd"),
            )
        )
        val re2 = g.filter { it.title == "RE2" }
        assertEquals(2, re2.size)
        assertEquals(2, re2.map { it.id }.toSet().size)
        for (x in re2) {
            assertEquals(2, x.discs.size)
            assertEquals(1, x.otherCopies.size)
            assertTrue(x.duplicates.isEmpty())
        }
        assertEquals(2, g.single { it.title == "Split" }.discs.size)
    }

    @Test
    fun dreamcastDiscsAreNamedAfterTheirFolderAndHideTracks() {
        val gdi = "3\n1 0 4 2352 track01.bin 0\n2 756 0 2352 \"track 02.raw\" 0\n3 45000 4 2352 track03.bin 0\n"
        assertEquals(listOf("track01.bin", "track 02.raw", "track03.bin"), GdiParser.trackFiles(gdi))
        val files = (1..2).flatMap { n ->
            listOf("disc.gdi", "track01.bin", "track 02.raw", "track03.bin").map { f("Shenmue (Disc $n)/$it") }
        }
        val game = GameScanner.scan(files) { GdiParser.trackFiles(gdi) }.single()
        assertEquals("Shenmue", game.title)
        assertEquals(listOf("Shenmue (Disc 1)/disc.gdi", "Shenmue (Disc 2)/disc.gdi"), game.playlistLines())
        assertNull(game.blockerFor(Target.M3U))
        for (t in listOf(Target.PBP, Target.CHD, Target.BIN)) assertNotNull(game.blockerFor(t))
    }

    @Test
    fun multiDiscPbpCountsItsDiscs() {
        val g = GameScanner.scan(listOf(f("FF7.pbp")), pbpDiscs = { 3 }) { null }.single()
        assertTrue(g.isMultiDisc)
        assertEquals(listOf("FF7 (Disc 1)", "FF7 (Disc 2)", "FF7 (Disc 3)"), g.discNames())
        assertNotNull(g.blockerFor(Target.PBP))
        assertNull(g.blockerFor(Target.CHD))
    }

    @Test
    fun onlyCertainlyDeadPlaylistsAreBroken() {
        val present = setOf(listOf("psx") to "a (disc 1).chd")
        fun broken(text: String) = Playlists.isBroken(listOf("psx"), text, 6) { d, n -> (d to n.lowercase()) in present }
        assertTrue(broken("X (Disc 1).chd\nX (Disc 2).chd\n"))
        assertTrue(broken("\uFEFF#EXTM3U\r\nsub\\X.cue\r\n../dc/Y.gdi|Label\r\n"))
        for (alive in listOf(
            "", "#only a comment", "A (Disc 1).chd\nX (Disc 2).chd", "/storage/emulated/0/X.chd", "C:\\X.chd",
            "http://x/X.chd", "../../X.chd", ".hidden/X.chd", "1/2/3/4/5/6/X.chd", "song.mp3", "X%20Y.chd", "X\uFFFD.chd",
            "X.chd\n/abs/Y.chd",
        )) assertTrue(alive, !broken(alive))
    }
}
