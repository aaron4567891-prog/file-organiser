package com.fileorganiser.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fileorganiser.R
import com.fileorganiser.core.ArchiveSet
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.work.ConversionManager
import com.fileorganiser.work.ZipJob

/** Archives found in the games folder. */
@Composable
internal fun ExtractScreen(ui: UiState, actions: AppActions) {
    val archives = ui.library?.archives.orEmpty()
    val usable = archives.filter { it.problem == null }.map { it.id }.toSet()
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Archives", if (archives.isEmpty()) null else plural(archives.size, "archive")) {
            if (usable.isNotEmpty()) {
                val all = ui.selectedArchives.containsAll(usable)
                TextButton(onClick = { actions.selectArchives(usable, !all) }) { Text(if (all) "Select none" else "Select all") }
            }
            if (ui.folder != null) IconButton(onClick = actions.pickFolder) {
                Icon(painterResource(R.drawable.ic_folder), contentDescription = "Browse files")
            }
            if (ui.folder != null) IconButton(onClick = actions.rescan, enabled = !ui.scanning) {
                Icon(painterResource(R.drawable.ic_refresh), contentDescription = "Rescan")
            }
        }
        Box(Modifier.weight(1f)) {
            when {
                ui.folder == null -> EmptyState(R.drawable.ic_archive, "Nothing to extract yet", "Choose your games folder first.") {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Button(onClick = actions.pickFolder) { Text("Choose games folder") }
                        TextButton(onClick = actions.pickToZip) { Text("File browser") }
                    }
                }
                archives.isEmpty() -> EmptyState(
                    R.drawable.ic_archive, "No archives", "Zip, RAR, 7z and tar files in your games folder show up here, ready to extract. Make zips in the file browser.",
                ) { FilledTonalButton(onClick = actions.pickToZip) { Text("File browser") } }
                else -> LazyVerticalGrid(
                    GridCells.Adaptive(340.dp),
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    item(span = { GridItemSpan(maxLineSpan) }) {
                        Column {
                            FilledTonalButton(onClick = actions.pickToZip) { Text("File browser") }
                            Text(
                                "Make zips in the file browser. Leave arcade games (MAME, FinalBurn Neo) zipped. Their emulators need the zip.",
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = 4.dp),
                            )
                        }
                    }
                    items(archives, key = { it.id }) { a ->
                        ArchiveCard(a, a.id in ui.selectedArchives && a.problem == null) { actions.selectArchives(setOf(a.id), it) }
                    }
                }
            }
        }
        AnimatedVisibility(ui.chosenArchives.isNotEmpty()) {
            Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                Row(
                    Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    IconButton(onClick = { actions.selectArchives(ui.selectedArchives, false) }) {
                        Icon(painterResource(R.drawable.ic_close), contentDescription = "Clear selection")
                    }
                    Text(
                        "${ui.chosenArchives.size} selected", style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.weight(1f).padding(start = 8.dp),
                    )
                    Button(onClick = actions.extract) {
                        Icon(painterResource(R.drawable.ic_archive), null, Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Extract…")
                    }
                }
            }
        }
    }
}

@Composable
private fun ArchiveCard(a: ArchiveSet<SafDoc>, selected: Boolean, onToggle: (Boolean) -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val enabled = a.problem == null
    Card(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large)
            .toggleable(selected, enabled = enabled, role = Role.Checkbox, onValueChange = onToggle),
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow),
    ) {
        Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected, onCheckedChange = null, enabled = enabled)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(a.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    listOfNotNull(
                        a.format, if (a.volumes.size > 1) "${a.volumes.size} parts" else null,
                        ConversionManager.formatBytes(a.size), folderName(a.dir),
                    ).joinToString(" · "),
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                a.problem?.let {
                    Spacer(Modifier.height(4.dp))
                    Tag(it, warning = true)
                }
            }
        }
    }
}

@Composable
internal fun ExtractDialog(
    archives: List<ArchiveSet<SafDoc>>, deleteArchives: Boolean, onDeleteChange: (Boolean) -> Unit,
    onConfirm: () -> Unit, onDismiss: () -> Unit,
) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text("Extract ${plural(archives.size, "archive")}?") },
    text = {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Text("The files go next to each archive (${ConversionManager.formatBytes(archives.sumOf { it.size })} packed). Files that already exist aren't replaced.")
            Spacer(Modifier.height(8.dp))
            SwitchRow(
                "Delete archives", "Each one is permanently deleted once everything in it is extracted",
                deleteArchives, onDeleteChange,
            )
        }
    },
    confirmButton = {
        TextButton(onClick = onConfirm) {
            if (deleteArchives) Text("Extract and delete", color = MaterialTheme.colorScheme.error) else Text("Extract")
        }
    },
    dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
)

@Composable
internal fun ZipDialog(
    choice: ZipChoice, deleteOriginals: Boolean, onDeleteChange: (Boolean) -> Unit,
    onConfirm: (List<ZipJob>) -> Unit, onDismiss: () -> Unit,
) {
    var together by rememberSaveable { mutableStateOf(false) }
    val several = choice.oneEach.size > 1
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (several) "Make zips?" else "Make a zip?") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text("${ConversionManager.formatBytes(choice.bytes)} to pack. Zips suit cartridge games; most emulators can't open disc games in a zip.")
                Spacer(Modifier.height(8.dp))
                if (several) {
                    RadioRow("One zip each (${choice.oneEach.size} zips)", !together) { together = false }
                    RadioRow("Everything in ${choice.together.name}.zip", together) { together = true }
                    Text(
                        "Files with the same name, and a cue and its tracks, go in one zip.",
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 16.dp),
                    )
                }
                SwitchRow("Delete originals", "Permanently, once each zip has been read back and matches", deleteOriginals, onDeleteChange)
            }
        },
        confirmButton = {
            TextButton(onClick = { onConfirm(if (several && together) listOf(choice.together) else choice.oneEach) }) {
                if (deleteOriginals) Text("Zip and delete", color = MaterialTheme.colorScheme.error) else Text("Zip")
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
