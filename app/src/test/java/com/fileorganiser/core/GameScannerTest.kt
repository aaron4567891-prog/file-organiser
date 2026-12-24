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
        assertNull(ff7.pbpBlocker)

        val mgs = games[2]
        assertEquals(listOf("PSX"), mgs.commonDir)
        assertEquals(listOf("MGS (Disc 1)/MGS (Disc 1).cue", "MGS (Disc 2)/MGS (Disc 2).cue"), mgs.playlistLines())

        val riven = games[3]
        assertEquals(DiscFamily.CHD, riven.family)
        assertEquals(listOf("Riven (Disc 1).chd", "Riven (Disc 2).chd"), riven.playlistLines())
        assertNull(riven.pbpBlocker)

        assertTrue(!games[0].isMultiDisc)
    }

    @Test
    fun cookedIsoIsNotPbpEligible() {
        val games = scan(listOf(f("A (Disc 1).iso", 2048L * 1000), f("A (Disc 2).iso", 2048L * 1000)))
        assertEquals(1, games.size)
        assertNotNull(games[0].pbpBlocker)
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
}
