package com.fileorganiser.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.edit
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.core.Game
import com.fileorganiser.core.Target
import com.fileorganiser.storage.Library
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafFile
import com.fileorganiser.storage.SafStorage
import com.fileorganiser.work.ConversionManager
import com.fileorganiser.work.ConversionOptions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChangedBy
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class Settings(
    val compressionLevel: Int = 6,
    val overwrite: Boolean = false,
    val showSingleDisc: Boolean = false,
    val outputTree: Uri? = null,
    val deleteOriginals: Boolean = false,
    val deleteArchives: Boolean = false,
)

data class UiState(
    val folder: Uri? = null,
    val scanning: Boolean = false,
    val scanError: String? = null,
    val library: Library? = null,
    val selected: Set<String> = emptySet(),
    val selectedArchives: Set<String> = emptySet(),
    val settings: Settings = Settings(),
    val message: String? = null,
) {
    val games: List<Game<SafDoc>>
        get() = library?.games.orEmpty().filter { settings.showSingleDisc || it.isMultiDisc }

    val chosenArchives: List<ArchiveSet<SafDoc>>
        get() = library?.archives.orEmpty().filter { it.id in selectedArchives && it.problem == null }

    val selectedGames: List<Game<SafDoc>> get() = games.filter { it.id in selected }
}

class MainViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()
    val conversion = ConversionManager.state

    init {
        val folder = prefs.getString(KEY_FOLDER, null)?.let(Uri::parse)?.takeIf { hasPermission(it) }
        val output = prefs.getString(KEY_OUTPUT, null)?.let(Uri::parse)?.takeIf { hasPermission(it) }
        _ui.update {
            it.copy(
                folder = folder,
                settings = Settings(
                    compressionLevel = prefs.getInt(KEY_LEVEL, 6),
                    overwrite = prefs.getBoolean(KEY_OVERWRITE, false),
                    showSingleDisc = prefs.getBoolean(KEY_SINGLE, false),
                    outputTree = output,
                    deleteOriginals = prefs.getBoolean(KEY_DELETE, false),
                    deleteArchives = prefs.getBoolean(KEY_DELETE_ARCHIVES, false),
                ),
            )
        }
        if (folder != null) rescan()

        // Refresh flags (PBP already present) after each finished task batch.
        viewModelScope.launch {
            ConversionManager.state
                .distinctUntilChangedBy { it.running }
                .drop(1)
                .collect { if (!it.running) rescan(keepSelection = false) }
        }
    }

    private fun hasPermission(uri: Uri): Boolean =
        getApplication<Application>().contentResolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }

    private fun persist(uri: Uri) {
        getApplication<Application>().contentResolver.takePersistableUriPermission(
            uri, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
    }

    fun onFolderPicked(uri: Uri) {
        persist(uri)
        prefs.edit { putString(KEY_FOLDER, uri.toString()) }
        _ui.update { it.copy(folder = uri, library = null, selected = emptySet(), selectedArchives = emptySet()) }
        rescan()
    }

    fun onOutputPicked(uri: Uri?) {
        if (uri != null) persist(uri)
        prefs.edit { putString(KEY_OUTPUT, uri?.toString()) }
        updateSettings { it.copy(outputTree = uri) }
    }

    fun rescan(keepSelection: Boolean = true) {
        val folder = _ui.value.folder ?: return
        if (_ui.value.scanning) return
        _ui.update { it.copy(scanning = true, scanError = null) }
        viewModelScope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { SafStorage.scan(getApplication(), folder) }
            }
            _ui.update { s ->
                result.fold(
                    onSuccess = { lib ->
                        val ids = lib.games.map { it.id }.toSet()
                        val selected = if (keepSelection) s.selected.intersect(ids) else emptySet()
                        val archives = if (keepSelection) s.selectedArchives.intersect(lib.archives.map { it.id }.toSet()) else emptySet()
                        s.copy(scanning = false, library = lib, selected = selected, selectedArchives = archives)
                    },
                    onFailure = { e -> s.copy(scanning = false, scanError = e.message ?: "Scan failed") },
                )
            }
        }
    }

    fun toggle(game: Game<SafDoc>) = _ui.update {
        it.copy(selected = if (game.id in it.selected) it.selected - game.id else it.selected + game.id)
    }

    /** Selects or deselects [games], leaving games hidden by a search as they are. */
    fun select(games: List<Game<SafDoc>>, on: Boolean) = _ui.update { s ->
        val ids = games.map { it.id }.toSet()
        s.copy(selected = if (on) s.selected + ids else s.selected - ids)
    }

    fun selectArchives(ids: Set<String>, on: Boolean) = _ui.update {
        it.copy(selectedArchives = if (on) it.selectedArchives + ids else it.selectedArchives - ids)
    }

    fun extract() {
        val s = _ui.value
        val library = s.library ?: return
        val options = ConversionOptions(0, overwrite = false, outputTree = null, deleteOriginals = s.settings.deleteArchives)
        ConversionManager.extract(getApplication(), s.chosenArchives, library, options)
        showMessage("Queued ${s.chosenArchives.size} archive${if (s.chosenArchives.size == 1) "" else "s"}")
    }

    fun clearSelection() = _ui.update { it.copy(selected = emptySet()) }

    fun updateSettings(change: (Settings) -> Settings) {
        _ui.update { it.copy(settings = change(it.settings)) }
        val s = _ui.value.settings
        prefs.edit {
            putInt(KEY_LEVEL, s.compressionLevel)
            putBoolean(KEY_OVERWRITE, s.overwrite)
            putBoolean(KEY_SINGLE, s.showSingleDisc)
            putBoolean(KEY_DELETE, s.deleteOriginals)
            putBoolean(KEY_DELETE_ARCHIVES, s.deleteArchives)
        }
    }

    fun start(kind: Target) {
        val s = _ui.value
        val library = s.library ?: return
        val chosen = s.selectedGames
        val eligible = chosen.filter { it.blockerFor(kind) == null }
        val skipped = chosen.size - eligible.size
        if (eligible.isEmpty()) {
            showMessage("Nothing selected can become ${kind.label}")
            return
        }
        val options = ConversionOptions(s.settings.compressionLevel, s.settings.overwrite, s.settings.outputTree, s.settings.deleteOriginals)
        ConversionManager.enqueue(getApplication(), kind, eligible, library, options)
        val what = if (kind == Target.M3U) "playlist" else "conversion"
        showMessage(
            "Queued ${eligible.size} $what${if (eligible.size > 1) "s" else ""}" +
                if (skipped > 0) " ($skipped skipped: can't be converted)" else ""
        )
    }

    /** Deletes the playlists the user was shown, after scanning again to make sure they're still broken. */
    fun removeBrokenPlaylists(shown: List<SafFile>) {
        val folder = _ui.value.folder ?: return
        if (_ui.value.scanning || conversion.value.running) {
            showMessage("Wait until the current work is finished")
            return
        }
        _ui.update { it.copy(scanning = true) }
        viewModelScope.launch {
            val removed = withContext(Dispatchers.IO) {
                runCatching {
                    val approved = shown.map { it.handle.documentId }.toSet()
                    SafStorage.scan(getApplication(), folder).brokenPlaylists
                        .filter { it.handle.documentId in approved }
                        .count { SafStorage.delete(getApplication(), it.handle.uri) }
                }
            }
            _ui.update { it.copy(scanning = false) }
            removed.fold(
                onSuccess = { showMessage("Removed $it of ${shown.size} playlist${if (shown.size == 1) "" else "s"}") },
                onFailure = { showMessage("Nothing removed: ${it.message}") },
            )
            rescan()
        }
    }

    fun cancel() = ConversionManager.cancelAll()
    fun clearResults() = ConversionManager.clearResults()

    fun showMessage(text: String) = _ui.update { it.copy(message = text) }
    fun messageShown() = _ui.update { it.copy(message = null) }

    private companion object {
        const val KEY_FOLDER = "folder"
        const val KEY_OUTPUT = "output"
        const val KEY_LEVEL = "level"
        const val KEY_OVERWRITE = "overwrite"
        const val KEY_SINGLE = "single"
        const val KEY_DELETE = "delete_originals"
        const val KEY_DELETE_ARCHIVES = "delete_archives"
    }
}
