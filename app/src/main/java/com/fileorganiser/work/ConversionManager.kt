package com.fileorganiser.work

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import androidx.core.content.ContextCompat
import android.content.Intent
import com.fileorganiser.core.ChdFile
import com.fileorganiser.core.CueParser
import com.fileorganiser.core.DiscLayout
import com.fileorganiser.core.DiscSerial
import com.fileorganiser.core.Game
import com.fileorganiser.core.PbpVerifier
import com.fileorganiser.core.PbpWriter
import com.fileorganiser.storage.Library
import com.fileorganiser.storage.SafDoc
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

enum class TaskKind { PBP, M3U }

data class ConversionOptions(
    val compressionLevel: Int,
    val overwrite: Boolean,
    /** Folder for .pbp files; null = next to the game's discs. */
    val pbpOutputTree: Uri?,
    /** Delete the source discs once the PBP has been read back and matches them. */
    val deleteOriginals: Boolean = false,
)

data class Task(
    val id: Long,
    val kind: TaskKind,
    val game: Game<SafDoc>,
    val library: Library,
    val options: ConversionOptions,
)

data class TaskResult(
    val id: Long,
    val title: String,
    val kind: TaskKind,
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

    private val _state = MutableStateFlow(ConversionState())
    val state: StateFlow<ConversionState> = _state.asStateFlow()

    @Synchronized
    fun enqueue(context: Context, kind: TaskKind, games: List<Game<SafDoc>>, library: Library, options: ConversionOptions) {
        if (games.isEmpty()) return
        val app = context.applicationContext
        games.forEach { queue.addLast(Task(nextId++, kind, it, library, options)) }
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
                    TaskKind.M3U -> writePlaylist(context, task)
                    TaskKind.PBP -> convert(context, task)
                }
            } catch (e: CancellationException) {
                finish(TaskResult(task.id, task.game.title, task.kind, false, "Cancelled"))
                throw e
            } catch (e: Throwable) {
                TaskResult(task.id, task.game.title, task.kind, false, e.message ?: e.javaClass.simpleName)
            }
            finish(result)
        }
    }

    private fun finish(result: TaskResult) = _state.update {
        it.copy(results = (listOf(result) + it.results).take(100), finishedCount = it.finishedCount + 1)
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

    // ---- PBP -------------------------------------------------------------------------

    private suspend fun convert(context: Context, task: Task): TaskResult {
        val game = task.game
        game.pbpBlocker?.let { error(it) }
        val library = task.library
        val outDir = task.options.pbpOutputTree?.let { SafStorage.treeRoot(it) }
            ?: library.dirUri(game.commonDir)
            ?: error("Output folder not found")
        val name = game.pbpName

        val existing = SafStorage.findChild(context, outDir, name)
        if (existing != null && !task.options.overwrite) {
            return TaskResult(task.id, game.title, task.kind, true, "$name already exists (skipped)")
        }

        setStatus("Reading discs…")
        val discs = game.discs.mapIndexed { i, d ->
            val layout = if (d.file.extension == "cue") {
                val text = SafStorage.readCueText(context.contentResolver, d.file)
                    ?: error("Can't read ${d.file.name}")
                DiscLayout.fromCue(CueParser.parse(text), library.resolverFor(context, d.file.dir))
            } else if (d.file.extension == "chd") {
                DiscLayout.fromChd(ChdFile.open(SafSourceFile(context.contentResolver, d.file)))
            } else {
                DiscLayout.fromRawImage(SafSourceFile(context.contentResolver, d.file))
            }
            val serial = DiscSerial.detect(layout)
                ?: DiscSerial.fromFileName(d.file.name)
                ?: "PBPC%05d".format((game.title.hashCode() and 0x7fffffff) % 10000 * 10 + i)
            PbpWriter.Disc(layout, serial)
        }

        val partName = "$name.part"
        SafStorage.findChild(context, outDir, partName)?.let { SafStorage.delete(context, it) }
        val partUri = SafStorage.createFile(context, outDir, partName)
        var completed = false
        try {
            val start = SystemClock.elapsedRealtime()
            _state.update { it.copy(discCount = discs.size) }
            val digests = SafStorage.openWriteChannel(context, partUri).use { channel ->
                PbpWriter(task.options.compressionLevel).write(channel, game.title, discs) { discIndex, done, total ->
                    val elapsed = (SystemClock.elapsedRealtime() - start).coerceAtLeast(1)
                    _state.update {
                        it.copy(
                            discIndex = discIndex,
                            progress = if (total > 0) done.toFloat() / total else 0f,
                            bytesPerSecond = done * 1000 / elapsed,
                            status = "Converting disc ${discIndex + 1} of ${discs.size}",
                        )
                    }
                }
            }
            if (task.options.deleteOriginals) {
                SafStorage.openReadChannel(context, partUri).use { channel ->
                    PbpVerifier.verify(channel, digests) { p ->
                        _state.update { it.copy(status = "Checking the PBP", progress = p, bytesPerSecond = 0) }
                    }
                }
            }
            setStatus("Finishing…")
            if (existing != null) SafStorage.delete(context, existing)
            val finalUri = SafStorage.rename(context, partUri, name)
            completed = true
            val size = context.contentResolver.openFileDescriptor(finalUri, "r")?.use { it.statSize } ?: -1
            val deleted = if (task.options.deleteOriginals) deleteOriginals(context, task) else ""
            val serials = discs.joinToString(", ") { it.serial }
            return TaskResult(
                task.id, game.title, task.kind, true,
                "Created $name · ${discs.size} disc${if (discs.size > 1) "s" else ""} · ${formatBytes(size)} · $serials$deleted",
            )
        } finally {
            if (!completed) withContext(NonCancellable) { SafStorage.delete(context, partUri) }
        }
    }

    /** Only called once the PBP is verified and has its final name. */
    private fun deleteOriginals(context: Context, task: Task): String {
        if (task.game.hasDuplicateDiscs) return "\nOriginals kept: the same disc is listed twice"
        val files = try {
            task.library.sourceFiles(context, task.game)
        } catch (e: Exception) {
            return "\nOriginals kept: ${e.message}"
        }
        val (gone, kept) = files.partition { SafStorage.delete(context, it.handle.uri) }
        return "\nVerified, then deleted ${gone.size} original file${if (gone.size == 1) "" else "s"} (${formatBytes(gone.sumOf { it.size })})" +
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
