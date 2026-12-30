package com.lumen.viz.ui

import com.lumen.viz.diagnostics.LumenCapture
import android.app.Application
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.DocumentsContract.Document
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.compose.runtime.*
import androidx.core.content.FileProvider
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.lumen.viz.model.VizMode
import com.lumen.viz.diagnostics.DiagnosticsSession
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val presetCategories = listOf("All", "Lumen", "Lumen 3D", "Milk", "Vulkan", "Imported", "Favourites", "Recents")

internal data class Entry(
    val id: String, val name: String, val mode: VizMode, val file: File? = null,
    val added: Long = 0, val textures: String = "", val author: String = "", val favourite: Boolean = false,
    val played: Long = 0, val failed: Boolean = false, val groups: Set<String> = emptySet(),
    val asset: String? = if (mode == VizMode.REFLECTIONS && file == null) "reflections-on-black-tiles.milk" else null
) {
    val category get() = when {
        file != null -> "Imported"
        mode == VizMode.REFLECTIONS -> "Milk"
        mode.usesVulkanRenderer -> "Vulkan"
        mode.usesVeloRenderer -> "Lumen 3D"
        else -> "Lumen"
    }

    val engine get() = when {
        mode == VizMode.REFLECTIONS -> "MilkDrop"
        mode.usesVulkanRenderer -> "Vulkan"
        mode.usesVeloRenderer -> "Velo"
        else -> "Lumen"
    }
}

internal class PresetLibrary(private val app: Application) : AndroidViewModel(app) {
    private val prefs = app.getSharedPreferences("preset-library", 0)
    private val dir = File(app.filesDir, "milk")
    private val stock = VizMode.entries.filter { it.isEnabled }.map { Entry(it.name, it.label, it) } + listOf(
        Entry("MILK_A_MATTER_OF_TASTE", "A Matter Of Taste", VizMode.REFLECTIONS, asset = "milk_a_matter_of_taste.milk"),
        Entry("MILK_AIRHANDLER_KALI_MIX", "Airhandler (Kali Mix)", VizMode.REFLECTIONS, asset = "milk_airhandler_kali_mix.milk"),
        Entry("MILK_CONFETTI_KALEIDOSCOPE_MIX", "Confetti (Kaleidoscope Mix)", VizMode.REFLECTIONS, asset = "milk_confetti_kaleidoscope_mix.milk"),
        Entry("MILK_FURIOUS_SPIRALS_BLUR_AND_GLOW_MIX", "Furious Spirals (Blur and Glow Mix)", VizMode.REFLECTIONS, asset = "milk_furious_spirals_blur_and_glow_mix.milk"),
        Entry("MILK_GEISS_KALEIDOSCOPE_1", "Geiss - Kaleidoscope 1", VizMode.REFLECTIONS, asset = "milk_geiss_kaleidoscope_1.milk"),
        Entry("MILK_HIGH_ENERGY", "High Energy", VizMode.REFLECTIONS, asset = "milk_high_energy.milk"),
        Entry("MILK_HYPERION_LSB_MIX", "Hyperion (LSB mix)", VizMode.REFLECTIONS, asset = "milk_hyperion_lsb_mix.milk"),
        Entry("MILK_HYPERSPACE_FROZEN_RAPTURE_MIX", "Hyperspace (Frozen Rapture Mix)", VizMode.REFLECTIONS, asset = "milk_hyperspace_frozen_rapture_mix.milk"),
        Entry("MILK_HYPERSPACE_HYPER_SPEED_MIX", "Hyperspace (Hyper Speed Mix)", VizMode.REFLECTIONS, asset = "milk_hyperspace_hyper_speed_mix.milk"),
        Entry("MILK_HYPERSPACE_ORIGINAL", "Hyperspace (Original)", VizMode.REFLECTIONS, asset = "milk_hyperspace_original.milk"),
        Entry("MILK_HYPERSPACE_KALEIDOSCOPE", "Hyperspace - kaleidoscope", VizMode.REFLECTIONS, asset = "milk_hyperspace_kaleidoscope.milk"),
        Entry("MILK_LUMEN_LIGHTS", "Lumen Lights", VizMode.REFLECTIONS, asset = "milk_lumen_lights.milk"),
        Entry("MILK_MODERN_TWIST", "Modern Twist", VizMode.REFLECTIONS, asset = "milk_modern_twist.milk"),
        Entry("MILK_SMOOTH_HYPNOTIC", "Smooth Hypnotic", VizMode.REFLECTIONS, asset = "milk_smooth_hypnotic.milk"),
        Entry("MILK_TILING_HYPERION_MIX", "Tiling (Hyperion Mix)", VizMode.REFLECTIONS, asset = "milk_tiling_hyperion_mix.milk"),
        Entry("MILK_NEON_CATHEDRAL_TUNNEL", "Neon Cathedral Tunnel", VizMode.REFLECTIONS, asset = "milk_neon_cathedral_tunnel.milk"),
        Entry("MILK_BRUTALIST_LASER_LATTICE", "Brutalist Laser Lattice", VizMode.REFLECTIONS, asset = "milk_brutalist_laser_lattice.milk"),
        Entry("MILK_HARMONIC_MANDALA_KALEIDOSCOPE", "Harmonic Mandala Kaleidoscope", VizMode.REFLECTIONS, asset = "milk_harmonic_mandala_kaleidoscope.milk"),
        Entry("MILK_SOLAR_LIQUID_ABYSS", "Solar Liquid Abyss", VizMode.REFLECTIONS, asset = "milk_solar_liquid_abyss.milk"),
        Entry("MILK_AURORA_MAGNETIC_FIELD", "Aurora Magnetic Field", VizMode.REFLECTIONS, asset = "milk_aurora_magnetic_field.milk"),
        Entry("MILK_OBSIDIAN_INK_AND_GOLD", "Obsidian Ink and Gold", VizMode.REFLECTIONS, asset = "milk_obsidian_ink_and_gold.milk"),
    )
    private fun metadata(item: Entry) = item.copy(
        favourite = prefs.getBoolean("fav."+item.id, false),
        played = prefs.getLong("time."+item.id, 0),
        failed = prefs.getBoolean("bad."+item.id, false),
        groups = prefs.getStringSet("groups."+item.id, emptySet()).orEmpty()
    )
    var entries by mutableStateOf(stock.map(::metadata))
        private set
    var current by mutableStateOf(entries.first { it.mode == VizMode.BARS })
        private set
    private var good = current
    var open by mutableStateOf(false)
    var busy by mutableStateOf(false)
    var report by mutableStateOf("")
    var filter by mutableStateOf(when (val saved = prefs.getString("filter", "All").orEmpty()) {
        "Velo" -> "Lumen 3D"
        "MilkDrop" -> "Milk"
        "Recent" -> "Recents"
        else -> if (saved in presetCategories || saved.startsWith("#")) saved else "All"
    })
    var sort by mutableStateOf(prefs.getString("sort","Name") ?: "Name")
    var shuffle by mutableStateOf(prefs.getBoolean("shuffle",false))
    var locked by mutableStateOf(prefs.getBoolean("locked", false))
    var rotation by mutableStateOf(prefs.getBoolean("rotation", true))
    private val intervals = listOf(0, 5, 15, 20, 30, 40, 60)
    var seconds by mutableIntStateOf(prefs.getInt("seconds", 0).takeIf { it in intervals } ?: 0)
        private set

    fun cycleTimer() {
        seconds = intervals[(intervals.indexOf(seconds) + 1) % intervals.size]
        settings()
    }

    var ready by mutableStateOf(false)

    init {
        viewModelScope.launch {
            val saved = withContext(Dispatchers.IO) {
                dir.mkdirs()
                dir.listFiles().orEmpty().filter { it.name.matches(Regex("[a-f0-9]{64}[.]milk")) }.map { f ->
                    val id = f.nameWithoutExtension
                    metadata(Entry(id, prefs.getString("name."+id,null) ?: "Recovered preset",
                        VizMode.REFLECTIONS, f, f.lastModified(), prefs.getString("tex."+id,"").orEmpty(),
                        prefs.getString("author."+id,"").orEmpty()))
                }
            }
            entries = entries + saved
            // A manually selected import must load successfully before being remembered.
            val previous = entries.find { it.id == prefs.getString("last",null) && !it.failed }
            if (previous != null) {
                current = previous
                if (previous.file == null && previous.mode != VizMode.REFLECTIONS) good = previous
                else prefs.edit().remove("last").apply()
            }
            ready = true
        }
    }

    fun settings() {
        LumenCapture.event("library_settings", mapOf(
            "category" to if (filter.startsWith("#")) "collection" else filter,
            "sort_order" to sort, "shuffle" to shuffle.toString(), "interval_s" to seconds))
        prefs.edit().putString("filter",filter).putString("sort",sort)
            .putBoolean("locked",locked).putBoolean("rotation",rotation).putBoolean("shuffle",shuffle).putInt("seconds",seconds).apply()
    }

    private fun replace(e: Entry) {
        entries = entries.map { if (it.id == e.id) e else it }
        if (current.id == e.id) current = e
        if (good.id == e.id) good = e
    }

    fun favourite(e: Entry) {
        LumenCapture.event("preset_favourite", mapOf("category" to e.category, "enabled" to (!e.favourite).toString()))
        prefs.edit().putBoolean("fav."+e.id,!e.favourite).apply()
        replace(e.copy(favourite = !e.favourite))
    }

    fun rename(e: Entry, name: String) {
        if (e.file == null || name.isBlank()) return
        LumenCapture.event("preset_renamed")
        prefs.edit().putString("name."+e.id,name.trim()).apply()
        replace(e.copy(name = name.trim()))
    }

    fun group(ids: Set<String>, title: String, remove: Boolean = false) {
        LumenCapture.event("collection_changed", mapOf("count" to ids.size,
            "action" to if (remove) "remove" else "add"))
        val editor = prefs.edit()
        fun update(e: Entry): Entry {
            if (e.id !in ids) return e
            val groups = if (remove) e.groups - title else e.groups + title
            editor.putStringSet("groups."+e.id,groups)
            return e.copy(groups = groups)
        }
        entries = entries.map(::update)
        current = entries.first { it.id == current.id }
        good = entries.first { it.id == good.id }
        editor.apply()
        resetEmptyGroup()
    }

    private fun resetEmptyGroup() {
        if (filter.startsWith("#") && entries.none { filter.drop(1) in it.groups }) {
            filter = "All"
            settings()
        }
    }

    fun select(e: Entry) {
        if (!e.mode.isEnabled) return
        if (e.id != current.id) {
            current = e
            DiagnosticsSession.event("preset_changed", mapOf(
                "preset" to if (e.file == null) e.id else "IMPORTED_MILK",
                "renderer" to e.engine))
        }
        if (e.file == null && e.mode != VizMode.REFLECTIONS) loaded(e.id, false)

    }

    fun loaded(id: String, failed: Boolean) {
        if (id != current.id) return
        LumenCapture.event("milk_load", mapOf(
            "origin" to if (current.file == null) "bundled" else "imported",
            "status" to if (failed) "failed" else "loaded",
            "texture_refs" to current.textures.isNotBlank().toString()
        ), failure = failed)
        val item = current.copy(failed = failed,
            played = if (failed) current.played else System.currentTimeMillis())
        prefs.edit().putBoolean("bad."+id,failed).putLong("time."+id,item.played).apply()
        replace(item)
        if (failed) {
            LumenCapture.event("preset_recovery", mapOf("fallback" to
                if (good.id == id) "Lumen" else good.category), warning = true)
            toast("Couldn’t load "+item.name+". Skipped in rotation.")
            current = if (good.id == id) entries.first { it.mode == VizMode.BARS } else good
        } else {
            good = item
            prefs.edit().putString("last",id).apply()
        }
    }

    fun matches(item: Entry, category: String): Boolean = when (category) {
        "All" -> true
        "Favourites" -> item.favourite
        "Recents" -> item.played > 0
        else -> if (category.startsWith("#")) category.drop(1) in item.groups
                else item.category == category
    }

    fun list(): List<Entry> {
        val subset = entries.filter { matches(it, filter) }
        return when {
            filter == "Recents" -> subset.sortedByDescending { it.played }
            sort == "Newest" -> subset.sortedByDescending { it.added }
            sort == "Author" -> subset.sortedWith(compareBy<Entry> { it.author.isBlank() }.thenBy { it.author.lowercase() }.thenBy { it.name.lowercase() })
            else -> subset.sortedBy { it.name.lowercase() }
        }
    }

    fun step(delta: Int, automatic: Boolean = false) {
        if (locked || (automatic && !rotation)) return
        val queue = list().filter { !it.failed && it.mode.isEnabled }
        if (queue.isEmpty()) return
        val index = queue.indexOfFirst { it.id == current.id }
        val target = when {
            shuffle -> queue.random()
            index < 0 -> if (delta > 0) queue.first() else queue.last()
            else -> queue[(index + delta + queue.size) % queue.size]
        }
        LumenCapture.event("rotation_step", mapOf(
            "trigger" to if (automatic) "timer" else if (delta < 0) "previous" else "next",
            "queue_size" to queue.size, "shuffle" to shuffle.toString()))
        select(target)
    }

    private fun toast(msg: String) = Toast.makeText(app,msg,Toast.LENGTH_SHORT).show()
    private val resolver get() = app.contentResolver

    private fun folder(root: Uri): List<Uri> {
        val result = mutableListOf<Uri>()
        val todo = ArrayDeque<String>()
        val seen = mutableSetOf<String>()
        todo.add(DocumentsContract.getTreeDocumentId(root))
        var count = 0
        while (todo.isNotEmpty()) {
            val parent = todo.removeFirst()
            if (!seen.add(parent)) continue
            val children = DocumentsContract.buildChildDocumentsUriUsingTree(root,parent)
            resolver.query(children,arrayOf(Document.COLUMN_DOCUMENT_ID, Document.COLUMN_MIME_TYPE,
                Document.COLUMN_DISPLAY_NAME),null,null,null)?.use { cursor ->
                while (cursor.moveToNext()) {
                    require(++count <= 20000) { "Folder too large" }
                    val id = cursor.getString(0)
                    if (cursor.getString(1) == Document.MIME_TYPE_DIR) todo.add(id)
                    else if (cursor.getString(2).orEmpty().endsWith(".milk",true)) {
                        result.add(DocumentsContract.buildDocumentUriUsingTree(root,id))
                        require(result.size <= 1000) { "Select up to 1,000 presets per import" }
                    }
                }
            }
        }
        return result
    }

    fun importFiles(files: List<Uri>, tree: Uri? = null) {
        if (busy || !ready || (files.isEmpty() && tree == null)) return
        busy = true
        report = ""
        viewModelScope.launch {
            val added = mutableListOf<Entry>()
            var duplicate = 0
            var rejected = 0
            val errors = mutableListOf<String>()
            try {
                withContext(Dispatchers.IO) {
                    val bundled = stock.mapNotNull { it.asset }.map { path ->
                        app.assets.open(path).use { MilkImport.id(it.readBytes()) }
                    }.toSet()
                    val uris = tree?.let(::folder) ?: files
                    require(uris.size <= 1000) { "Select up to 1,000 presets per import" }
                    var attempted = 0
                    var size = 0L
                    fun skip(name: String, e: Exception) {
                        rejected++
                        val reason = when (e) {
                            is java.util.zip.ZipException -> "Unreadable or encrypted ZIP"
                            is IllegalArgumentException -> e.message ?: "Invalid file"
                            else -> "Unable to read or save"
                        }
                        if (errors.size < 3) errors.add(name.take(50)+" · "+reason.take(80))
                    }
                    fun accept(name: String, read: () -> ByteArray) {
                        attempted++
                        try {
                            require(size <= 128L * MilkImport.LIMIT) { "Import exceeds 128 MiB" }
                            val bytes = read()
                            size += bytes.size
                            require(size <= 128L * MilkImport.LIMIT) { "Import exceeds 128 MiB" }
                            val tex = MilkImport.inspect(bytes)
                            val id = MilkImport.id(bytes)
                            val dest = File(dir,"$id.milk")
                            if (dest.exists() || id in bundled) { duplicate++; return }
                            val title = name.dropLast(5).trim().take(150).ifBlank { "Untitled" }
                            val temp = File.createTempFile("new",".tmp",dir)
                            try {
                                temp.writeBytes(bytes)
                                check(temp.renameTo(dest))
                            } finally { temp.delete() }
                            val author = title.substringBefore(" - ", "").trim()
                            prefs.edit().putString("name."+id,title).putString("tex."+id,tex)
                                .putString("author."+id,author).apply()
                            added.add(Entry(id,title,VizMode.REFLECTIONS,dest,dest.lastModified(),tex,author))
                        } catch (e: Exception) { skip(name,e) }
                    }
                    for (uri in uris) {
                        if (attempted >= 1000 || size > 128L * MilkImport.LIMIT) {
                            errors.add("Import limit reached. Choose a smaller batch.")
                            break
                        }
                        var name = "File"
                        try {
                            require(uri.scheme == "content")
                            name = resolver.query(uri,arrayOf(OpenableColumns.DISPLAY_NAME),null,null,null)
                                ?.use { if (it.moveToFirst()) it.getString(0) else null }.orEmpty()
                            require(com.lumen.viz.PickerTypes.preset(name)) { "Only .milk or .zip files are allowed" }
                            when {
                                name.endsWith(".zip",true) -> requireNotNull(resolver.openInputStream(uri)).use {
                                    MilkImport.archive(it,app.cacheDir,1000-attempted,::accept)
                                }
                                name.endsWith(".milk",true) -> accept(name) {
                                    requireNotNull(resolver.openInputStream(uri)).use(MilkImport::read)
                                }
                                else -> throw IllegalArgumentException("Choose a preset or ZIP")
                            }
                        } catch (e: Exception) { skip(name,e) }
                    }
                }
                entries = entries + added
                if (added.isNotEmpty()) { filter = "Imported"; settings() }
                report = (listOf(added.size.toString()+" imported · $duplicate duplicates · $rejected skipped") + errors).joinToString("\n")
            } catch (e: Exception) {
                rejected++
                report = e.message ?: "Import failed"
            } finally {
                busy = false
                LumenCapture.event("milk_import", mapOf(
                    "picker" to if (tree == null) "files" else "folder",
                    "added" to added.size.toString(), "duplicates" to duplicate.toString(),
                    "rejected" to rejected.toString(),
                    "texture_warnings" to added.count { it.textures.isNotBlank() }.toString()
                ), warning = rejected > 0)
            }
        }
    }

    fun delete(ids: Set<String>) {
        if (busy) return
        val targets = entries.filter { it.id in ids && it.file != null }
        if (current in targets) select(entries.first { it.mode == VizMode.BARS })
        else if (good in targets) good = entries.first { it.mode == VizMode.BARS }
        busy = true
        viewModelScope.launch {
            try {
                val removed = withContext(Dispatchers.IO) {
                    targets.filter { it.file!!.delete() }.map { it.id }.toSet()
                }
                val edit = prefs.edit()
                for (id in removed) for (key in listOf("name","tex","author","groups","bad","time","fav"))
                    edit.remove("$key.$id")
                edit.apply()
                entries = entries.filterNot { it.id in removed }
                LumenCapture.event("preset_deleted", mapOf("deleted" to removed.size,
                    "failed" to targets.size - removed.size), warning = targets.size != removed.size)
                resetEmptyGroup()
                report = removed.size.toString()+" deleted · "+(targets.size-removed.size)+" failed"
            } finally { busy = false }
        }
    }

    fun export(item: Entry, uri: Uri? = null) {
        if (item.mode != VizMode.REFLECTIONS) return
        viewModelScope.launch {
            try {
                val share = withContext(Dispatchers.IO) {
                    val input = item.file?.inputStream() ?: app.assets.open(requireNotNull(item.asset))
                    input.use { src ->
                        if (uri != null) {
                            requireNotNull(resolver.openOutputStream(uri,"wt")).use { src.copyTo(it) }
                            null
                        } else {
                            val folder = File(app.cacheDir,"shared-presets/"+item.id)
                            folder.mkdirs()
                            val safe = item.name.replace(Regex("""[^\p{L}\p{N} ._-]"""),"_").take(55)
                            val out = File(folder,"$safe.milk")
                            out.outputStream().use { src.copyTo(it) }
                            FileProvider.getUriForFile(app,app.packageName+".fileprovider",out)
                        }
                    }
                }
                if (share == null) toast("Preset exported")
                else {
                    val intent = Intent(Intent.ACTION_SEND).setType("application/octet-stream")
                        .putExtra(Intent.EXTRA_STREAM,share).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    app.startActivity(Intent.createChooser(intent,"Share preset").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                }
                LumenCapture.event(if (share == null) "preset_exported" else "preset_share_requested")
            } catch (_: Exception) {
                LumenCapture.event("preset_export_failed", failure = true)
                toast("Couldn’t export preset")
            }
        }
    }
}
