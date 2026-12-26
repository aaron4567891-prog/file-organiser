package com.fileorganiser.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.fileorganiser.R

/** Playlists that stopped working and games stored more than once. */
@Composable
internal fun TidyScreen(ui: UiState, busy: Boolean, actions: AppActions) {
    val library = ui.library
    val broken = library?.brokenPlaylists.orEmpty()
    val duplicates = library?.games.orEmpty().filter { it.duplicates.isNotEmpty() }
    val copies = library?.games.orEmpty().filter { it.otherCopies.isNotEmpty() }.groupBy { it.title.lowercase() to it.family }.values
    if (broken.isEmpty() && duplicates.isEmpty() && copies.isEmpty()) {
        Column {
            ScreenHeader("Tidy up")
            if (library == null) EmptyState(R.drawable.ic_tidy, "Nothing to check yet", "Choose your games folder first.")
            else EmptyState(R.drawable.ic_check, "All tidy", "No broken playlists and no duplicate games.")
        }
        return
    }
    SectionPage("Tidy up", "Things that may need cleaning") {
        if (broken.isNotEmpty()) item {
            Panel("Broken playlists") {
                Note("${if (broken.size == 1) "This playlist points" else "These ${broken.size} playlists point"} to discs that are gone.")
                broken.take(MAX_ROWS).forEach { Entry(it.name, folderName(it.dir)) }
                if (broken.size > MAX_ROWS) Note("And ${broken.size - MAX_ROWS} more.")
                Button(
                    onClick = actions.removePlaylists, enabled = !busy && !ui.scanning,
                    colors = ButtonDefaults.buttonColors(MaterialTheme.colorScheme.error, MaterialTheme.colorScheme.onError),
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                ) { Text("Delete ${plural(broken.size, "playlist")}…") }
            }
        }
        if (duplicates.isNotEmpty()) item {
            Panel("Duplicate discs") {
                Note("Extra copies the app doesn't use. It never deletes them, so check them in your file manager.")
                duplicates.forEach { g -> Entry(g.title, g.duplicates.joinToString("\n") { (it.dir + it.name).joinToString("/") }) }
            }
        }
        if (copies.isNotEmpty()) item {
            Panel("Same game in more than one folder") {
                Note("These could be copies, or versions for different consoles.")
                copies.forEach { l -> Entry(l.first().title, l.joinToString("\n") { folderName(it.commonDir) }) }
            }
        }
    }
}

private const val MAX_ROWS = 30

@Composable
private fun Note(text: String) = Text(
    text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
)

@Composable
private fun Entry(title: String, detail: String) = Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp)) {
    Text(title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
    Spacer(Modifier.height(1.dp))
    Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}
