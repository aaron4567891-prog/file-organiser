package com.fileorganiser.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.pm.ProviderInfo
import android.provider.DocumentsContract
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasScrollAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.fileorganiser.work.ConversionManager
import com.fileorganiser.work.FolderProvider
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/** Taps through the real screen over a folder of fake games. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [25], qualifiers = "w411dp-h891dp")
class MainScreenTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @get:Rule
    val compose = createComposeRule()

    private fun waitFor(text: String) = compose.waitUntil(10_000) {
        compose.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()
    }

    private fun show(text: String) = compose.onNode(hasScrollAction()).performScrollToNode(hasText(text, substring = true))

    @Test
    fun convertMenuDuplicatesAndPlaylistCleanup() {
        for (n in listOf("G (Disc 1).chd", "G (Disc 2).chd", "G (Disc 1) (1).chd")) File(tmp.root, n).writeText("x")
        File(tmp.root, "Dead.m3u").writeText("Dead (Disc 1).chd\n")
        File(tmp.root, "G.m3u").writeText("G (Disc 1).chd\nG (Disc 2).chd\n")

        val app = ApplicationProvider.getApplicationContext<Application>()
        FolderProvider.root = tmp.root
        val authority = "com.fileorganiser.test.documents"
        Robolectric.buildContentProvider(FolderProvider::class.java).create(ProviderInfo().apply {
            this.authority = authority
            exported = true
            grantUriPermissions = true
            readPermission = "android.permission.MANAGE_DOCUMENTS"
            writePermission = "android.permission.MANAGE_DOCUMENTS"
        })
        val tree = DocumentsContract.buildTreeDocumentUri(authority, "root")
        app.contentResolver.takePersistableUriPermission(
            tree, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        app.getSharedPreferences("settings", Context.MODE_PRIVATE).edit()
            .putString("folder", tree.toString()).putBoolean("delete_originals", true).commit()

        val vm = MainViewModel(app)
        compose.setContent { MainScreen(vm) }
        waitFor("1 multi-disc games")
        show("Duplicate, not used: G (Disc 1) (1).chd")

        // Convert menu, then the delete warning; cancelling starts nothing.
        compose.onNodeWithText("Convert…").performClick()
        compose.onNodeWithText("To PBP (1)").assertIsEnabled()
        compose.onNodeWithText("To CHD (0)").assertIsNotEnabled()
        compose.onNodeWithText("To BIN/CUE or ISO (1)").performClick()
        compose.onNodeWithText("Delete originals after converting?").assertExists()
        compose.onNodeWithText("its BIN/CUE or ISO files", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        assertEquals(false, ConversionManager.state.value.running)

        // Only the playlist whose discs are gone is offered and removed.
        show("1 playlist points to discs that are gone")
        compose.onNodeWithText("Remove…").performClick()
        compose.onNodeWithText("• Dead.m3u").assertExists()
        compose.onNodeWithText("Delete 1").performClick()
        compose.waitUntil(10_000) { !File(tmp.root, "Dead.m3u").exists() }
        assertEquals(4, tmp.root.list()!!.size)
    }
}
