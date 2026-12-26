package com.fileorganiser.ui

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Badge
import androidx.compose.material3.BadgedBox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fileorganiser.R
import com.fileorganiser.core.Game
import com.fileorganiser.core.Target
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafFile
import com.fileorganiser.storage.StorageFiles
import com.fileorganiser.work.ConversionState

/** The sections in the app's menu. */
internal enum class Section(val label: String, @DrawableRes val icon: Int) {
    GAMES("Games", R.drawable.ic_disc),
    EXTRACT("Archives", R.drawable.ic_archive),
    TIDY("Tidy up", R.drawable.ic_tidy),
    ACTIVITY("Activity", R.drawable.ic_activity),
    SETTINGS("Settings", R.drawable.ic_settings),
}

/** Everything the screens can ask for. */
internal class AppActions(
    val pickFolder: () -> Unit = {},
    val pickOutput: () -> Unit = {},
    val clearOutput: () -> Unit = {},
    val rescan: () -> Unit = {},
    val toggle: (Game<SafDoc>) -> Unit = {},
    val select: (List<Game<SafDoc>>, Boolean) -> Unit = { _, _ -> },
    val clearSelection: () -> Unit = {},
    val changeSettings: ((Settings) -> Settings) -> Unit = {},
    val makePlaylists: () -> Unit = {},
    val convert: () -> Unit = {},
    val selectArchives: (Set<String>, Boolean) -> Unit = { _, _ -> },
    val extract: () -> Unit = {},
    val pickToZip: () -> Unit = {},
    val removePlaylists: () -> Unit = {},
    val cancel: () -> Unit = {},
    val clearResults: () -> Unit = {},
)

@Composable
fun MainScreen(vm: MainViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val conversion by vm.conversion.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    var section by rememberSaveable { mutableStateOf(Section.GAMES) }
    var choosing by rememberSaveable { mutableStateOf(false) }
    var confirmDelete by rememberSaveable { mutableStateOf<Target?>(null) }
    var extracting by rememberSaveable { mutableStateOf(false) }
    var picking by rememberSaveable { mutableStateOf<PickFor?>(null) }
    var confirmPlaylists by remember { mutableStateOf<List<SafFile>>(emptyList()) }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let(vm::onFolderPicked)
    }
    val pickOutput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let(vm::onOutputPicked)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun launch(work: () -> Unit) {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        work()
        section = Section.ACTIVITY
    }
    fun start(kind: Target) = launch { vm.start(kind) }

    LaunchedEffect(ui.reveal) {
        ui.reveal?.let {
            section = if (it == Reveal.ARCHIVES) Section.EXTRACT else Section.GAMES
            vm.revealed()
        }
    }
    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.messageShown()
        }
    }

    AppFrame(
        section, { section = it }, ui, conversion, snackbar,
        AppActions(
            pickFolder = { picking = PickFor.GAMES },
            pickOutput = { picking = PickFor.OUTPUT },
            clearOutput = { vm.onOutputPicked(null) },
            rescan = { vm.rescan() },
            toggle = vm::toggle,
            select = vm::select,
            clearSelection = vm::clearSelection,
            changeSettings = vm::updateSettings,
            makePlaylists = { start(Target.M3U) },
            convert = { choosing = true },
            selectArchives = vm::selectArchives,
            extract = { extracting = true },
            pickToZip = { picking = PickFor.ZIP },
            removePlaylists = { confirmPlaylists = ui.library?.brokenPlaylists.orEmpty() },
            cancel = vm::cancel,
            clearResults = vm::clearResults,
        ),
    )

    picking?.let { purpose ->
        val current = if (purpose == PickFor.OUTPUT) ui.settings.outputTree ?: ui.folder else ui.folder
        FilePicker(
            purpose, remember(purpose) { current?.let(StorageFiles::treeFile) },
            onPick = { dir, files ->
                picking = null
                when (purpose) {
                    PickFor.GAMES -> vm.onPicked(dir, files)
                    PickFor.OUTPUT -> vm.onOutputPicked(StorageFiles.treeUri(dir))
                    PickFor.ZIP -> vm.prepareZip(dir, files)
                }
            },
            onUseAndroidPicker = if (purpose == PickFor.ZIP) null else ({
                picking = null
                // A few devices have no picker of their own.
                runCatching { (if (purpose == PickFor.GAMES) pickFolder else pickOutput).launch(null) }
                    .onFailure { vm.showMessage("This device has no picker of its own") }
            }),
            onClose = { picking = null },
        )
    }

    if (choosing) FormatDialog(
        ui.selectedGames, ui.settings.deleteOriginals,
        onDeleteChange = { v -> vm.updateSettings { it.copy(deleteOriginals = v) } },
        onPick = { choosing = false; if (ui.settings.deleteOriginals) confirmDelete = it else start(it) },
        onDismiss = { choosing = false },
    )
    confirmDelete?.let { target ->
        val count = ui.selectedGames.count { it.blockerFor(target) == null }
        ConfirmDialog(
            "Delete originals after converting?", "Convert and delete",
            onConfirm = { confirmDelete = null; start(target) }, onDismiss = { confirmDelete = null },
        ) {
            Text(
                "The original disc files of ${plural(count, "game")} will be permanently deleted, each one only after its " +
                    "${target.label} files have been checked and match. Playlists that only list deleted files are " +
                    "deleted too. This can't be undone."
            )
        }
    }
    ui.zipChoice?.let { choice ->
        ZipDialog(
            choice, ui.settings.deleteZipped,
            onDeleteChange = { v -> vm.updateSettings { it.copy(deleteZipped = v) } },
            onConfirm = { jobs -> launch { vm.zip(jobs) } }, onDismiss = vm::cancelZip,
        )
    }
    if (extracting) ExtractDialog(
        ui.chosenArchives, ui.settings.deleteArchives,
        onDeleteChange = { v -> vm.updateSettings { it.copy(deleteArchives = v) } },
        onConfirm = { extracting = false; launch { vm.extract() } }, onDismiss = { extracting = false },
    )
    if (confirmPlaylists.isNotEmpty()) ConfirmDialog(
        "Delete ${plural(confirmPlaylists.size, "playlist")}?", "Delete",
        onConfirm = { vm.removeBrokenPlaylists(confirmPlaylists); confirmPlaylists = emptyList() },
        onDismiss = { confirmPlaylists = emptyList() },
    ) {
        Text("Every disc in them is gone. This can't be undone.")
        Spacer(Modifier.height(8.dp))
        confirmPlaylists.forEach { Text("• " + (it.dir + it.name).joinToString("/"), style = MaterialTheme.typography.bodySmall) }
    }
}

/** The menu (at the side when there's room, else along the bottom) around the current section. */
@Composable
internal fun AppFrame(
    section: Section, onSection: (Section) -> Unit, ui: UiState, conversion: ConversionState,
    snackbar: SnackbarHostState, actions: AppActions,
) {
    BackHandler(enabled = section != Section.GAMES) { onSection(Section.GAMES) }
    val saved = rememberSaveableStateHolder()
    val library = ui.library
    val untidy = library?.let { l -> l.brokenPlaylists.size + l.games.count { it.duplicates.isNotEmpty() } } ?: 0

    @Composable
    fun MenuIcon(s: Section) = BadgedBox(badge = {
        if (s == Section.ACTIVITY && conversion.running) Badge { Text("${conversion.queued + 1}") }
        if (s == Section.TIDY && untidy > 0) Badge { Text("$untidy") }
    }) { Icon(painterResource(s.icon), contentDescription = null) }

    @Composable
    fun Content(modifier: Modifier) = Box(modifier) {
        saved.SaveableStateProvider(section) {
            when (section) {
                Section.GAMES -> GamesScreen(ui, actions)
                Section.EXTRACT -> ExtractScreen(ui, actions)
                Section.TIDY -> TidyScreen(ui, conversion.running, actions)
                Section.ACTIVITY -> ActivityScreen(conversion, actions)
                Section.SETTINGS -> SettingsScreen(ui.folder, ui.settings, actions)
            }
        }
    }

    Surface(color = MaterialTheme.colorScheme.background) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val wide = maxWidth >= 600.dp
            Row {
                if (wide) NavigationRail(containerColor = MaterialTheme.colorScheme.surfaceContainer) {
                    Column(
                        Modifier.weight(1f).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(4.dp, androidx.compose.ui.Alignment.CenterVertically),
                    ) {
                        Section.entries.forEach { s ->
                            NavigationRailItem(section == s, { onSection(s) }, { MenuIcon(s) }, label = { Text(s.label) })
                        }
                    }
                }
                val sides = WindowInsetsSides.Top + WindowInsetsSides.Bottom + WindowInsetsSides.End
                Scaffold(
                    modifier = Modifier.weight(1f),
                    snackbarHost = { SnackbarHost(snackbar) },
                    contentWindowInsets = WindowInsets.safeDrawing.only(if (wide) sides else sides + WindowInsetsSides.Start),
                    bottomBar = {
                        if (!wide) NavigationBar {
                            Section.entries.forEach { s ->
                                NavigationBarItem(section == s, { onSection(s) }, { MenuIcon(s) }, label = { Text(s.label) })
                            }
                        }
                    },
                ) { padding -> Content(Modifier.padding(padding).consumeWindowInsets(padding)) }
            }
        }
    }
}

@Composable
internal fun FormatDialog(
    games: List<Game<SafDoc>>, deleteOriginals: Boolean, onDeleteChange: (Boolean) -> Unit,
    onPick: (Target) -> Unit, onDismiss: () -> Unit,
) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Convert ${plural(games.size, "game")} to") },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((target, detail) in listOf(
                Target.PBP to "One file for all discs. PS1 only",
                Target.CHD to "Small files. PS1, PS2, PSP, Saturn and more",
                Target.BIN to "Uncompressed, works almost anywhere",
            )) {
                val count = games.count { it.blockerFor(target) == null }
                val note = when (count) {
                    games.size -> detail
                    0 -> games.mapNotNull { it.blockerFor(target) }.distinct().singleOrNull() ?: "Not possible for these games"
                    else -> "$detail\nOnly $count of ${games.size} can be converted"
                }
                Surface(
                    shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.surfaceContainerHighest,
                    modifier = Modifier.fillMaxWidth().alpha(if (count > 0) 1f else 0.5f).clip(MaterialTheme.shapes.medium)
                        .clickable(enabled = count > 0, role = Role.Button) { onPick(target) },
                ) {
                    Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp)) {
                        Text(target.label, style = MaterialTheme.typography.titleMedium)
                        Text(note, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            SwitchRow("Delete originals", "After the new files are checked", deleteOriginals, onDeleteChange)
        }
    },
    confirmButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

@Composable
private fun ConfirmDialog(title: String, confirm: String, onConfirm: () -> Unit, onDismiss: () -> Unit, content: @Composable () -> Unit) =
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) { content() } },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirm, color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
