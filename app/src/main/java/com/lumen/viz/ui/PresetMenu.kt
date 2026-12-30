package com.lumen.viz.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.lumen.viz.model.VizMode
import kotlinx.coroutines.delay

private val mint = Color(0xFF78E9CA)
private val ash = Color(0xFFA6ADB9)
private val tile: Color @Composable get() = if (androidx.compose.foundation.isSystemInDarkTheme()) Color.Black else Color(0xFF171A1F)
private val rounded = RoundedCornerShape(16.dp)

@Composable
internal fun PresetControls(lib: PresetLibrary) {
    Row(Modifier.fillMaxWidth().clip(rounded).background(tile).border(1.dp, Color(0x33FFFFFF), rounded), verticalAlignment = Alignment.CenterVertically) {
        Row(Modifier.weight(1f).clip(rounded).clickable { lib.open = true }.padding(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Default.LibraryMusic, "Open presets", tint = mint)
            Spacer(Modifier.width(10.dp))
            Text("Presets - ${lib.current.name}", color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton(enabled = !lib.locked, onClick = { lib.step(-1) }) { Icon(Icons.Default.SkipPrevious,"Previous preset", tint = if (lib.locked) ash.copy(alpha = 0.4f) else Color.White) }
        Spacer(Modifier.width(8.dp))
        IconButton(enabled = !lib.locked, onClick = { lib.step(1) }) { Icon(Icons.Default.SkipNext,"Next preset", tint = if (lib.locked) ash.copy(alpha = 0.4f) else Color.White) }
    }
}

@Composable
internal fun PresetMenu(lib: PresetLibrary, intro: Boolean) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, intro, lib.ready, lib.open, lib.seconds, lib.current.id, lib.locked, lib.rotation, lib.filter) {
        if (intro || !lib.ready || lib.open || lib.locked || !lib.rotation || lib.seconds <= 0) return@LaunchedEffect
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                delay(lib.seconds * 1000L)
                lib.step(1, automatic = true)
            }
        }
    }
    var exportId by rememberSaveable { mutableStateOf("") }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        lib.importFiles(it)
    }
    val folder = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) {
        if (it != null) lib.importFiles(emptyList(),it)
    }
    val export = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri: Uri? ->
        if (uri != null) lib.entries.find { it.id == exportId }?.let { lib.export(it,uri) }
    }
    var visible by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) { if (visible) lib.open = true }
    if (!lib.open) return
    SideEffect { visible = true }
    fun close() { visible = false; lib.open = false }
    Dialog(onDismissRequest = { close() }, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        LibraryContent(lib, { close() }, { files.launch(com.lumen.viz.PickerTypes.presets) }, { folder.launch(null) }) {
            exportId = it.id
            export.launch(it.name.replace('/','_')+".milk")
        }
    }
}

@Composable
private fun LibraryContent(lib: PresetLibrary, close: () -> Unit, files: () -> Unit,
                           folder: () -> Unit, export: (Entry) -> Unit) {
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<String>()) }
    var popup by remember { mutableStateOf("") }
    var edit by remember { mutableStateOf("") }
    var text by remember { mutableStateOf("") }
    val groups = remember(lib.entries) { lib.entries.flatMap { it.groups }.distinct().sorted() }
    val results = remember(lib.entries, lib.filter, lib.sort, query) {
        lib.list().filter { it.name.contains(query.trim(),true) || it.author.contains(query.trim(),true) || it.category.contains(query.trim(),true) }
    }
    LaunchedEffect(query) {
        if (query.isNotBlank()) {
            delay(700)
            com.lumen.viz.diagnostics.LumenCapture.event("preset_search", mapOf("matches" to results.size))
        }
    }
    LaunchedEffect(popup, edit) {
        val panel = when {
            edit.isNotEmpty() -> edit.lowercase()
            popup.isEmpty() -> return@LaunchedEffect
            popup in listOf("import", "category", "sort") -> popup
            else -> "preset_actions"
        }
        com.lumen.viz.diagnostics.LumenCapture.event("library_panel", mapOf("panel" to panel))
    }
    val selectedItems = lib.entries.filter { it.id in selected }
    fun toggle(id: String) { selected = if (id in selected) selected-id else selected+id }
    fun choose(filter: String) {
        lib.filter = filter
        lib.settings()
        query = ""
        selected = emptySet()
        popup = ""
    }
    fun action(item: Entry, kind: String) {
        selected = setOf(item.id)
        text = if (kind == "Rename") item.name else ""
        edit = kind
        popup = ""
    }

    Column(Modifier.fillMaxSize().background(if (androidx.compose.foundation.isSystemInDarkTheme()) Color.Black else Color(0xFF090B0E)).safeDrawingPadding().imePadding()
        .padding(horizontal = 16.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = close) { Icon(Icons.Default.Close,"Close presets",tint = Color.White) }
            Text("Presets", Modifier.weight(1f), color = Color.White, fontSize = 24.sp, fontWeight = FontWeight.Bold)
            Box {
                TextButton(enabled = lib.ready && !lib.busy, onClick = { popup = "import" }) {
                    Icon(Icons.Default.Add,null)
                    Text("Import")
                }
                DropdownMenu(expanded = popup == "import", onDismissRequest = { popup = "" }, containerColor = tile) {
                    DropdownMenuItem(text = { Text("Choose .milk or .zip files") }, onClick = { popup = ""; files() })
                    DropdownMenuItem(text = { Text("Import folder") }, onClick = { popup = ""; folder() })
                }
            }
        }
        OutlinedTextField(query,{ query = it },Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("Search presets or artists") }, shape = rounded,
            leadingIcon = { Icon(Icons.Default.Search,null) },
            trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear,"Clear") } })
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (label in presetCategories) {
                FilterChip(lib.filter == label,{ choose(label) },{ Text(label) })
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) {
                Row(Modifier.clip(rounded).clickable { popup = "category" }.padding(vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Folder,null,tint = mint,modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(when(lib.filter) {
                        in presetCategories -> "Categories"
                        else -> lib.filter.removePrefix("#")
                    },Modifier.weight(1f,false),color = mint,maxLines = 1,overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Default.ArrowDropDown,"Browse categories", tint = mint)
                }
                DropdownMenu(expanded = popup == "category", onDismissRequest = { popup = "" }, containerColor = tile) {
                    for (category in presetCategories) {
                        DropdownMenuItem(
                            text = { Text(category) },
                            trailingIcon = { Text(lib.entries.count { lib.matches(it, category) }.toString()) },
                            onClick = { choose(category) })
                    }
                    HorizontalDivider()
                    Text("COLLECTIONS",Modifier.padding(16.dp),color = ash,fontSize = 11.sp)
                    if (groups.isEmpty()) Text("Use ⋮ on a preset to create one",Modifier.padding(16.dp))
                    for (title in groups) DropdownMenuItem(text = { Text(title) },onClick = { choose("#"+title) })
                }
            }
            Text(results.size.toString(),color = ash)
            Box {
                IconButton(onClick = { popup = "sort" },enabled = lib.filter != "Recents") {
                    Icon(Icons.Default.Sort,"Sort",tint = ash)
                }
                DropdownMenu(expanded = popup == "sort",onDismissRequest = { popup = "" }, containerColor = tile) {
                    for (order in listOf("Name","Author","Newest")) DropdownMenuItem(
                        text = { Text(if (order == "Newest") "Import date" else order) },
                        onClick = { lib.sort = order; lib.settings(); popup = "" })
                }
            }
            TextButton(onClick = { selected = if (selected.isEmpty()) results.map { it.id }.toSet() else emptySet() }) {
                Text(if (selected.isEmpty()) "Select all" else "Clear")
            }
        }
        if (lib.busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (lib.report.isNotBlank()) Row(Modifier.fillMaxWidth().clip(rounded).background(tile),
            verticalAlignment = Alignment.CenterVertically) {
            Text(lib.report,Modifier.weight(1f).padding(10.dp),color = Color.White,fontSize = 12.sp,maxLines = 5)
            IconButton(onClick = { lib.report = "" }) { Icon(Icons.Default.Close,"Dismiss",tint = ash) }
        }
        if (results.isEmpty()) Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            Text(if (lib.filter == "Imported" && query.isEmpty()) "Choose a preset, ZIP or folder to get started."
                else "No matching presets",color = ash)
        } else LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            items(results,key = { it.id }) { item ->
                val active = item.id == lib.current.id
                Row(Modifier.fillMaxWidth().clip(rounded).background(if (active) tile else Color.Transparent)
                    .clickable {
                        if (selected.isNotEmpty()) toggle(item.id)
                        else { lib.select(item); close() }
                    }.padding(vertical = 6.dp),verticalAlignment = Alignment.CenterVertically) {
                    if (selected.isNotEmpty()) Checkbox(item.id in selected,{ toggle(item.id) })
                    else Icon(modeIcon(item.mode),null,Modifier.padding(12.dp),tint = if (active) mint else ash)
                    Column(Modifier.weight(1f)) {
                        Text(item.name,color = if (active) mint else Color.White, maxLines = 2,overflow = TextOverflow.Ellipsis)
                        Text(item.category +
                            (if (active) " · Playing" else ""),color = ash,fontSize = 12.sp)
                        if (item.author.isNotBlank() && !item.name.startsWith(item.author)) Text(item.author,color = ash,fontSize = 12.sp)
                        if (item.failed || item.textures.isNotBlank()) Text(
                            if (item.failed) "Load failed · Tap to retry" else "Check textures · "+item.textures,
                            color = Color(0xFFFFBE86),fontSize = 12.sp,maxLines = 2)
                    }
                    IconButton(onClick = { lib.favourite(item) }) {
                        Icon(if (item.favourite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                            "Favourite",tint = if (item.favourite) mint else ash)
                    }
                    Box {
                        IconButton(onClick = { popup = item.id }) { Icon(Icons.Default.MoreVert,"Options",tint = ash) }
                        DropdownMenu(expanded = popup == item.id,onDismissRequest = { popup = "" }, containerColor = tile) {
                            DropdownMenuItem(text = { Text("Select") },onClick = { toggle(item.id); popup = "" })
                            DropdownMenuItem(text = { Text("Add to collection") },onClick = { action(item,"Collection") })
                            if (item.file != null) DropdownMenuItem(text = { Text("Rename") },onClick = { action(item,"Rename") })
                            if (item.mode == VizMode.REFLECTIONS) {
                                DropdownMenuItem(text = { Text("Export preset") },onClick = { popup = ""; export(item) })
                                DropdownMenuItem(text = { Text("Share") },onClick = { popup = ""; lib.export(item) })
                            }
                            if (item.file != null) DropdownMenuItem(text = { Text("Delete") },enabled = !lib.busy,
                                onClick = { action(item,"Delete") })
                        }
                    }
                }
            }
        }
        HorizontalDivider(color = tile)
        if (selected.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                verticalAlignment = Alignment.CenterVertically) {
                Text(selected.size.toString()+" selected",color = mint)
                TextButton(onClick = { text = ""; edit = "Collection" }) { Text("Add to…") }
                if (lib.filter.startsWith("#")) TextButton(onClick = {
                    lib.group(selected,lib.filter.drop(1),true)
                    selected = emptySet()
                }) { Text("Remove from collection") }
                if (selectedItems.any { it.file != null }) TextButton(enabled = !lib.busy,
                    onClick = { edit = "Delete" }) { Text("Delete imports",color = Color(0xFFFF9589)) }
            }
        } else {
            Box(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                Button(modifier = Modifier.align(Alignment.CenterEnd), enabled = results.any { !it.failed }, onClick = {
                    val playable = results.filterNot { it.failed }
                    lib.select(if (lib.shuffle) playable.random() else playable.first())
                    close()
                }) { Text("Play",maxLines = 1) }
            }
        }
    }

    if (edit.isNotEmpty()) {
        val count = selectedItems.count { it.file != null }
        fun dismiss() { edit = ""; selected = emptySet() }
        AlertDialog(onDismissRequest = { dismiss() }, containerColor = tile,
            title = { Text(when(edit) {
                "Delete" -> "Delete $count imported presets?"
                "Rename" -> "Rename preset"
                else -> "Add to collection"
            }) },
            text = {
                if (edit == "Delete") Text("Only the copies stored in Lumen will be deleted. Original files and built-in presets stay intact.")
                else Column {
                    OutlinedTextField(text,{ text = it.take(100) },singleLine = true,
                        label = { Text(if (edit == "Rename") "Preset name" else "New collection name") })
                    if (edit == "Collection") LazyColumn(Modifier.heightIn(max = 200.dp)) {
                        items(groups) { title ->
                            TextButton(onClick = { lib.group(selected,title); dismiss() }) { Text(title) }
                        }
                    }
                }
            },
            dismissButton = { TextButton(onClick = { dismiss() }) { Text("Cancel") } },
            confirmButton = {
                TextButton(enabled = if (edit == "Delete") !lib.busy else text.isNotBlank(),onClick = {
                    when(edit) {
                        "Delete" -> lib.delete(selected)
                        "Rename" -> lib.rename(selectedItems.first(),text)
                        else -> lib.group(selected,text.trim())
                    }
                    dismiss()
                }) { Text(if (edit == "Delete") "Delete" else "Save") }
            })
    }
}


@Composable
internal fun PresetPlaybackSettings(lib: PresetLibrary) {
    var flash by remember { mutableStateOf(false) }
    LaunchedEffect(flash, lib.seconds) {
        if (flash) { delay(950); flash = false }
    }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly,
        verticalAlignment = Alignment.CenterVertically) {
        IconToggleButton(checked = lib.shuffle, onCheckedChange = { lib.shuffle = it; lib.settings() }) {
            Icon(Icons.Default.Shuffle, "Shuffle", tint = if (lib.shuffle) mint else ash)
        }
        IconToggleButton(checked = lib.rotation, onCheckedChange = { lib.rotation = it; lib.settings() }) {
            Icon(Icons.Default.Repeat, "Automatic rotation", tint = if (lib.rotation) mint else ash)
        }
        IconButton(onClick = { lib.cycleTimer(); flash = true }) {
            Icon(Icons.Default.Timer, "Timer ${lib.seconds}s", tint = if (lib.seconds > 0) mint else ash)
        }
        IconToggleButton(checked = lib.locked, onCheckedChange = { lib.locked = it; lib.settings() }) {
            Icon(if (lib.locked) Icons.Default.Lock else Icons.Default.LockOpen, "Preset lock", tint = if (lib.locked) mint else ash)
        }
    }
    if (flash) Text(if (lib.seconds == 0) "Timer off" else "${lib.seconds}s", color = mint, fontSize = 12.sp)
}
