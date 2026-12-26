package com.fileorganiser.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import androidx.compose.material3.SnackbarHostState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.ViewRootForTest
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onRoot
import com.fileorganiser.core.ArchiveFinder
import com.fileorganiser.core.GameScanner
import com.fileorganiser.core.ScannedFile
import com.fileorganiser.core.Target
import com.fileorganiser.storage.Library
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.ui.theme.AppTheme
import com.fileorganiser.work.ConversionOptions
import com.fileorganiser.work.ConversionState
import com.fileorganiser.work.Task
import com.fileorganiser.work.TaskResult
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** Opt-in: set SCREENSHOT_DIR to save a picture of every section. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [30])
class ScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private fun file(path: String): ScannedFile<SafDoc> {
        val parts = path.split('/')
        return ScannedFile(parts.dropLast(1), parts.last(), 400_000_000, SafDoc(Uri.parse("content://x/$path"), path))
    }

    private fun shoot(prefix: String) {
        val dir = System.getenv("SCREENSHOT_DIR")
        assumeTrue(dir != null)
        val names = listOf(
            "Final Fantasy VII (USA) (Disc 1).chd", "Final Fantasy VII (USA) (Disc 2).chd", "Final Fantasy VII (USA) (Disc 3).chd",
            "Dragon Valor (USA) (Disc 1).chd", "Dragon Valor (USA) (Disc 2).chd", "Dragon Valor (USA) (Disc 1) (1).chd",
            "Dreamcast/Shenmue (Disc 1)/disc.gdi", "Dreamcast/Shenmue (Disc 2)/disc.gdi",
            "Metal Gear Solid (Europe) (Disc 1).cue", "Metal Gear Solid (Europe) (Disc 2).cue", "Crash Bandicoot (USA).chd",
        ).map { file("PSX/$it") }
        val games = GameScanner.scan(names) { null }
        val library = Library(Uri.EMPTY, games, emptyMap(), emptyMap(), listOf(file("PSX/Xenogears.m3u"), file("PSX/Riven.m3u")), ArchiveFinder.find(listOf("Chrono Cross (USA).7z", "Vagrant Story (USA).zip", "Xenogears (USA).part1.rar", "Xenogears (USA).part2.rar", "Riven (Europe).part2.rar", "Ape Escape.iso.gz").map { file("PSX/$it") }))
        val folder = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AROMs")
        val full = UiState(folder = folder, library = library, selected = games.take(2).map { it.id }.toSet(), selectedArchives = setOf("PSX/Chrono Cross (USA).7z"))
        val busy = ConversionState(
            running = true, queued = 3, progress = .42f, bytesPerSecond = 48_000_000, status = "Converting disc 1 of 2",
            current = Task(1, Target.PBP, games[1], library, ConversionOptions(6, false, null)),
            results = listOf(
                TaskResult(1, "Parasite Eve (USA)", Target.PBP, true, "Created Parasite Eve (USA).pbp · 2 discs · 812.4 MB"),
                TaskResult(2, "Panzer Dragoon Saga", Target.PBP, false, "This isn't a PlayStation 1 disc, and PBP only works for those"),
            ),
        )
        var ui by mutableStateOf(full)
        var section by mutableStateOf(Section.GAMES)
        var dialog by mutableStateOf(false)
        compose.setContent {
            AppTheme {
                AppFrame(section, {}, ui, busy, SnackbarHostState(), AppActions())
                if (dialog) FormatDialog(ui.selectedGames, true, {}, {}, {})
            }
        }
        fun save(name: String) {
            compose.waitForIdle()
            val node = if (dialog) compose.onNode(isDialog()) else compose.onRoot()
            val view = (node.fetchSemanticsNode().root as ViewRootForTest).view.rootView
            compose.runOnUiThread {
                val image = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(image))
                File(dir!!, "$prefix-$name.png").outputStream().use { image.compress(Bitmap.CompressFormat.PNG, 100, it) }
            }
        }
        for (s in Section.entries) { section = s; save(s.name.lowercase()) }
        section = Section.GAMES
        dialog = true; save("convert"); dialog = false
        ui = UiState(); save("welcome")
    }

    @Test
    @Config(qualifiers = "w411dp-h891dp-xhdpi")
    fun portrait() = shoot("portrait")

    @Test
    @Config(qualifiers = "w840dp-h473dp-land-night-xhdpi")
    fun landscapeDark() = shoot("landscape")
}
