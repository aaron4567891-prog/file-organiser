package com.fileorganiser.storage

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException

/**
 * Serves plain files to this app in the same form as Android's own storage, so that folders chosen in
 * the built-in picker and folders chosen in Android's picker work the same everywhere else.
 *
 * Document ids are absolute paths. No other app can reach it: it asks for a permission that only the
 * system has, and it isn't announced to Android's picker.
 */
class FilesProvider : DocumentsProvider() {
    private val columns = arrayOf(
        Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME, Document.COLUMN_MIME_TYPE,
        Document.COLUMN_SIZE, Document.COLUMN_LAST_MODIFIED, Document.COLUMN_FLAGS,
    )

    override fun onCreate() = true

    override fun queryRoots(projection: Array<out String>?): Cursor = MatrixCursor(arrayOf("root_id"))

    override fun isChildDocument(parent: String, child: String) =
        ".." !in child.split('/') && (child == parent || child.startsWith(parent.trimEnd('/') + "/"))

    private fun MatrixCursor.add(f: File, id: String) = addRow(columnNames.map {
        when (it) {
            Document.COLUMN_DOCUMENT_ID -> id
            Document.COLUMN_DISPLAY_NAME -> f.name
            Document.COLUMN_MIME_TYPE -> if (f.isDirectory) Document.MIME_TYPE_DIR else "application/octet-stream"
            Document.COLUMN_SIZE -> f.length()
            Document.COLUMN_LAST_MODIFIED -> f.lastModified()
            Document.COLUMN_FLAGS -> Document.FLAG_SUPPORTS_WRITE or Document.FLAG_SUPPORTS_DELETE or
                Document.FLAG_SUPPORTS_RENAME or Document.FLAG_SUPPORTS_MOVE or Document.FLAG_DIR_SUPPORTS_CREATE
            else -> null
        }
    })

    override fun queryDocument(id: String, projection: Array<out String>?): Cursor {
        val f = File(id)
        if (!f.exists()) throw FileNotFoundException("$id is gone")
        return MatrixCursor(projection ?: columns).apply { add(f, id) }
    }

    override fun queryChildDocuments(id: String, projection: Array<out String>?, sort: String?): Cursor {
        val files = StorageFiles.list(File(id)) ?: throw FileNotFoundException("Can't open $id")
        return MatrixCursor(projection ?: columns).apply { files.forEach { add(it, "${id.trimEnd('/')}/${it.name}") } }
    }

    override fun openDocument(id: String, mode: String, signal: CancellationSignal?): ParcelFileDescriptor =
        ParcelFileDescriptor.open(File(id), ParcelFileDescriptor.parseMode(mode))

    override fun createDocument(parent: String, mime: String, name: String): String {
        val f = child(parent, name)
        val made = if (mime == Document.MIME_TYPE_DIR) f.mkdir() else f.createNewFile()
        check(made) { "Couldn't create $name" }
        return "${parent.trimEnd('/')}/$name"
    }

    override fun renameDocument(id: String, name: String): String = moveTo(id, id.substringBeforeLast('/'), name)

    override fun moveDocument(id: String, from: String, to: String): String = moveTo(id, to, id.substringAfterLast('/'))

    /** Never replaces anything: a plain rename would silently overwrite a file. */
    private fun moveTo(id: String, folder: String, name: String): String {
        val source = File(id)
        val target = child(folder, name)
        check(!target.exists() || target.canonicalFile == source.canonicalFile) { "$name already exists" }
        check(source.renameTo(target)) { "Couldn't rename or move to $name" }
        return "${folder.trimEnd('/')}/$name"
    }

    override fun deleteDocument(id: String) {
        check(File(id).deleteRecursively()) { "Couldn't delete $id" }
    }

    private fun child(parent: String, name: String): File {
        require(name.isNotEmpty() && name != "." && name != ".." && '/' !in name) { "Not a valid name: $name" }
        return File(parent, name)
    }
}

/** Direct access to the device's storage, for the built-in picker. */
object StorageFiles {
    const val AUTHORITY = "com.fileorganiser.files"
    private const val ANDROID_AUTHORITY = "com.android.externalstorage.documents"

    /** Internal storage or an SD card. */
    data class Volume(val name: String, val dir: File, val removable: Boolean)

    /** What has to be asked for before Android 11, where "all files access" doesn't exist yet. */
    val OLD_PERMISSIONS = arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE)

    fun allowed(context: Context): Boolean =
        if (Build.VERSION.SDK_INT >= 30) Environment.isExternalStorageManager()
        else OLD_PERMISSIONS.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    fun volumes(context: Context): List<Volume> {
        val manager = context.getSystemService(StorageManager::class.java)
        val dirs = if (Build.VERSION.SDK_INT >= 30) {
            manager.storageVolumes.filter { it.state == Environment.MEDIA_MOUNTED }.mapNotNull { it.directory }
        } else {
            // Old versions only let apps write to an SD card through Android's own picker.
            context.getExternalFilesDirs(null).filterNotNull().map { File(it.path.substringBefore("/Android/data/")) }.filter { it.canWrite() }
        }
        return dirs.distinct().map { dir ->
            val volume = manager.getStorageVolume(dir)
            val primary = volume?.isPrimary ?: (dir == Environment.getExternalStorageDirectory())
            Volume(if (primary) "Internal storage" else volume?.getDescription(context) ?: dir.name, dir, !primary)
        }
    }

    /** What's in [dir], or null when it can't be opened. */
    fun list(dir: File): List<File>? {
        val files = dir.listFiles() ?: return null
        // Android closes these two to every app, so they'd only get in the way.
        return if (dir.name == "Android") files.filter { it.name != "data" && it.name != "obb" } else files.toList()
    }

    fun treeUri(dir: File): Uri = DocumentsContract.buildTreeDocumentUri(AUTHORITY, dir.invariantSeparatorsPath)

    /** The file behind a document from this app or from Android's own storage; null for anything else. */
    fun file(authority: String?, documentId: String): File? = when (authority) {
        AUTHORITY -> File(documentId)
        ANDROID_AUTHORITY -> {
            val volume = documentId.substringBefore(':')
            val path = documentId.substringAfter(':', "")
            when (volume) {
                "primary" -> File(Environment.getExternalStorageDirectory(), path)
                else -> if (Regex("[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}").matches(volume)) File("/storage/$volume", path) else null
            }
        }
        else -> null
    }

    fun treeFile(tree: Uri): File? = file(tree.authority, DocumentsContract.getTreeDocumentId(tree))
}
