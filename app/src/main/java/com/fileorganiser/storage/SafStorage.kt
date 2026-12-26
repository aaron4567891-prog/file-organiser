package com.fileorganiser.storage

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import com.fileorganiser.core.ArchiveFinder
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.core.CueParser
import com.fileorganiser.core.FileResolver
import com.fileorganiser.core.Game
import com.fileorganiser.core.GameScanner
import com.fileorganiser.core.GdiParser
import com.fileorganiser.core.PbpFile
import com.fileorganiser.core.Playlists
import com.fileorganiser.core.ScannedFile
import com.fileorganiser.core.SourceFile
import java.io.File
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
    /** Playlists whose every entry points at a file that is gone. */
    val brokenPlaylists: List<SafFile>,
    val archives: List<ArchiveSet<SafDoc>> = emptyList(),
) {
    /**
     * Playlists that only list files in [gone], including one made for [game] after this scan.
     * Reads each playlist again, since it may have changed.
     */
    fun playlistsFor(context: Context, game: Game<SafDoc>, gone: Set<String>): List<Pair<String, Uri>> {
        val known = filesByDir.values.flatten().filter { it.extension == "m3u" }
            .map { Triple(it.dir, it.name, it.handle.uri) }
        val own = dirUri(game.commonDir)?.let { SafStorage.findChild(context, it, game.playlistName) }
            ?.let { Triple(game.commonDir, game.playlistName, it) }
        return (known + listOfNotNull(own))
            .distinctBy { DocumentsContract.getDocumentId(it.third) }
            .filter { (dir, _, uri) ->
                val text = SafStorage.readText(context.contentResolver, uri) ?: return@filter false
                val entries = Playlists.entries(text)
                entries.isNotEmpty() && entries.all { e ->
                    val (d, name) = Playlists.resolve(dir, e, SafStorage.MAX_DEPTH) ?: return@filter false
                    findFile(d, name)?.handle?.documentId in gone
                }
            }
            .map { it.second to it.third }
    }

    /** Ids of the games and the archives that [picked] belong to; tracks lead to the game whose cue lists them. */
    fun containing(context: Context, picked: Set<File>): Pair<Set<String>, Set<String>> {
        fun SafFile.isPicked() = StorageFiles.file(handle.uri.authority, handle.documentId) in picked
        val chosen = filesByDir.values.flatten().filter { it.isPicked() }.map { it.handle.documentId }.toSet()
        val dirs = filesByDir.filterValues { files -> files.any { it.handle.documentId in chosen } }.keys
        val direct = games.filter { g -> (g.discs.map { it.file } + g.duplicates).any { it.handle.documentId in chosen } }
        val viaCue = (games - direct.toSet()).filter { g ->
            g.discs.any { it.file.extension == "cue" && dirs.any { d -> d.take(it.file.dir.size) == it.file.dir } } &&
                runCatching { sourceFiles(context, g) }.getOrDefault(emptyList()).any { it.handle.documentId in chosen }
        }
        return (direct + viaCue).map { it.id }.toSet() to
            archives.filter { a -> a.problem == null && a.volumes.any { it.handle.documentId in chosen } }.map { it.id }.toSet()
    }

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
        // CloneCD keeps its track list and subchannels next to the .img.
        val cloneCd = discs.filter { it.extension == "img" }
            .flatMap { listOfNotNull(findFile(it.dir, "${it.baseName}.ccd"), findFile(it.dir, "${it.baseName}.sub")) }
        return (discs + own + cloneCd).distinctBy { it.handle }.filter { it.handle !in shared }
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

    const val MAX_DEPTH = 6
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
            (resolver.query(childrenUri, projection, null, null, null) ?: error("Can't open ${path.joinToString("/").ifEmpty { "the folder. It may be gone, or the app lost access to it" }}")).use { c ->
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

        val games = GameScanner.scan(files, pbpDiscs = { PbpFile.countDiscs(SafSourceFile(resolver, it)) }) { sheet ->
            if (sheet.extension == "gdi") readCueText(resolver, sheet)?.let(GdiParser::trackFiles)
            else readCue(resolver, sheet)?.referencedFiles
        }
        val present = files.map { it.dir to it.name.lowercase() }.toSet()
        val broken = files.filter { it.extension == "m3u" && it.size <= MAX_CUE_BYTES }.filter { m3u ->
            val text = readText(resolver, m3u.handle.uri) ?: return@filter false
            Playlists.isBroken(m3u.dir, text, MAX_DEPTH) { dir, name -> (dir to name.lowercase()) in present }
        }
        return Library(treeUri, games, files.groupBy { it.dir }, dirDocs, broken, ArchiveFinder.find(files))
    }

    fun readCueText(resolver: ContentResolver, cue: SafFile): String? =
        if (cue.size > MAX_CUE_BYTES) null else readText(resolver, cue.handle.uri)

    fun readText(resolver: ContentResolver, uri: Uri): String? = try {
        resolver.openInputStream(uri)?.use { it.readBytes().toString(Charsets.UTF_8) }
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

    fun createFolder(context: Context, dirUri: Uri, name: String): Uri =
        DocumentsContract.createDocument(context.contentResolver, dirUri, Document.MIME_TYPE_DIR, name)
            ?: error("Couldn't create the folder $name")

    /** False when the storage can't move things; nothing has changed then. */
    fun move(context: Context, uri: Uri, from: Uri, to: Uri): Boolean = try {
        DocumentsContract.moveDocument(context.contentResolver, uri, from, to) != null
    } catch (_: Exception) {
        false
    }

    fun delete(context: Context, uri: Uri): Boolean = try {
        DocumentsContract.deleteDocument(context.contentResolver, uri)
    } catch (_: Exception) {
        false
    }

    /** Size of a document, or -1 when it can't be opened. */
    fun sizeOf(context: Context, uri: Uri): Long = try {
        context.contentResolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: -1
    } catch (_: Exception) {
        -1
    }

    /** A file this app has just written. */
    fun source(context: Context, uri: Uri, name: String): SourceFile =
        SafSourceFile(context.contentResolver, ScannedFile(emptyList(), name, sizeOf(context, uri), SafDoc(uri, "")))

    fun rename(context: Context, uri: Uri, newName: String): Uri =
        DocumentsContract.renameDocument(context.contentResolver, uri, newName)
            ?: error("Couldn't rename to $newName")

    /** Root document of a tree URI picked with ACTION_OPEN_DOCUMENT_TREE. */
    fun treeRoot(treeUri: Uri): Uri =
        DocumentsContract.buildDocumentUriUsingTree(treeUri, DocumentsContract.getTreeDocumentId(treeUri))

    /** A user-readable name for a tree, e.g. "primary:Games/PSX" -> "Games/PSX". */
    fun displayPath(treeUri: Uri): String {
        val id = DocumentsContract.getTreeDocumentId(treeUri)
        if (treeUri.authority == StorageFiles.AUTHORITY) {
            val internal = Environment.getExternalStorageDirectory().path
            return if (id == internal || id.startsWith("$internal/")) "Internal storage" + id.removePrefix(internal) else id.removePrefix("/storage/")
        }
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
