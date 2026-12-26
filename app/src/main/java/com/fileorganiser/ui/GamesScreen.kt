package com.fileorganiser.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fileorganiser.R
import com.fileorganiser.core.Game
import com.fileorganiser.storage.SafDoc
import com.fileorganiser.storage.SafStorage

@Composable
internal fun GamesScreen(ui: UiState, actions: AppActions) {
    if (ui.folder == null) {
        EmptyState(
            R.drawable.ic_folder, "Welcome to File Organiser",
            "Choose the folder that holds your disc games. Subfolders are searched too, and nothing is changed until you say so.",
        ) { Button(onClick = actions.pickFolder) { Text("Choose games folder") } }
        return
    }
    var searching by rememberSaveable { mutableStateOf(false) }
    var query by rememberSaveable { mutableStateOf("") }
    val shown = ui.games.filter { query.isBlank() || it.title.contains(query.trim(), ignoreCase = true) }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Games", SafStorage.displayPath(ui.folder)) {
            IconButton(onClick = { searching = !searching; query = "" }) {
                Icon(
                    painterResource(if (searching) R.drawable.ic_close else R.drawable.ic_search),
                    contentDescription = if (searching) "Close search" else "Search",
                )
            }
            IconButton(onClick = actions.pickFolder) {
                Icon(painterResource(R.drawable.ic_folder), contentDescription = "Browse files")
            }
            IconButton(onClick = actions.rescan, enabled = !ui.scanning) {
                Icon(painterResource(R.drawable.ic_refresh), contentDescription = "Rescan")
            }
        }
        if (searching) OutlinedTextField(
            value = query, onValueChange = { query = it }, singleLine = true,
            placeholder = { Text("Search by name") },
            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp).padding(bottom = 4.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(start = 16.dp, end = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
        ) {
            val all = ui.settings.showSingleDisc
            val total = ui.library?.games.orEmpty()
            FilterChip(!all, { actions.changeSettings { it.copy(showSingleDisc = false) } }, { Text("Multi-disc ${total.count { it.isMultiDisc }}") })
            FilterChip(all, { actions.changeSettings { it.copy(showSingleDisc = true) } }, { Text("All ${total.size}") })
            Spacer(Modifier.weight(1f))
            val allSelected = shown.isNotEmpty() && shown.all { it.id in ui.selected }
            TextButton(onClick = { actions.select(shown, !allSelected) }, enabled = shown.isNotEmpty()) {
                Text(if (allSelected) "Select none" else "Select all", maxLines = 1)
            }
        }
        if (ui.scanning && ui.library != null) LinearProgressIndicator(Modifier.fillMaxWidth())

        Box(Modifier.weight(1f)) {
            when {
                ui.scanError != null -> EmptyState(R.drawable.ic_error, "Couldn't read the folder", ui.scanError) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilledTonalButton(onClick = actions.rescan) { Text("Try again") }
                        FilledTonalButton(onClick = actions.pickFolder) { Text("Change folder") }
                    }
                }
                ui.library == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                shown.isEmpty() -> NoGames(ui, query, actions)
                else -> LazyVerticalGrid(
                    GridCells.Adaptive(340.dp),
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(shown, key = { it.id }) { g -> GameCard(g, g.id in ui.selected) { actions.toggle(g) } }
                }
            }
        }
        AnimatedVisibility(ui.selectedGames.isNotEmpty()) { SelectionBar(ui.selectedGames.size, actions) }
    }
}

@Composable
private fun NoGames(ui: UiState, query: String, actions: AppActions) {
    val total = ui.library?.games?.size ?: 0
    when {
        query.isNotBlank() -> EmptyState(R.drawable.ic_search, "Nothing found", "No game's name contains \"${query.trim()}\".")
        total > 0 -> EmptyState(R.drawable.ic_disc, "No multi-disc games", "This folder has ${plural(total, "single-disc game")}.") {
            FilledTonalButton(onClick = { actions.changeSettings { it.copy(showSingleDisc = true) } }) { Text("Show all games") }
        }
        else -> EmptyState(
            R.drawable.ic_disc, "No games here", "Supported files: .cue, .bin, .img, .iso, .chd, .pbp, .gdi and .cdi.",
        ) { FilledTonalButton(onClick = actions.pickFolder) { Text("Change folder") } }
    }
}

@Composable
private fun GameCard(game: Game<SafDoc>, selected: Boolean, onToggle: () -> Unit) {
    var open by rememberSaveable(game.id) { mutableStateOf(false) }
    val scheme = MaterialTheme.colorScheme
    Card(
        Modifier.fillMaxWidth().clip(MaterialTheme.shapes.large).toggleable(selected, role = Role.Checkbox) { onToggle() },
        shape = MaterialTheme.shapes.large,
        colors = CardDefaults.cardColors(containerColor = if (selected) scheme.secondaryContainer else scheme.surfaceContainerLow),
    ) {
        Row(Modifier.padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Checkbox(checked = selected, onCheckedChange = null)
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(game.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    "${plural(game.discCount, "disc")} · ${game.family.label}",
                    style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant,
                )
                if (game.hasPbp || game.duplicates.isNotEmpty() || game.otherCopies.isNotEmpty()) {
                    FlowRow(
                        Modifier.padding(top = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        if (game.hasPbp) Tag("PBP made")
                        if (game.duplicates.isNotEmpty()) Tag(plural(game.duplicates.size, "duplicate"), warning = true)
                        if (game.otherCopies.isNotEmpty()) Tag("Also in another folder", warning = true)
                    }
                }
            }
            val turn by animateFloatAsState(if (open) 180f else 0f, label = "arrow")
            IconButton(onClick = { open = !open }) {
                Icon(
                    painterResource(R.drawable.ic_expand), modifier = Modifier.rotate(turn),
                    contentDescription = if (open) "Hide files of ${game.title}" else "Show files of ${game.title}",
                )
            }
        }
        AnimatedVisibility(open) {
            Column(Modifier.fillMaxWidth().padding(start = 48.dp, end = 16.dp, bottom = 12.dp)) {
                Detail("Folder: ${folderName(game.commonDir)}")
                Spacer(Modifier.height(4.dp))
                game.discs.forEach { Detail((it.file.dir.drop(game.commonDir.size) + it.file.name).joinToString("/")) }
                game.duplicates.forEach { Detail("Duplicate, not used: ${folderName(it.dir.drop(game.commonDir.size) + it.name)}", warning = true) }
                game.otherCopies.forEach { Detail("Another copy: ${folderName(it)}", warning = true) }
            }
        }
    }
}

@Composable
private fun Detail(text: String, warning: Boolean = false) = Text(
    text, style = MaterialTheme.typography.bodySmall,
    color = if (warning) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
)

@Composable
private fun SelectionBar(count: Int, actions: AppActions) {
    Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
        Row(
            Modifier.fillMaxWidth().padding(start = 4.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            IconButton(onClick = actions.clearSelection) {
                Icon(painterResource(R.drawable.ic_close), contentDescription = "Clear selection")
            }
            Text("$count selected", style = MaterialTheme.typography.titleSmall, maxLines = 1, modifier = Modifier.weight(1f))
            FilledTonalButton(onClick = actions.makePlaylists) {
                Icon(painterResource(R.drawable.ic_playlist), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("M3U", maxLines = 1)
            }
            Button(onClick = actions.convert) {
                Icon(painterResource(R.drawable.ic_disc), null, Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Convert", maxLines = 1)
            }
        }
    }
}
