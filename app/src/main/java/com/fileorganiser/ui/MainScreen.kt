package com.fileorganiser.ui

import android.Manifest
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.fileorganiser.R
import com.fileorganiser.core.DiscFamily
import com.fileorganiser.core.Game
import com.fileorganiser.core.Target
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafFile
import com.fileorganiser.storage.SafStorage
import com.fileorganiser.work.ConversionManager
import com.fileorganiser.work.ConversionState
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MainScreen(vm: MainViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val conversion by vm.conversion.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }

    val pickFolder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let(vm::onFolderPicked)
    }
    val pickOutput = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri: Uri? ->
        uri?.let(vm::onOutputPicked)
    }
    val notificationPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }

    fun start(kind: Target) {
        if (Build.VERSION.SDK_INT >= 33) notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        vm.start(kind)
    }

    var confirmDelete by rememberSaveable { mutableStateOf<Target?>(null) }
    confirmDelete?.let { target ->
        val count = ui.selectedGames.count { it.blockerFor(target) == null }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("Delete originals after converting?") },
            text = {
                Text(
                    "The original disc files of $count game${if (count == 1) "" else "s"} will be permanently deleted, " +
                        "each one only after its ${target.label} files have been checked and match. Playlists that only " +
                        "list deleted files are deleted too. This can't be undone."
                )
            },
            confirmButton = {
                TextButton(onClick = { confirmDelete = null; start(target) }) {
                    Text("Convert and delete", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("Cancel") } },
        )
    }

    var confirmPlaylists by remember { mutableStateOf<List<SafFile>>(emptyList()) }
    if (confirmPlaylists.isNotEmpty()) {
        AlertDialog(
            onDismissRequest = { confirmPlaylists = emptyList() },
            title = { Text("Delete playlists that don't work?") },
            text = {
                Column(Modifier.heightIn(max = 320.dp).verticalScroll(rememberScrollState())) {
                    Text("Every disc these playlists point to is gone:")
                    Spacer(Modifier.height(8.dp))
                    confirmPlaylists.forEach {
                        Text("• " + (it.dir + it.name).joinToString("/"), style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { vm.removeBrokenPlaylists(confirmPlaylists); confirmPlaylists = emptyList() }) {
                    Text("Delete ${confirmPlaylists.size}", color = MaterialTheme.colorScheme.error)
                }
            },
            dismissButton = { TextButton(onClick = { confirmPlaylists = emptyList() }) { Text("Cancel") } },
        )
    }

    LaunchedEffect(ui.message) {
        ui.message?.let {
            snackbar.showSnackbar(it)
            vm.messageShown()
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text("File Organiser", fontWeight = FontWeight.SemiBold) },
                actions = {
                    if (ui.folder != null) {
                        IconButton(onClick = { vm.rescan() }, enabled = !ui.scanning) {
                            Icon(painterResource(R.drawable.ic_refresh), contentDescription = "Rescan")
                        }
                    }
                },
            )
        },
        snackbarHost = { SnackbarHost(snackbar) },
        bottomBar = {
            if (ui.library != null) ActionBar(
                ui,
                onM3u = { start(Target.M3U) },
                onConvert = { if (ui.settings.deleteOriginals) confirmDelete = it else start(it) },
            )
        },
    ) { padding ->
        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(
                start = 16.dp, end = 16.dp,
                top = padding.calculateTopPadding() + 4.dp,
                bottom = padding.calculateBottomPadding() + 16.dp,
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item { FolderCard(ui, onPick = { pickFolder.launch(null) }) }

            if (conversion.running || conversion.results.isNotEmpty()) {
                item { ProgressCard(conversion, onCancel = vm::cancel, onClear = vm::clearResults) }
            }

            if (ui.folder != null) {
                item {
                    OptionsCard(
                        settings = ui.settings,
                        onChange = vm::updateSettings,
                        onPickOutput = { pickOutput.launch(null) },
                        onClearOutput = { vm.onOutputPicked(null) },
                    )
                }
            }

            when {
                ui.scanning && ui.library == null -> item {
                    Box(Modifier.fillMaxWidth().padding(32.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                }
                ui.scanError != null -> item {
                    Text("Scan failed: ${ui.scanError}", color = MaterialTheme.colorScheme.error)
                }
                ui.library != null -> {
                    val broken = ui.library?.brokenPlaylists.orEmpty()
                    if (broken.isNotEmpty()) {
                        item {
                            BrokenPlaylists(broken.size, enabled = !conversion.running && !ui.scanning) { confirmPlaylists = broken }
                        }
                    }
                    item { ListHeader(ui, onSelectAll = vm::selectAll) }
                    if (ui.games.isEmpty()) {
                        item { EmptyList(ui) }
                    }
                    items(ui.games, key = { it.id }) { game ->
                        GameCard(game, selected = game.id in ui.selected, onToggle = { vm.toggle(game) })
                    }
                }
            }
        }
    }
}

@Composable
private fun FolderCard(ui: UiState, onPick: () -> Unit) {
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)) {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
            if (ui.folder == null) {
                Text("Get started", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(6.dp))
                Text(
                    "Choose the folder that holds your disc games (.cue/.bin, .chd, .pbp, .gdi, .cdi). " +
                        "Multi-disc games are found automatically, including in subfolders.",
                    style = MaterialTheme.typography.bodyMedium,
                )
                Spacer(Modifier.height(12.dp))
                Button(onClick = onPick) {
                    Icon(painterResource(R.drawable.ic_folder), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Choose games folder")
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_folder), null)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text("Games folder", style = MaterialTheme.typography.labelMedium)
                        Text(
                            SafStorage.displayPath(ui.folder),
                            style = MaterialTheme.typography.bodyLarge,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    TextButton(onClick = onPick) { Text("Change") }
                }
                if (ui.scanning && ui.library != null) {
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
            }
        }
    }
}

@Composable
private fun ProgressCard(state: ConversionState, onCancel: () -> Unit, onClear: () -> Unit) {
    Card {
        Column(Modifier.padding(16.dp).fillMaxWidth()) {
            val current = state.current
            if (state.running && current != null) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            if (current.kind != Target.M3U) "Converting to ${current.kind.label}" else "Writing playlist",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(current.game.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                    OutlinedButton(onClick = onCancel) { Text("Cancel") }
                }
                Spacer(Modifier.height(10.dp))
                if (current.kind != Target.M3U && state.progress > 0f) {
                    LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
                } else {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                }
                Spacer(Modifier.height(6.dp))
                Text(
                    buildString {
                        append(state.status.ifEmpty { "Starting…" })
                        if (state.progress > 0f) append(" · ${(state.progress * 100).roundToInt()}%")
                        if (state.bytesPerSecond > 0) append(" · ${ConversionManager.formatBytes(state.bytesPerSecond)}/s")
                        if (state.queued > 0) append(" · ${state.queued} queued")
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (state.results.isNotEmpty()) {
                if (state.running) {
                    Spacer(Modifier.height(12.dp))
                    HorizontalDivider()
                    Spacer(Modifier.height(8.dp))
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Results", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    if (!state.running) TextButton(onClick = onClear) { Text("Clear") }
                }
                state.results.take(20).forEach { r ->
                    Row(Modifier.padding(vertical = 4.dp), verticalAlignment = Alignment.Top) {
                        Icon(
                            painterResource(if (r.success) R.drawable.ic_check else R.drawable.ic_error),
                            contentDescription = if (r.success) "Done" else "Failed",
                            tint = if (r.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(18.dp).padding(top = 2.dp),
                        )
                        Spacer(Modifier.width(8.dp))
                        Column {
                            Text(r.title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
                            Text(r.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OptionsCard(
    settings: Settings,
    onChange: ((Settings) -> Settings) -> Unit,
    onPickOutput: () -> Unit,
    onClearOutput: () -> Unit,
) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().clickable { expanded = !expanded }.padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(Modifier.weight(1f)) {
                    Text("Options", style = MaterialTheme.typography.titleSmall)
                    Text(
                        "Compression ${compressionLabel(settings.compressionLevel)} · PBP to " +
                            (settings.outputTree?.let { SafStorage.displayPath(it) } ?: "game folder"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                Text(if (expanded) "Hide" else "Show", color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.labelLarge)
            }
            AnimatedVisibility(expanded) {
                Column(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 12.dp)) {
                    Text("PBP compression: ${compressionLabel(settings.compressionLevel)}", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = settings.compressionLevel.toFloat(),
                        onValueChange = { v -> onChange { it.copy(compressionLevel = v.roundToInt()) } },
                        valueRange = 0f..9f,
                        steps = 8,
                    )
                    Text(
                        "Higher = smaller files but slower. 0 stores discs uncompressed.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text("Save converted files", style = MaterialTheme.typography.bodyMedium)
                    RadioRow("Next to the game's discs", settings.outputTree == null, onClearOutput)
                    RadioRow(
                        settings.outputTree?.let { "Folder: ${SafStorage.displayPath(it)}" } ?: "In another folder…",
                        settings.outputTree != null,
                        onPickOutput,
                    )
                    Text(
                        "Playlists (.m3u) always go next to the discs so their relative paths work.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Spacer(Modifier.height(8.dp))
                    SwitchRow("Overwrite existing files", settings.overwrite) { v -> onChange { it.copy(overwrite = v) } }
                    SwitchRow("Delete originals after converting", settings.deleteOriginals) { v -> onChange { it.copy(deleteOriginals = v) } }
                    SwitchRow("Show single-disc games", settings.showSingleDisc) { v -> onChange { it.copy(showSingleDisc = v) } }
                }
            }
        }
    }
}

private fun compressionLabel(level: Int) = when (level) {
    0 -> "off"
    in 1..3 -> "$level (fast)"
    in 4..6 -> "$level (balanced)"
    else -> "$level (smallest)"
}

@Composable
private fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected, onClick = onClick, role = Role.RadioButton).padding(vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Spacer(Modifier.width(8.dp))
        Text(label, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun SwitchRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun ListHeader(ui: UiState, onSelectAll: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 4.dp)) {
        Column(Modifier.weight(1f)) {
            val label = if (ui.settings.showSingleDisc) "games" else "multi-disc games"
            Text("${ui.games.size} $label", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text("${ui.selectedGames.size} selected", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val allSelected = ui.games.isNotEmpty() && ui.selectedGames.size == ui.games.size
        TextButton(onClick = { onSelectAll(!allSelected) }, enabled = ui.games.isNotEmpty()) {
            Text(if (allSelected) "Select none" else "Select all")
        }
    }
}

@Composable
private fun EmptyList(ui: UiState) {
    val total = ui.library?.games?.size ?: 0
    Text(
        if (total > 0 && !ui.settings.showSingleDisc)
            "No multi-disc games found ($total single-disc). Turn on \"Show single-disc games\" in Options to see them."
        else
            "No disc images found. Supported: .cue/.bin, .chd, .iso, .img, .pbp.",
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(vertical = 24.dp),
    )
}

@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun GameCard(game: Game<SafDoc>, selected: Boolean, onToggle: () -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().clickable(onClick = onToggle),
        colors = CardDefaults.cardColors(
            containerColor = if (selected) MaterialTheme.colorScheme.secondaryContainer
            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f),
        ),
    ) {
        Row(Modifier.padding(start = 4.dp, end = 12.dp, top = 8.dp, bottom = 12.dp), verticalAlignment = Alignment.Top) {
            Checkbox(checked = selected, onCheckedChange = { onToggle() })
            Column(Modifier.weight(1f).padding(top = 10.dp)) {
                Text(game.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                val where = game.commonDir.joinToString("/").ifEmpty { "(top folder)" }
                Text(
                    "${game.discCount} disc${if (game.discCount == 1) "" else "s"} · ${game.family.label} · $where",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                game.discs.forEach { d ->
                    Text(
                        "• " + (d.file.dir.drop(game.commonDir.size) + d.file.name).joinToString("/"),
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                game.duplicates.forEach { f ->
                    Text(
                        "Duplicate, not used: " + (f.dir.drop(game.commonDir.size) + f.name).joinToString("/"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                val blocker = game.blockerFor(Target.PBP)
                val badges = buildList {
                    if (game.hasPbp) add("PBP ✓")
                    if (game.family != DiscFamily.PBP && blocker != null) add(blocker)
                    game.otherCopies.forEach { add("Another copy in ${it.joinToString("/").ifEmpty { "(top folder)" }}") }
                }
                if (badges.isNotEmpty()) {
                    Spacer(Modifier.height(6.dp))
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        badges.forEach { Badge(it) }
                    }
                }
            }
        }
    }
}

@Composable
private fun Badge(text: String) {
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
    ) {
        Text(text, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp))
    }
}

@Composable
private fun BrokenPlaylists(count: Int, enabled: Boolean, onRemove: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(
            if (count == 1) "1 playlist points to discs that are gone" else "$count playlists point to discs that are gone",
            style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onRemove, enabled = enabled) { Text("Remove…") }
    }
}

@Composable
private fun ActionBar(ui: UiState, onM3u: () -> Unit, onConvert: (Target) -> Unit) {
    val selected = ui.selectedGames
    val targets = Target.entries.filter { it != Target.M3U }
        .map { t -> t to selected.count { it.blockerFor(t) == null } }
    var menuOpen by remember { mutableStateOf(false) }
    Surface(tonalElevation = 3.dp, shadowElevation = 8.dp) {
        Row(
            Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            FilledTonalButton(onClick = onM3u, enabled = selected.isNotEmpty(), modifier = Modifier.weight(1f)) {
                Icon(painterResource(R.drawable.ic_playlist), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Make M3U (${selected.size})", maxLines = 1)
            }
            Box(Modifier.weight(1f)) {
                Button(onClick = { menuOpen = true }, enabled = targets.any { it.second > 0 }, modifier = Modifier.fillMaxWidth()) {
                    Icon(painterResource(R.drawable.ic_disc), null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Convert…", maxLines = 1)
                }
                DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                    targets.forEach { (target, count) ->
                        DropdownMenuItem(
                            text = { Text("To ${target.label} ($count)") },
                            onClick = { menuOpen = false; onConvert(target) },
                            enabled = count > 0,
                        )
                    }
                }
            }
        }
    }
}
