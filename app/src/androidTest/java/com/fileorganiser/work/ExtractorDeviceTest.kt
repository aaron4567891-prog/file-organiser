package com.fileorganiser.work

import android.content.Context
import android.net.Uri
import android.os.Environment
import android.provider.DocumentsContract
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafStorage
import com.fileorganiser.storage.StorageFiles
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * Extracts real archives with the native library on a real device. Needs the app to
 * have been given access to all files or a games folder; everything happens in a "file-organiser-test" folder inside it.
 */
@RunWith(AndroidJUnit4::class)
class ExtractorDeviceTest {
    private val context: Context = InstrumentationRegistry.getInstrumentation().targetContext
    private val assets = InstrumentationRegistry.getInstrumentation().context.assets
    private lateinit var tree: Uri
    private lateinit var dir: Uri

    @Before
    fun setUp() {
        // With access to all files this goes through FilesProvider, like the built-in picker; otherwise through Android's storage.
        val folder = if (StorageFiles.allowed(context)) StorageFiles.treeUri(File(Environment.getExternalStorageDirectory(), "ROMs").apply { mkdirs() })
        else context.contentResolver.persistedUriPermissions.firstOrNull { it.isWritePermission }?.uri
        assumeTrue("allow access to all files or choose a games folder in the app first", folder != null)
        tree = folder!!
        clean()
    }

    private fun clean() {
        val root = SafStorage.treeRoot(tree)
        SafStorage.findChild(context, root, FOLDER)?.let { SafStorage.delete(context, it) }
        dir = SafStorage.createFolder(context, root, FOLDER)
    }

    /** The build tools unpack .gz assets, so those are stored under another name. */
    private fun asset(name: String) = assets.open(if (name.endsWith(".gz") || name.endsWith(".xz")) "$name.asset" else name)

    private fun put(vararg names: String) = names.forEach { n ->
        val uri = SafStorage.createFile(context, dir, n)
        context.contentResolver.openOutputStream(uri)!!.use { out -> asset(n).use { it.copyTo(out) } }
    }

    private fun archives(): List<ArchiveSet<SafDoc>> = SafStorage.scan(context, tree).archives.filter { it.dir.firstOrNull() == FOLDER }
    private fun extract(): Extractor.Result = runBlocking { Extractor(context).extract(archives().single(), dir) { _, _ -> } }
    private fun parts(prefix: String) = assets.list("")!!.filter { it.startsWith(prefix) }.sorted().toTypedArray()

    /** Every file below the test folder with its size, hidden ones included. */
    private fun files(): Map<String, Long> {
        val out = sortedMapOf<String, Long>()
        fun walk(id: String, path: String) {
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, id)
            context.contentResolver.query(children, arrayOf("document_id", "_display_name", "mime_type", "_size"), null, null, null)!!.use { c ->
                while (c.moveToNext()) {
                    val name = path + c.getString(1)
                    if (c.getString(2) == DocumentsContract.Document.MIME_TYPE_DIR) walk(c.getString(0), "$name/") else out[name] = c.getLong(3)
                }
            }
        }
        walk(DocumentsContract.getDocumentId(dir), "")
        return out
    }

    private fun bin(path: String): ByteArray {
        var at = dir
        for (p in path.split('/')) at = SafStorage.findChild(context, at, p)!!
        return context.contentResolver.openInputStream(at)!!.use { it.readBytes() }
    }

    private val original by lazy { assets.open("G (Disc 1).bin").use { it.readBytes() } }

    @Test
    fun zip7zAndTar() {
        for (name in listOf("many.zip", "many.7z", "many.tar.gz", "many.tar.xz", "many.tar.bz2", "many.tar")) {
            clean(); put(name)
            val r = extract()
            assertEquals(name, name == "many.tar.bz2", r.keep != null)
            assertEquals("many", r.name)
            assertTrue(name, original.contentEquals(bin("many/G (Disc 1).bin")))
            val expected = if ("tar" in name) 3 else 4
            assertEquals(files().toString(), expected, files().size)
            if (expected == 4) assertEquals("hello", String(bin("many/sub/ゲーム/é.txt")))
            // A second time does nothing.
            assertTrue(extract().skipped)
        }
    }

    @Test
    fun splitArchives() {
        for (prefix in listOf("split.7z.", "split.zip.")) {
            clean(); put(*parts(prefix))
            assertNull(extract().keep)
            assertTrue(original.contentEquals(bin("split/G (Disc 1).bin")))
        }
        clean(); put(*parts("test_read_format_rar5_multiarchive"))
        val r = extract()
        assertNull(r.keep)
        assertEquals(144608L + 365672, r.bytes)
        clean(); put(*parts("test_rar_multivolume_multiple_files"))
        assertNull(extract().keep)
    }

    @Test
    fun aSingleFileGoesNextToTheArchive() {
        for (name in listOf("one.zip", "G (Disc 1).bin.gz")) {
            clean(); put(name)
            assertNull(extract().keep)
            assertEquals(setOf(name, "G (Disc 1).bin"), files().keys)
            assertEquals(original.size.toLong(), files()["G (Disc 1).bin"])
            assertTrue(original.contentEquals(bin("G (Disc 1).bin")))
            assertTrue(name == "G (Disc 1).bin.gz" || extract().skipped)
        }
    }

    /** Only an archive with nothing but that file counts as extracted already. */
    @Test
    fun aFileThatExistsDoesNotHideTheRest() {
        for (name in listOf("many.zip", "many.7z")) {
            clean(); put("G (Disc 1).bin", name)
            assertTrue(!extract().skipped)
            assertEquals("hello", String(bin("many/sub/ゲーム/é.txt")))
            assertTrue(original.contentEquals(bin("many/G (Disc 1).bin")))
        }
    }

    @Test
    fun rar4AndRar5() {
        clean(); put("test_read_format_rar5_solid.rar")
        assertEquals(7, extract().also { assertNull(it.keep) }.files)
        clean(); put("test_read_format_rar5_compressed.rar")
        assertNull(extract().keep)
        assertEquals(1200L, files()["test.bin"])
        // This one has a link in it, so it extracts but says to keep the archive.
        clean(); put("test_read_format_rar_compress_best.rar")
        assertNotNull(extract().keep)
        assertEquals(20111L, files()["test_read_format_rar_compress_best/testdir/LibarchiveAddingTest.html"])
    }

    @Test
    fun badArchivesLeaveNothingBehind() {
        val rar5 = parts("test_read_format_rar5_multiarchive")
        val rar4 = parts("test_rar_multivolume_multiple_files")
        val cases = listOf(
            listOf("evil.zip"), listOf("clash.zip"), listOf("locked.zip"), listOf("locked.7z"),
            listOf("test_read_format_rar_encryption_data.rar"), listOf("test_read_format_rar5_encrypted.rar"),
            rar5.dropLast(1), rar5.take(1), rar4.dropLast(1), parts("split.7z.").dropLast(1), parts("split.zip.").dropLast(1),
        )
        for (names in cases) {
            clean(); put(*names.toTypedArray())
            val e = runCatching { extract() }.exceptionOrNull()
            println("BAD $names -> ${e?.message}")
            assertNotNull("$names was accepted", e)
            assertEquals(names.toSet(), files().keys)
        }
    }

    @Test
    fun damageIsNoticed() {
        for (name in listOf("many.zip", "many.7z", "many.tar.gz", "many.tar.xz", "G (Disc 1).bin.gz", "test_read_format_rar5_solid.rar", "test_read_format_rar_compress_best.rar")) {
            clean()
            val bytes = asset(name).use { it.readBytes() }
            bytes[bytes.size / 2] = (bytes[bytes.size / 2] + 1).toByte()
            context.contentResolver.openOutputStream(SafStorage.createFile(context, dir, name))!!.use { it.write(bytes) }
            val e = runCatching { extract() }.exceptionOrNull()
            println("DAMAGED $name -> ${e?.message}")
            assertNotNull("damage in $name wasn't noticed", e)
            assertEquals(setOf(name), files().keys)
        }
    }

    private companion object {
        const val FOLDER = "file-organiser-test"
    }
}
