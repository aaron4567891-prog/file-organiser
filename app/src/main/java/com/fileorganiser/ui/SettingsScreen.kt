package com.fileorganiser.ui

import android.net.Uri
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.fileorganiser.storage.SafStorage
import kotlin.math.roundToInt

private const val PROJECT_PAGE = "https://github.com/aaron4567891-prog/file-organiser"

@Composable
internal fun SettingsScreen(folder: Uri?, settings: Settings, actions: AppActions) {
    val context = LocalContext.current
    val links = LocalUriHandler.current
    val version = remember { runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionName }.getOrNull() }
    fun change(block: (Settings) -> Settings) = actions.changeSettings(block)

    SectionPage("Settings") {
        item {
            Panel("Folders") {
                LinkRow("Games folder", folder?.let { SafStorage.displayPath(it) } ?: "Not chosen yet", actions.pickFolder)
                Text("Save converted files", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.padding(start = 16.dp, top = 8.dp))
                RadioRow("Next to the game", settings.outputTree == null, actions.clearOutput)
                RadioRow(
                    settings.outputTree?.let { "In ${SafStorage.displayPath(it)}" } ?: "In another folder…",
                    settings.outputTree != null, actions.pickOutput,
                )
                Hint("Playlists always go next to the discs, so they keep working.")
            }
        }
        item {
            Panel("Converting") {
                Row(Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp)) {
                    Text("Compression", style = MaterialTheme.typography.bodyLarge, modifier = Modifier.weight(1f))
                    Text(compressionLabel(settings.compressionLevel), color = MaterialTheme.colorScheme.primary)
                }
                Slider(
                    value = settings.compressionLevel.toFloat(),
                    onValueChange = { v -> change { it.copy(compressionLevel = v.roundToInt()) } },
                    valueRange = 0f..9f, steps = 8,
                    modifier = Modifier.padding(horizontal = 16.dp).semantics { contentDescription = "Compression" },
                )
                Hint("Higher makes smaller files but takes longer.")
                SwitchRow("Replace existing files", "Otherwise games already converted are skipped", settings.overwrite) { v ->
                    change { it.copy(overwrite = v) }
                }
                SwitchRow("Delete originals", "Only after the new files are checked. You're asked every time", settings.deleteOriginals) { v ->
                    change { it.copy(deleteOriginals = v) }
                }
            }
        }
        item {
            Panel("About") {
                LinkRow("File Organiser ${version.orEmpty()}".trim(), "Help and source code on GitHub") {
                    runCatching { links.openUri(PROJECT_PAGE) }
                }
            }
        }
    }
}

private fun compressionLabel(level: Int) = when (level) {
    0 -> "Off"
    in 1..3 -> "$level · Fast"
    in 4..6 -> "$level · Balanced"
    else -> "$level · Smallest"
}

@Composable
private fun Hint(text: String) = Text(
    text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp),
)

@Composable
private fun LinkRow(title: String, detail: String, onClick: () -> Unit) =
    Column(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(horizontal = 16.dp, vertical = 10.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

@Composable
internal fun RadioRow(label: String, selected: Boolean, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onClick).padding(horizontal = 16.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    RadioButton(selected = selected, onClick = null)
    Spacer(Modifier.width(12.dp))
    Text(label, style = MaterialTheme.typography.bodyMedium)
}

@Composable
internal fun SwitchRow(title: String, detail: String, checked: Boolean, onChange: (Boolean) -> Unit) = Row(
    Modifier.fillMaxWidth().toggleable(checked, role = Role.Switch, onValueChange = onChange).padding(horizontal = 16.dp, vertical = 10.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    Spacer(Modifier.width(12.dp))
    Switch(checked = checked, onCheckedChange = null)
}
