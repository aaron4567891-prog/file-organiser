package com.fileorganiser.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.fileorganiser.core.CueParser
import com.fileorganiser.core.FileResolver
import com.fileorganiser.core.Game
import com.fileorganiser.core.GameScanner
import com.fileorganiser.core.ScannedFile
import com.fileorganiser.core.SourceFile
import java.io.FileOutputStream
import java.io.InputStream
import java.nio.channels.SeekableByteChannel

/** A document inside a tree the user granted access to. */
data class SafDoc(val uri: Uri, val documentId: String)

typealias SafFile = ScannedFile<SafDoc>

/** Everything found in one scan of the games folder. */
class Library(
    val treeUri: Uri,
    val games: List<Game<SafDoc>>,
    private val filesByDir: Map<List<String>, List<SafFile>>,
    private val dirDocs: Map<List<String>, Uri>,
) {
    fun dirUri(path: List<String>): Uri? = dirDocs[path]

    fun findFile(dir: List<String>, name: String): SafFile? =
        filesByDir[dir]?.firstOrNull { it.name.equals(name, ignoreCase = true) }

    /**
     * Every file that makes up [game]: its disc files plus the tracks its cues reference.
     * Tracks that a cue outside this game also uses are left out, since that cue still needs them.
     */
    fun sourceFiles(context: Context, game: Game<SafDoc>): List<SafFile> {
        val discs = game.discs.map { it.file }
        fun tracks(cue: SafFile): List<SafFile> {
            val text = SafStorage.readCueText(context.contentResolver, cue) ?: error("Can't read ${cue.name}")
            return CueParser.parse(text).referencedFiles.mapNotNull { locate(cue.dir, it) }
        }
        val own = discs.filter { it.extension == "cue" }.flatMap { tracks(it) }
        val shared = filesByDir.values.flatten()
            .filter { f -> f.extension == "cue" && discs.none { it.handle == f.handle } }
            .flatMap { f -> runCatching { tracks(f) }.getOrDefault(emptyList()) }
            .map { it.handle }.toSet()
        return (discs + own).distinctBy { it.handle }.filter { it.handle !in shared }
    }

    /** Resolves names inside a cue sheet ("track.bin", "sub/track.bin", "../x.bin"). */
    fun resolverFor(context: Context, cueDir: List<String>): FileResolver = FileResolver { name ->
        locate(cueDir, name)?.let { SafSourceFile(context.contentResolver, it) }
    }

    private fun locate(cueDir: List<String>, name: String): SafFile? {
        val parts = name.split('/', '\\').filter { it.isNotEmpty() && it != "." }
        val dir = cueDir.toMutableList()
        for (p in parts.dropLast(1)) if (p == "..") dir.removeLastOrNull() else dir += p
        val fileName = parts.lastOrNull() ?: return null
        return findFile(dir, fileName)
    }
}

class SafSourceFile(private val resolver: ContentResolver, private val file: SafFile) : SourceFile {
    override val name: String get() = file.name
    override val length: Long get() = file.size
    override fun openStream(): InputStream =
        resolver.openInputStream(file.handle.uri) ?: error("Can't open ${file.name}")

    override fun openChannel(): SeekableByteChannel {
        val pfd = resolver.openFileDescriptor(file.handle.uri, "r") ?: error("Can't open ${file.name}")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).channel
    }
}

object SafStorage {

    private const val MAX_DEPTH = 6
    private const val MAX_CUE_BYTES = 256 * 1024

    fun scan(context: Context, treeUri: Uri): Library {
        val resolver = context.contentResolver
        val files = mutableListOf<SafFile>()
        val dirDocs = mutableMapOf<List<String>, Uri>()
        val rootId = DocumentsContract.getTreeDocumentId(treeUri)
        dirDocs[emptyList()] = DocumentsContract.buildDocumentUriUsingTree(treeUri, rootId)

        fun walk(dirId: String, path: List<String>, depth: Int) {
            val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
            val projection = arrayOf(
                Document.COLUMN_DOCUMENT_ID,
                Document.COLUMN_DISPLAY_NAME,
                Document.COLUMN_MIME_TYPE,
                Document.COLUMN_SIZE,
            )
            val subdirs = mutableListOf<Pair<String, String>>()
            resolver.query(childrenUri, projection, null, null, null)?.use { c ->
                while (c.moveToNext()) {
                    val id = c.getString(0) ?: continue
                    val name = c.getString(1) ?: continue
                    val mime = c.getString(2)
                    if (mime == Document.MIME_TYPE_DIR) {
                        if (!name.startsWith(".")) subdirs += id to name
                    } else {
                        val size = if (c.isNull(3)) 0L else c.getLong(3)
                        val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                        files += ScannedFile(path, name, size, SafDoc(uri, id))
                    }
                }
            }
            if (depth < MAX_DEPTH) {
                for ((id, name) in subdirs) {
                    val sub = path + name
                    dirDocs[sub] = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
                    walk(id, sub, depth + 1)
                }
            }
        }
        walk(rootId, emptyList(), 0)

        val games = GameScanner.scan(files) { cue -> readCue(resolver, cue)?.referencedFiles }
        return Library(treeUri, games, files.groupBy { it.dir }, dirDocs)
    }

    fun readCueText(resolver: ContentResolver, cue: SafFile): String? = try {
        if (cue.size > MAX_CUE_BYTES) null
        else resolver.openInputStream(cue.handle.uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
    } catch (e: Exception) {
        null
    }

    private fun readCue(resolver: ContentResolver, cue: SafFile) = try {
        readCueText(resolver, cue)?.let { CueParser.parse(it) }
    } catch (e: Exception) {
        null
    }

    /** Finds a child document by name (case-insensitive) in a folder. */
    fun findChild(context: Context, dirUri: Uri, name: String): Uri? {
        val treeUri = dirUri
        val dirId = DocumentsContract.getDocumentId(dirUri)
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, dirId)
        context.contentResolver.query(
            childrenUri,
            arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_DISPLAY_NAME),
            null, null, null,
        )?.use { c ->
            while (c.moveToNext()) {
                if (c.getString(1).equals(name, ignoreCase = true)) {
                    return DocumentsContract.buildDocumentUriUsingTree(treeUri, c.getString(0))
                }
            }
        }
        return null
    }

    fun createFile(context: Context, dirUri: Uri, name: String): Uri =
        DocumentsContract.createDocument(context.contentResolver, dirUri, "application/octet-stream", name)
            ?: error("Couldn't create $name")

    fun delete(context: Context, uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } catch (_: Exception) {
        false
    }

    fun openReadChannel(context: Context, uri: Uri): SeekableByteChannel {
        val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: error("Can't open the new file")
        return ParcelFileDescriptor.AutoCloseInputStream(pfd).channel
    }

    fun rename(context: Context, uri: Uri, newName: String): Uri =
        DocumentsContract.renameDocument(context.contentResolver, uri, newName)
            ?: error("Couldn't rename to $newName")

    /** Root document of a tree URI picked with ACTION_OPEN_DOCUMENT_TREE. */
    fun treeRoot(treeUri: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))

    /** A user-readable name for a tree, e.g. "primary:Games/PSX" -> "Games/PSX". */
    fun displayPath(treeUri: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(treeUri)
        val volume = id.substringBefore(':')
        val path = id.substringAfter(':', "")
        val prefix = if (volume == "primary") "Internal storage" else volume
        return if (path.isEmpty()) prefix else "$prefix/$path"
    }

    /** Opens a document for random-access writing. Caller closes the returned channel. */
    fun openWriteChannel(context: Context, uri: Uri): SeekableByteChannel {
        val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
            ?: error("Can't open output file for writing")
        val stream = FileOutputStream(pfd.fileDescriptor)
        val channel = stream.channel
        return object : SeekableByteChannel by channel {
            override fun close() {
                try {
                    channel.force(false)
                } catch (_: Exception) {
                }
                channel.close()
                stream.close()
                pfd.close()
            }
        }
    }

    fun writeText(context: Context, uri: Uri, text: String) {
        context.contentResolver.openOutputStream(uri, "wt")?.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            ?: error("Can't write file")
    }
}
