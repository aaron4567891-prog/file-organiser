package com.fileorganiser.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION
import android.provider.Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.DrawableRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleEventEffect
import com.fileorganiser.R
import com.fileorganiser.core.ArchiveFinder
import com.fileorganiser.core.ScannedFile
import com.fileorganiser.storage.StorageFiles
import com.fileorganiser.work.ConversionManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

/** What the picker is opened for. */
internal enum class PickFor(val title: String, val hint: String) {
    GAMES("Choose games", "A whole folder, or tick single files"),
    OUTPUT("Save converted files in", "Pick a folder"),
    ZIP("Choose what to zip", "Tick files and folders"),
}

/** Asks for access to the storage when needed, then shows [FileBrowser]. */
@Composable
internal fun FilePicker(
    purpose: PickFor, start: File?, onPick: (File, List<File>) -> Unit, onUseAndroidPicker: (() -> Unit)?, onClose: () -> Unit,
) {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(StorageFiles.allowed(context)) }
    fun check() { allowed = StorageFiles.allowed(context) }
    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) { check() }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Box(Modifier.safeDrawingPadding()) {
            if (allowed) {
                val volumes = remember { StorageFiles.volumes(context) }
                FileBrowser(purpose, volumes, start, onPick, onUseAndroidPicker, onClose)
            } else {
                BackHandler(onBack = onClose)
                AskForAccess(::check, onUseAndroidPicker, onClose)
            }
        }
    }
}

@SuppressLint("InlinedApi")
@Composable
private fun AskForAccess(onChanged: () -> Unit, onUseAndroidPicker: (() -> Unit)?, onClose: () -> Unit) {
    val context = LocalContext.current
    val settings = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onChanged() }
    var refused by remember { mutableStateOf(false) }
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        refused = result.values.any { !it }
        onChanged()
    }
    Column(Modifier.fillMaxSize()) {
        ScreenHeader("Access to your files") { CloseButton(onClose) }
        EmptyState(
            R.drawable.ic_folder, "Browse your storage here",
            "For this, Android asks you to let File Organiser manage all files. The app only looks in folders you open or " +
                "choose, and nothing leaves your device." +
                if (refused) "\n\nIf Android doesn't ask any more, allow it under App info, Permissions." else "",
        ) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Button(onClick = {
                    if (Build.VERSION.SDK_INT >= 30) {
                        val own = Intent(ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.fromParts("package", context.packageName, null))
                        // Some devices only have the list of all apps.
                        runCatching { settings.launch(own) }.recoverCatching { settings.launch(Intent(ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)) }
                    } else permissions.launch(StorageFiles.OLD_PERMISSIONS)
                }) { Text("Allow access") }
                onUseAndroidPicker?.let { TextButton(onClick = it) { Text("Use Android's picker instead") } }
            }
        }
    }
}

/** The files the app can do something with. */
private val USABLE = setOf("cue", "bin", "img", "iso", "chd", "pbp", "gdi", "cdi")

/** Saved games, which emulators only find next to the game. "Select all" leaves them alone. */
private fun isSave(f: File) = f.isFile && Regex("srm|sav|rtc|mcr|mcd|dsv|eep|sra|fla|state.*|auto|ss\\d").matches(f.extension.lowercase())

private fun archives(files: List<File>): Set<File> =
    ArchiveFinder.find(files.map { ScannedFile(emptyList(), it.name, 0, it) }).flatMap { a -> a.volumes.map { it.handle } }.toSet()

private fun usable(files: List<File>): Set<File> = files.filter { it.extension.lowercase() in USABLE }.toSet() + archives(files)

private class Listing(val folders: List<File>, val files: List<Pair<File, Long>>, val usable: Set<File>)

private val byName = compareBy<File, String>(String.CASE_INSENSITIVE_ORDER) { it.name }

/** Lists folders and files. Files can be ticked when picking games. */
@Composable
internal fun FileBrowser(
    purpose: PickFor, volumes: List<StorageFiles.Volume>, start: File?,
    onPick: (File, List<File>) -> Unit, onUseAndroidPicker: (() -> Unit)?, onClose: () -> Unit,
) {
    fun volumeOf(f: File) = volumes.firstOrNull { f.startsWith(it.dir) }
    /** Null is the list of storage. */
    var path by rememberSaveable {
        mutableStateOf((start?.takeIf { it.isDirectory && volumeOf(it) != null } ?: volumes.singleOrNull()?.dir)?.path)
    }
    var ticked by rememberSaveable(path, stateSaver = listSaver<Set<String>, String>({ it.toList() }, { it.toSet() })) { mutableStateOf(emptySet()) }
    var naming by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val dir = path?.let(::File)
    val volume = dir?.let(::volumeOf)

    val listing by produceState<Result<Listing>?>(null, path, refresh, purpose) {
        value = null
        if (dir != null) value = withContext(Dispatchers.IO) {
            runCatching {
                val all = StorageFiles.list(dir) ?: error("Android doesn't let apps open this folder, or it's gone.")
                val (folders, files) = all.filter { !it.name.startsWith(".") }.sortedWith(byName).partition { it.isDirectory }
                Listing(folders, files.map { it to it.length() }, when (purpose) {
                    PickFor.GAMES -> usable(files)
                    PickFor.ZIP -> (files - archives(files)).toSet() + folders.filter { it.name != "Android" }
                    PickFor.OUTPUT -> emptySet()
                })
            }
        }
    }

    fun up() {
        path = if (dir == volume?.dir) null else dir?.parent
    }
    BackHandler { if (dir == null || (dir == volume?.dir && volumes.size == 1)) onClose() else up() }

    Column(Modifier.fillMaxSize()) {
        ScreenHeader(purpose.title, purpose.hint) {
            val all = if (purpose == PickFor.ZIP) listing?.getOrNull()?.usable.orEmpty().filterNot(::isSave).map { it.name }.toSet() else emptySet()
            if (all.isNotEmpty()) TextButton(onClick = { ticked = if (ticked == all) emptySet() else all }) {
                Text(if (ticked == all) "Select none" else "Select all")
            }
            if (dir != null && purpose != PickFor.ZIP) IconButton(onClick = { naming = true }) {
                Icon(painterResource(R.drawable.ic_new_folder), contentDescription = "New folder")
            }
            CloseButton(onClose)
        }
        if (dir != null) PathBar(dir, volume, showStorage = volumes.size > 1) { path = it?.path }

        Box(Modifier.weight(1f)) {
            val shown = listing
            when {
                dir == null -> LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 4.dp)) {
                    items(volumes) { v ->
                        FileRow(if (v.removable) R.drawable.ic_storage else R.drawable.ic_folder, v.name, v.dir.path) { path = v.dir.path }
                    }
                }
                shown == null -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator() }
                shown.isFailure -> EmptyState(R.drawable.ic_error, "Can't open this folder", shown.exceptionOrNull()?.message.orEmpty())
                else -> {
                    val l = shown.getOrThrow()
                    if (l.folders.isEmpty() && l.files.isEmpty()) EmptyState(R.drawable.ic_folder, "Empty folder", "There's nothing in here yet.")
                    else LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(vertical = 4.dp)) {
                        items(l.folders, key = { "d" + it.name }) { f ->
                            FileRow(
                                R.drawable.ic_folder, f.name, ticked = if (f in l.usable) f.name in ticked else null,
                                onTick = { ticked = if (f.name in ticked) ticked - f.name else ticked + f.name },
                            ) { path = f.path }
                        }
                        items(l.files, key = { "f" + it.first.name }) { (f, size) ->
                            FileRow(
                                R.drawable.ic_file, f.name, ConversionManager.formatBytes(size),
                                enabled = f in l.usable, ticked = if (f in l.usable) f.name in ticked else null,
                            ) { ticked = if (f.name in ticked) ticked - f.name else ticked + f.name }
                        }
                    }
                }
            }
        }

        Surface(color = MaterialTheme.colorScheme.surfaceContainerHigh) {
            Row(
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (ticked.isEmpty()) onUseAndroidPicker?.let { TextButton(onClick = it) { Text("Android's picker") } }
                else TextButton(onClick = { ticked = emptySet() }) { Text("Clear") }
                Spacer(Modifier.weight(1f))
                Button(
                    onClick = { dir?.let { d -> onPick(d, ticked.map { File(d, it) }) } },
                    enabled = dir != null && listing?.isSuccess == true && (purpose != PickFor.ZIP || ticked.isNotEmpty()),
                ) {
                    Text(
                        when {
                            purpose == PickFor.ZIP -> if (ticked.isEmpty()) "Zip…" else "Zip ${ticked.size}…"
                            ticked.isEmpty() -> "Use this folder"
                            else -> "Open ${plural(ticked.size, "file")}"
                        }
                    )
                }
            }
        }
    }

    if (naming && dir != null) NewFolderDialog(
        onCreate = { name ->
            val f = File(dir, name)
            when {
                f.exists() -> "There's already something with that name"
                !f.mkdir() -> "Couldn't create a folder with that name here"
                else -> { naming = false; refresh++; path = f.path; null }
            }
        },
        onDismiss = { naming = false },
    )
}

@Composable
private fun CloseButton(onClose: () -> Unit) = IconButton(onClick = onClose) {
    Icon(painterResource(R.drawable.ic_close), contentDescription = "Close")
}

/** The folders above the open one; tapping one goes there. */
@Composable
private fun PathBar(dir: File, volume: StorageFiles.Volume?, showStorage: Boolean, onOpen: (File?) -> Unit) {
    val scroll = rememberScrollState()
    LaunchedEffect(dir, scroll.maxValue) { scroll.scrollTo(scroll.maxValue) }
    val top = volume?.dir ?: dir
    val steps = generateSequence(dir) { if (it == top) null else it.parentFile }.toList().asReversed()
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll).padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        if (showStorage) {
            TextButton(onClick = { onOpen(null) }) { Text("Storage") }
            Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        steps.forEachIndexed { i, f ->
            if (i > 0) Text("›", color = MaterialTheme.colorScheme.onSurfaceVariant)
            TextButton(onClick = { onOpen(f) }, enabled = f != dir) { Text(if (i == 0) volume?.name ?: f.name else f.name) }
        }
    }
}

/** [ticked] is null when there's no tick box. With [onTick], only the box ticks and the rest of the row is [onClick]. */
@Composable
private fun FileRow(
    @DrawableRes icon: Int, name: String, detail: String? = null, enabled: Boolean = true, ticked: Boolean? = null,
    onTick: (() -> Unit)? = null, onClick: () -> Unit,
) {
    val tap = if (ticked == null || onTick != null) Modifier.clickable(enabled = enabled, role = Role.Button, onClick = onClick)
    else Modifier.toggleable(ticked, role = Role.Checkbox) { onClick() }
    Row(
        Modifier.fillMaxWidth().then(tap).heightIn(min = 56.dp).padding(horizontal = 20.dp, vertical = 8.dp).alpha(if (enabled) 1f else 0.5f),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(icon), null, tint = if (enabled) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(name, style = MaterialTheme.typography.bodyLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (ticked != null) Checkbox(
            checked = ticked, onCheckedChange = onTick?.let { t -> { _ -> t() } },
            modifier = if (onTick != null) Modifier.offset(x = 12.dp).semantics { contentDescription = "Tick $name" } else Modifier,
        )
    }
}

/** [onCreate] returns what went wrong, or null. */
@Composable
private fun NewFolderDialog(onCreate: (String) -> String?, onDismiss: () -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    var problem by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New folder") },
        text = {
            OutlinedTextField(
                value = name, onValueChange = { name = it; problem = null }, singleLine = true, label = { Text("Name") },
                isError = problem != null, supportingText = problem?.let { { Text(it) } },
            )
        },
        confirmButton = {
            val clean = name.trim()
            TextButton(onClick = { problem = onCreate(clean) }, enabled = clean.trim('.').isNotEmpty() && '/' !in clean) { Text("Create") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
