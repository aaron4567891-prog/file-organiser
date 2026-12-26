package com.fileorganiser.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.fileorganiser.R
import com.fileorganiser.core.Target
import com.fileorganiser.work.ConversionManager
import com.fileorganiser.work.ConversionState
import com.fileorganiser.work.TaskResult
import kotlin.math.roundToInt

/** What's being converted now, and how earlier jobs went. */
@Composable
internal fun ActivityScreen(state: ConversionState, actions: AppActions) {
    if (!state.running && state.results.isEmpty()) {
        Column {
            ScreenHeader("Activity")
            EmptyState(R.drawable.ic_activity, "Nothing running", "Conversions and new playlists show up here.")
        }
        return
    }
    val failed = state.results.count { !it.success }
    SectionPage(
        "Activity",
        if (state.running) "${state.queued} waiting" else if (failed == 0) "All finished" else "$failed failed",
        actions = { if (!state.running) TextButton(onClick = actions.clearResults) { Text("Clear") } },
    ) {
        if (state.running) item { Panel("Now") { Current(state, actions.cancel) } }
        if (state.results.isNotEmpty()) item { Panel("Finished") { state.results.forEach { Result(it) } } }
    }
}

@Composable
private fun Current(state: ConversionState, onCancel: () -> Unit) {
    val task = state.current
    Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(task?.game?.title ?: "Starting…", style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                if (task != null) Text(
                    if (task.kind == Target.M3U) "Writing playlist" else "Converting to ${task.kind.label}",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Spacer(Modifier.width(12.dp))
            OutlinedButton(onClick = onCancel) { Text(if (state.queued > 0) "Cancel all" else "Cancel") }
        }
        Spacer(Modifier.height(12.dp))
        if (state.progress > 0f) LinearProgressIndicator(progress = { state.progress }, modifier = Modifier.fillMaxWidth())
        else LinearProgressIndicator(Modifier.fillMaxWidth())
        Spacer(Modifier.height(8.dp))
        Text(
            listOfNotNull(
                state.status.ifEmpty { "Starting…" },
                if (state.progress > 0f) "${(state.progress * 100).roundToInt()}%" else null,
                if (state.bytesPerSecond > 0) "${ConversionManager.formatBytes(state.bytesPerSecond)}/s" else null,
            ).joinToString(" · "),
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun Result(r: TaskResult) = Row(Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
    Icon(
        painterResource(if (r.success) R.drawable.ic_check else R.drawable.ic_error),
        contentDescription = if (r.success) "Done" else "Failed",
        tint = if (r.success) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
        modifier = Modifier.size(22.dp),
    )
    Spacer(Modifier.width(12.dp))
    Column {
        Text(r.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
        Text(r.message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
