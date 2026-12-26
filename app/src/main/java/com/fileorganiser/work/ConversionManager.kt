package com.fileorganiser.work

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.SystemClock
import android.provider.DocumentsContract
import androidx.core.content.ContextCompat
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.core.BinWriter
import com.fileorganiser.core.CcdParser
import com.fileorganiser.core.ChdFile
import com.fileorganiser.core.ChdWriter
import com.fileorganiser.core.CueParser
import com.fileorganiser.core.DiscLayout
import com.fileorganiser.core.DiscSerial
import com.fileorganiser.core.DiscVerifier
import com.fileorganiser.core.Game
import com.fileorganiser.core.IsoImage
import com.fileorganiser.core.PbpFile
import com.fileorganiser.core.PbpWriter
import com.fileorganiser.core.Target
import com.fileorganiser.storage.Library
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafFile
import com.fileorganiser.storage.SafSourceFile
import com.fileorganiser.storage.SafStorage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ConversionOptions(
    val compressionLevel: Int,
    val overwrite: Boolean,
    /** Folder for converted files; null = next to the game's discs. */
    val outputTree: Uri?,
    /** Delete the source discs once the new files have been read back and match them. */
    val deleteOriginals: Boolean = false,
)

data class Task(
    val id: Long,
    /** What to make out of [game], or null when this task extracts [archive] or makes [zip]. */
    val kind: Target?,
    private val gameOrNull: Game<SafDoc>?,
    private val libraryOrNull: Library?,
    val options: ConversionOptions,
    val archive: ArchiveSet<SafDoc>? = null,
    val zip: ZipJob? = null,
) {
    val game: Game<SafDoc> get() = gameOrNull!!
    val library: Library get() = libraryOrNull!!
    val title: String get() = zip?.name ?: archive?.title ?: game.title
    val label: String
        get() = when (kind) {
            null -> if (zip != null) "Making a zip" else "Extracting"
            Target.M3U -> "Writing playlist"
            else -> "Converting to ${kind.label}"
        }
}

data class TaskResult(
    val id: Long,
    val title: String,
    val kind: Target?,
    val success: Boolean,
    val message: String,
)

data class ConversionState(
    val running: Boolean = false,
    val current: Task? = null,
    val queued: Int = 0,
    val discIndex: Int = 0,
    val discCount: Int = 0,
    val status: String = "",
    val progress: Float = 0f,
    val bytesPerSecond: Long = 0,
    val results: List<TaskResult> = emptyList(),
    /** Increments every time a task finishes; the UI rescans when it changes. */
    val finishedCount: Int = 0,
)

/** Runs conversions one at a time, independent of the UI's lifecycle. */
object ConversionManager {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = ArrayDeque<Task>()
    private var worker: Job? = null
    private var nextId = 1L

    /** Files made since the app started; a second game of the same name never replaces them. */
    private val made = mutableSetOf<String>()

    private val _state = MutableStateFlow(ConversionState())
    val state: StateFlow<ConversionState> = _state.asStateFlow()

    @Synchronized
    fun enqueue(context: Context, kind: Target, games: List<Game<SafDoc>>, library: Library, options: ConversionOptions) =
        start(context, games.map { Task(nextId++, kind, it, library, options) })

    /** Extracts [archives]; ConversionOptions.deleteOriginals removes each one that extracted completely. */
    @Synchronized
    fun extract(context: Context, archives: List<ArchiveSet<SafDoc>>, library: Library, options: ConversionOptions) =
        start(context, archives.map { Task(nextId++, null, null, library, options, it) })

    /** Makes zips; [deleteOriginals] removes what's in each one after it has been read back. */
    @Synchronized
    fun zip(context: Context, jobs: List<ZipJob>, deleteOriginals: Boolean) =
        start(context, jobs.map { Task(nextId++, null, null, null, ConversionOptions(6, false, null, deleteOriginals), zip = it) })

    private fun start(context: Context, tasks: List<Task>) {
        if (tasks.isEmpty()) return
        val app = context.applicationContext
        queue.addAll(tasks)
        _state.update { it.copy(running = true, queued = queue.size) }
        ContextCompat.startForegroundService(app, Intent(app, ConversionService::class.java))
        if (worker == null) {
            worker = scope.launch { runQueue(app) }
        }
    }

    @Synchronized
    fun cancelAll() {
        queue.clear()
        worker?.cancel()
        worker = null
        _state.update { it.copy(running = false, current = null, queued = 0, progress = 0f, status = "") }
    }

    fun clearResults() = _state.update { it.copy(results = emptyList()) }

    /** Next task, or null when the queue is drained (which also retires this worker). */
    @Synchronized
    private fun poll(): Task? {
        val t = queue.removeFirstOrNull()
        if (t == null) worker = null
        _state.update {
            it.copy(
                current = t, queued = queue.size, running = t != null, progress = 0f,
                status = "", discIndex = 0, discCount = 0, bytesPerSecond = 0,
            )
        }
        return t
    }

    private suspend fun runQueue(context: Context) {
        while (true) {
            val task = poll() ?: break
            val result = try {
                when (task.kind) {
                    null -> if (task.zip != null) zip(task) else extract(context, task)
                    Target.M3U -> writePlaylist(context, task)
                    else -> convert(context, task)
                }
            } catch (e: CancellationException) {
                finish(TaskResult(task.id, task.title, task.kind, false, "Cancelled"))
                throw e
            } catch (e: Throwable) {
                TaskResult(task.id, task.title, task.kind, false, e.message ?: e.javaClass.simpleName)
            }
            finish(result)
        }
    }

    private fun finish(result: TaskResult) = _state.update {
        it.copy(results = (listOf(result) + it.results).take(100), finishedCount = it.finishedCount + 1)
    }

    // ---- archives --------------------------------------------------------------------

    /** Replaced in tests that run without the native library. */
    internal var extractor: (Context) -> Extractor = { Extractor(it) }

    private suspend fun extract(context: Context, task: Task): TaskResult {
        val set = task.archive!!
        val dir = task.library.dirUri(set.dir) ?: error("Folder not found")
        setStatus("Extracting")
        val start = SystemClock.elapsedRealtime()
        val r = extractor(context).extract(set, dir) { progress, bytes ->
            val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
            _state.update { it.copy(progress = progress, bytesPerSecond = bytes * 1000 / elapsed) }
        }
        if (r.skipped) return TaskResult(task.id, task.title, null, true, "${r.name} already exists (skipped)")
        val deleted = when {
            !task.options.deleteOriginals -> ""
            r.keep != null -> "\nArchive kept: ${r.keep}"
            else -> {
                val (gone, kept) = set.volumes.partition { SafStorage.delete(context, it.handle.uri) }
                if (kept.isEmpty()) "\nDeleted the archive (${formatBytes(gone.sumOf { it.size })})"
                else "\nCouldn't delete: ${kept.joinToString { it.name }}"
            }
        }
        val files = "${r.files} file${if (r.files == 1) "" else "s"}"
        return TaskResult(task.id, task.title, null, true, "Extracted to ${r.name} · $files · ${formatBytes(r.bytes)}$deleted")
    }

    private suspend fun zip(task: Task): TaskResult {
        val job = task.zip!!
        var phase = ""
        var since = 0L
        val r = Zipper.zip(job, task.options.deleteOriginals) { status, progress, bytes ->
            if (status != phase) { phase = status; since = SystemClock.elapsedRealtime(); setStatus(status) }
            val elapsed = (SystemClock.elapsedRealtime() - since).coerceAtLeast(1)
            _state.update { it.copy(progress = progress, bytesPerSecond = bytes * 1000 / elapsed) }
        }
        if (r.skipped) return TaskResult(task.id, task.title, null, true, "${job.name}.zip already exists (skipped)")
        val files = "${r.files} file${if (r.files == 1) "" else "s"}"
        val note = if (r.note.isEmpty()) "" else "\n${r.note}"
        return TaskResult(task.id, task.title, null, true, "Created ${job.name}.zip · $files · ${formatBytes(r.from)} to ${formatBytes(r.size)}$note")
    }

    // ---- M3U -------------------------------------------------------------------------

    private fun writePlaylist(context: Context, task: Task): TaskResult {
        val game = task.game
        val dirUri = task.library.dirUri(game.commonDir) ?: error("Folder not found")
        val name = game.playlistName
        val existing = SafStorage.findChild(context, dirUri, name)
        if (existing != null && !task.options.overwrite) {
            return TaskResult(task.id, game.title, task.kind, true, "$name already exists (skipped)")
        }
        val uri = existing ?: SafStorage.createFile(context, dirUri, name)
        val lines = game.playlistLines()
        SafStorage.writeText(context, uri, lines.joinToString("\n", postfix = "\n"))
        return TaskResult(task.id, game.title, task.kind, true, "Created $name (${lines.size} discs)")
    }

    // ---- conversion ------------------------------------------------------------------

    /** One disc to convert: CD tracks, or the image of a DVD. */
    private class Source(val cd: DiscLayout?, val dvd: IsoImage?, val fileName: String) {
        val layout: DiscLayout get() = cd ?: error("$fileName is a DVD image, which can't become this format")
        val bytes: Long get() = cd?.totalBytes ?: dvd!!.length
    }

    private fun openDiscs(context: Context, library: Library, file: SafFile): List<Source> {
        val source = SafSourceFile(context.contentResolver, file)
        val layouts = when (file.extension) {
            "cue" -> {
                val text = SafStorage.readCueText(context.contentResolver, file) ?: error("Can't read ${file.name}")
                listOf(DiscLayout.fromCue(CueParser.parse(text), library.resolverFor(context, file.dir)))
            }
            "chd" -> {
                val chd = ChdFile.open(source)
                chd.dvd?.let { return listOf(Source(null, it, file.name)) }
                listOf(DiscLayout.fromChd(chd))
            }
            "pbp" -> PbpFile.open(source).discs.map { DiscLayout.fromPbp(it) }
            else -> {
                if (IsoImage.isCooked(source)) return IsoImage.open(source).let { listOf(Source(it.cd, it.dvd, file.name)) }
                val ccd = if (file.extension == "img") library.findFile(file.dir, "${file.baseName}.ccd") else null
                if (ccd == null) listOf(DiscLayout.fromRawImage(source)) else {
                    val text = SafStorage.readCueText(context.contentResolver, ccd) ?: error("Can't read ${ccd.name}")
                    listOf(DiscLayout.fromCue(CcdParser.parse(text, file.name), library.resolverFor(context, file.dir)))
                }
            }
        }
        return layouts.map { Source(it, null, file.name) }
    }

    /** One file being made: written as "name.part", then renamed. */
    private class Output(val name: String, val existing: Uri?) {
        var uri: Uri? = null
    }

    private suspend fun convert(context: Context, task: Task): TaskResult {
        val game = task.game
        game.blockerFor(task.kind!!)?.let { error(it) }
        val outDir = task.options.outputTree?.let { SafStorage.treeRoot(it) }
            ?: task.library.dirUri(game.commonDir)
            ?: error("Output folder not found")

        setStatus("Reading discs…")
        val discs = game.discs.flatMap { openDiscs(context, task.library, it.file) }
        if (discs.size != game.discCount) error("The files changed; rescan and try again")
        val namesPerDisc = if (task.kind == Target.PBP) listOf(listOf(game.pbpName))
        else game.discNames().mapIndexed { i, name ->
            when {
                task.kind == Target.CHD -> listOf("$name.chd")
                discs[i].dvd != null -> listOf("$name.iso")
                else -> listOf("$name.bin", "$name.cue")
            }
        }
        val names = namesPerDisc.flatten()
        if (names.distinctBy { it.lowercase() }.size != names.size) error("Two discs would get the same file name")
        val outputs = names.map { Output(it, SafStorage.findChild(context, outDir, it)) }

        val sources = task.library.sourceFiles(context, game)
        val sourceIds = sources.map { it.handle.documentId }.toSet()
        for (o in outputs) {
            val id = o.existing?.let { DocumentsContract.getDocumentId(it) } ?: continue
            if (!task.options.overwrite) {
                return TaskResult(task.id, game.title, task.kind, true, "${o.name} already exists (skipped)")
            }
            if (id in sourceIds) error("${o.name} is one of the files being converted, so it can't be replaced")
            if (id in made) error("${o.name} was just made from another copy of this game")
        }

        if (task.kind == Target.PBP) {
            if (discs.any { it.dvd != null }) error("This isn't a PlayStation 1 disc, and PBP only works for those")
            if (game.discs.any { it.file.extension !in setOf("cue", "chd", "pbp") && IsoImage.isCooked(SafSourceFile(context.contentResolver, it.file)) }) {
                error("2048-byte ISOs can't become PBP")
            }
            discs.forEach { d -> DiscSerial.ps1Problem(d.layout)?.let { error("${d.fileName} $it") } }
        }
        _state.update { it.copy(discCount = discs.size) }

        val perDisc = outputs.iterator().let { o -> namesPerDisc.map { l -> l.map { o.next() } } }
        var completed = false
        try {
            for (o in outputs) {
                SafStorage.findChild(context, outDir, "${o.name}.part")?.let { SafStorage.delete(context, it) }
                o.uri = SafStorage.createFile(context, outDir, "${o.name}.part")
            }
            val digests = writeAll(context, task, discs, perDisc)
            if (task.options.deleteOriginals) verifyAll(context, task.kind, discs, perDisc, digests)

            setStatus("Finishing…")
            for (o in outputs) {
                o.existing?.let { SafStorage.delete(context, it) }
                o.uri = SafStorage.rename(context, o.uri!!, o.name)
            }
            completed = true
        } finally {
            if (!completed) withContext(NonCancellable) {
                outputs.forEach { o -> o.uri?.let { SafStorage.delete(context, it) } }
            }
        }
        val finalIds = outputs.map { DocumentsContract.getDocumentId(it.uri!!) }
        made += finalIds
        val size = outputs.sumOf { SafStorage.sizeOf(context, it.uri!!).coerceAtLeast(0) }
        val deleted = when {
            !task.options.deleteOriginals -> ""
            // Look the new files up again by name before anything is removed.
            outputs.any { o ->
                val found = SafStorage.findChild(context, outDir, o.name)
                found == null || SafStorage.sizeOf(context, found) <= 0
            } -> "\nOriginals kept: the new files couldn't be found again"
            sources.any { it.handle.documentId in finalIds } -> "\nOriginals kept: a new file replaced one of them"
            else -> deleteOriginals(context, task, sources)
        }
        val what = if (task.kind == Target.PBP) names.single()
        else "${discs.size} ${task.kind!!.label} disc${if (discs.size > 1) "s" else ""}"
        val from = if (task.kind == Target.PBP) " · ${discs.size} disc${if (discs.size > 1) "s" else ""}" else ""
        return TaskResult(task.id, game.title, task.kind, true, "Created $what$from · ${formatBytes(size)}$deleted")
    }

    /** Writes every output's .part file; returns a hash of each source disc. */
    private suspend fun writeAll(context: Context, task: Task, discs: List<Source>, outputs: List<List<Output>>): List<ByteArray> {
        val level = task.options.compressionLevel
        val total = discs.sumOf { it.bytes }
        val start = SystemClock.elapsedRealtime()
        fun report(disc: Int, done: Long) {
            val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
            _state.update {
                it.copy(
                    discIndex = disc,
                    progress = if (total > 0) done.toFloat() / total else 0f,
                    bytesPerSecond = done * 1000 / elapsed,
                    status = "Converting disc ${disc + 1} of ${discs.size}",
                )
            }
        }
        if (task.kind == Target.PBP) {
            val withSerials = discs.mapIndexed { i, d ->
                val serial = DiscSerial.detect(d.layout)
                    ?: DiscSerial.fromFileName(d.fileName)
                    ?: "PBPC%05d".format(((task.game.title.hashCode() and 0x7fffffff) % 10000 * 10L + i) % 100000)
                PbpWriter.Disc(d.layout, serial)
            }
            return SafStorage.openWriteChannel(context, outputs.single().single().uri!!).use { channel ->
                PbpWriter(level).write(channel, task.game.title, withSerials) { disc, done, _ -> report(disc, done) }
            }
        }
        var before = 0L
        return discs.mapIndexed { i, d ->
            val base = before
            before += d.bytes
            if (task.kind == Target.CHD) {
                SafStorage.openWriteChannel(context, outputs[i].single().uri!!).use { channel ->
                    if (d.dvd != null) d.dvd.writeChd(channel, level) { report(i, base + it) }
                    else ChdWriter(level).write(channel, d.layout) { report(i, base + it) }
                }
            } else if (d.dvd != null) {
                SafStorage.openWriteChannel(context, outputs[i].single().uri!!).use { channel ->
                    d.dvd.writeIso(channel) { report(i, base + it) }
                }
            } else {
                val (bin, cue) = outputs[i]
                SafStorage.writeText(context, cue.uri!!, BinWriter.cueSheet(d.layout, bin.name))
                SafStorage.openWriteChannel(context, bin.uri!!).use { channel ->
                    BinWriter.write(channel, d.layout) { report(i, base + it) }
                }
            }
        }
    }

    /** Reads every .part file back and compares it with its source; throws on any difference. */
    private suspend fun verifyAll(
        context: Context, kind: Target?, discs: List<Source>, outputs: List<List<Output>>, digests: List<ByteArray>,
    ) {
        fun source(o: Output) = SafStorage.source(context, o.uri!!, o.name)
        val written = when (kind) {
            Target.PBP -> PbpFile.open(source(outputs.single().single())).discs.map { Source(DiscLayout.fromPbp(it), null, "") }
            Target.CHD -> outputs.map { ChdFile.open(source(it.single())) }
                .map { chd -> chd.dvd.let { Source(if (it == null) DiscLayout.fromChd(chd) else null, it, chd.name) } }
            else -> outputs.map { files ->
                val main = source(files.first())
                if (files.size == 1) Source(null, IsoImage(main.name, main.length, open = main::openStream), main.name) else {
                    val text = SafStorage.readText(context.contentResolver, files[1].uri!!) ?: error("Can't read ${files[1].name}")
                    Source(DiscLayout.fromCue(CueParser.parse(text)) { name -> main.takeIf { name == main.name } }, null, main.name)
                }
            }
        }
        if (written.size != discs.size) error("Verification failed: wrong number of discs; the originals were kept")
        written.forEachIndexed { i, new ->
            val report = { p: Float ->
                _state.update { it.copy(status = "Checking the new files", progress = (i + p) / discs.size, bytesPerSecond = 0) }
            }
            val old = discs[i]
            if (old.dvd == null) DiscVerifier.verify(new.layout, old.layout, digests[i], report)
            else old.dvd.verify(new.dvd ?: error("Verification failed; the originals were kept"), digests[i], report)
        }
    }

    /** Only called once the new files are verified and have their final names. */
    private fun deleteOriginals(context: Context, task: Task, files: List<SafFile>): String {
        val (gone, kept) = files.partition { SafStorage.delete(context, it.handle.uri) }
        val playlists = try {
            task.library.playlistsFor(context, task.game, gone.map { it.handle.documentId }.toSet())
                .filter { SafStorage.delete(context, it.second) }.map { it.first }
        } catch (_: Exception) {
            emptyList() // the scan will offer to remove whatever is left
        }
        return "\nVerified, then deleted ${gone.size} original file${if (gone.size == 1) "" else "s"} (${formatBytes(gone.sumOf { it.size })})" +
            (if (playlists.isEmpty()) "" else " and the playlist ${playlists.joinToString()}") +
            if (kept.isEmpty()) "" else ". Couldn't delete: ${kept.joinToString { it.name }}"
    }

    private fun setStatus(s: String) = _state.update { it.copy(status = s) }

    fun formatBytes(bytes: Long): String = when {
        bytes < 0 -> "?"
        bytes < 1024 * 1024 -> "%.0f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
        else -> "%.2f GB".format(bytes / 1073741824.0)
    }
}
