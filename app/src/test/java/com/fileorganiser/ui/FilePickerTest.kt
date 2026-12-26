package com.fileorganiser.ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import com.fileorganiser.storage.StorageFiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], qualifiers = "w411dp-h891dp")
class FilePickerTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private fun waitFor(text: String) = compose.waitUntil(10_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }
    private fun tap(text: String) { waitFor(text); compose.onNodeWithText(text).performClick() }

    @Test
    fun browseTickAndChoose() {
        val card = File(tmp.root, "card").apply { mkdir() }
        val inner = File(tmp.root, "inner")
        val psx = File(inner, "ROMs/PSX").apply { mkdirs() }
        File(inner, ".hidden").mkdir()
        for (n in listOf("G (Disc 1).chd", "Old.r00", "Old.rar", "readme.txt", "G.srm")) File(psx, n).writeText("x")
        var picked: Pair<File, List<File>>? = null
        var purpose by mutableStateOf(PickFor.GAMES)
        compose.setContent {
            FileBrowser(
                purpose, listOf(StorageFiles.Volume("Internal storage", inner, false), StorageFiles.Volume("SD card", card, true)), File(inner, "ROMs"),
                onPick = { d, f -> picked = d to f }, onUseAndroidPicker = {}, onClose = {},
            )
        }
        // Opens where the games folder is now; a whole folder can be used as it is.
        waitFor("PSX")
        compose.onNodeWithText("Use this folder").performClick()
        assertEquals(File(inner, "ROMs") to emptyList<File>(), picked)

        tap("PSX")
        waitFor("readme.txt")
        compose.onNodeWithText("readme.txt").assertIsNotEnabled()
        tap("G (Disc 1).chd"); tap("Old.r00")
        compose.onNodeWithText("Open 2 files").performClick()
        assertEquals(psx, picked!!.first)
        assertEquals(setOf("G (Disc 1).chd", "Old.r00"), picked!!.second.map { it.name }.toSet())

        // Ticks don't follow into another folder.
        tap("Internal storage"); waitFor("ROMs")
        compose.onNodeWithText("Use this folder").assertExists()
        compose.onNodeWithText(".hidden").assertDoesNotExist()

        tap("Storage"); tap("SD card"); waitFor("Empty folder")
        waitFor("Empty folder")
        compose.onNodeWithText("Use this folder").performClick()
        assertEquals(card, picked!!.first)
        assertTrue(picked!!.second.isEmpty())

        // Files can't be ticked when choosing where to save.
        purpose = PickFor.OUTPUT
        tap("Storage"); tap("Internal storage"); tap("ROMs"); tap("PSX"); waitFor("G (Disc 1).chd")
        compose.onNodeWithText("G (Disc 1).chd").assertIsNotEnabled()

        // For zipping, everything but archives can be ticked, folders too. Select all skips saves.
        purpose = PickFor.ZIP
        waitFor("Select all")
        compose.onNodeWithText("Old.rar").assertIsNotEnabled()
        compose.onNodeWithText("Zip…").assertIsNotEnabled()
        compose.onNodeWithText("Select all").performClick()
        compose.onNodeWithText("Zip 2…").performClick()
        assertEquals(setOf("G (Disc 1).chd", "readme.txt"), picked!!.second.map { it.name }.toSet())
        tap("ROMs"); waitFor("PSX")
        compose.onNodeWithContentDescription("Tick PSX").performClick()
        compose.onNodeWithText("Zip 1…").performClick()
        assertEquals(File(inner, "ROMs") to listOf(psx), picked)
    }
}
