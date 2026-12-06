package app.orcadroid

import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.lifecycle.lifecycleScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale
import kotlin.math.PI

class MainActivity : ComponentActivity() {
    private lateinit var view: ModelView
    private lateinit var scene: Scene

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Native.init(filesDir.absolutePath, cacheDir.absolutePath, File(filesDir, "resources").absolutePath)
        val renderer = ModelRenderer()
        scene = Scene(renderer) { if (::view.isInitialized) view.requestRender() }
        view = ModelView(this, scene)
        setContent { MaterialTheme { PrepareScreen() } }
        startup = lifecycleScope.launch {
            busy = true
            status = "Preparing printer profiles…"
            val ok = withContext(Dispatchers.Default) {
                runCatching { unpackProfiles(this@MainActivity); restorePresets() }
                    .onFailure { status = "Profiles failed: ${it.message}" }.isSuccess
            }
            if (ok) status = if (presetNames[Native.PRINTER] == null) "Pick a printer, then open a model." else "Open an STL, OBJ or 3MF file."
            refreshPresets()
            busy = false
        }
        // Debug builds only: `am start --es model <path in app storage>` loads a model without the picker (for adb testing).
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        intent.getStringExtra("model")?.takeIf { debuggable }?.let { path -> load { File(path) } }
    }

    private lateinit var startup: Job
    private val prefs by lazy { getSharedPreferences("presets", MODE_PRIVATE) }
    /** Selected printer, filament and process names, by Native.PRINTER/FILAMENT/PROCESS; null before a printer is chosen. */
    private var presetNames by mutableStateOf(arrayOfNulls<String>(3))
    private var picker by mutableStateOf<Picker?>(null)

    /** A list to choose from; [onPick] runs on the main thread. */
    private class Picker(val title: String, val rows: List<PickRow>, val onCancel: () -> Unit = {}, val onPick: (String) -> Unit)

    /** One choice: drill-down labels (last one shown at the deepest level) and the value it picks. */
    private data class PickRow(val path: List<String>, val value: String)

    private fun flatRows(values: Array<String>) = values.map { PickRow(listOf(it), it) }

    /** Printers: model, then nozzle. Filaments: brand, material, profile. Processes: one list. */
    private fun presetRows(type: Int) = Native.presetRows(type).map { row ->
        val (name, group, sub) = row.split('\t')
        when (type) {
            Native.PRINTER -> PickRow(listOf(group, sub), name)
            Native.FILAMENT -> PickRow(listOf(group, sub, name), name)
            else -> PickRow(listOf(name), name)
        }
    }

    private val presetKeys = listOf("printer", "filament", "process")

    /** Scene revision the G-code in cache/plate.gcode was sliced from; -1 for none. */
    private var slicedRevision by mutableStateOf(-1)
    private var modelName = "plate"
    private var sendDialog by mutableStateOf(false)
    private var connectionDialog by mutableStateOf(false)
    private val gcodeFile get() = File(cacheDir, "plate.gcode")

    private fun moonraker() = Moonraker(prefs.getString("moonraker_url", "")!!, prefs.getString("moonraker_key", "")!!)

    private fun send(print: Boolean) {
        busy = true
        status = "Uploading…"
        val name = "$modelName.gcode"
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching { moonraker().upload(gcodeFile, name, print) }
                    .fold({ if (print) "Printing $it" else "Uploaded $it" }, { "Upload failed: ${it.message}" })
            }
            busy = false
        }
    }

    /** Re-selects the saved vendor and presets (worker thread). */
    private fun restorePresets() {
        val vendor = prefs.getString("vendor", null) ?: return
        val printer = prefs.getString("printer", null) ?: return
        Native.loadVendor(vendor)
        Native.selectPreset(Native.PRINTER, printer)
        for (t in listOf(Native.PROCESS, Native.FILAMENT)) prefs.getString(presetKeys[t], null)?.let { Native.selectPreset(t, it) }
    }

    /** Reads the native selection into the UI and the saved preferences, and the bed into the viewer. */
    private fun refreshPresets() {
        val vendor = prefs.getString("vendor", null)
        presetNames = Array(3) { t -> if (vendor == null) null else Native.presetNames(t).firstOrNull() }
        prefs.edit().apply { presetNames.forEachIndexed { t, n -> putString(presetKeys[t], n) } }.apply()
        scene.changed()
        scene.refreshBed()
    }

    private fun pickPrinter() {
        picker = Picker("Printer maker", flatRows(Native.listVendors())) { vendor ->
            busy = true
            status = "Loading $vendor profiles…"
            lifecycleScope.launch {
                val printers = withContext(Dispatchers.Default) { runCatching { Native.loadVendor(vendor) } }
                busy = false
                printers.onFailure { status = "Failed: ${it.message}"; restoreAfterCancel() }
                printers.onSuccess {
                    status = ""
                    picker = Picker(vendor, presetRows(Native.PRINTER), onCancel = ::restoreAfterCancel) { printer ->
                        Native.selectPreset(Native.PRINTER, printer)
                        prefs.edit().putString("vendor", vendor).putString("printer", printer).apply()
                        refreshPresets()
                    }
                }
            }
        }
    }

    /** Loading a vendor replaced the native profiles: put the saved selection back. */
    private fun restoreAfterCancel() {
        busy = true
        lifecycleScope.launch {
            withContext(Dispatchers.Default) { runCatching { restorePresets() } }
            refreshPresets()
            busy = false
        }
    }

    private fun pickPreset(type: Int, title: String) {
        picker = Picker(title, presetRows(type)) { name ->
            Native.selectPreset(type, name)
            refreshPresets()
        }
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { view.onPause(); super.onPause() }

    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)

    private fun load(file: () -> File) {
        busy = true
        status = "Loading…"
        lifecycleScope.launch {
            startup.join() // the printer's bed decides where the model lands
            busy = true
            status = withContext(Dispatchers.Default) {
                runCatching {
                    val model = file()
                    modelName = model.nameWithoutExtension.ifBlank { "plate" }
                    "${model.name}: ${Native.loadModel(model.path)} object(s)"
                }.getOrElse { "Failed: ${it.message}" }
            }
            scene.reload()
            busy = false
        }
    }

    private fun slice() {
        busy = true
        status = "Slicing…"
        val revision = scene.revision
        lifecycleScope.launch {
            val result = withContext(Dispatchers.Default) {
                runCatching { "Sliced: ${Native.slice(gcodeFile.path)}, ${gcodeFile.length() / 1024} KB" }
            }
            status = result.getOrElse { "Failed: ${it.message}" }
            slicedRevision = if (result.isSuccess) revision else -1
            busy = false
        }
    }

    @Composable
    private fun PrepareScreen() {
        val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) load { copyToCache(uri) }
        }

        Box(Modifier.fillMaxSize()) {
            AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
            Column(Modifier.safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = !busy, onClick = { openDocument.launch(arrayOf("*/*")) }) { Text("Open") }
                    val printer = presetNames[Native.PRINTER] != null
                    Button(enabled = !busy && printer && scene.objectCount > 0, onClick = ::slice) { Text("Slice") }
                    Button(enabled = !busy && slicedRevision == scene.revision, onClick = {
                        if (prefs.getString("moonraker_url", "").isNullOrBlank()) connectionDialog = true else sendDialog = true
                    }) { Text("Send") }
                }
                PresetRow("Printer", presetNames[Native.PRINTER] ?: "Choose…", !busy, ::pickPrinter)
                presetNames[Native.FILAMENT]?.let { PresetRow("Filament", it, !busy) { pickPreset(Native.FILAMENT, "Filament") } }
                presetNames[Native.PROCESS]?.let { PresetRow("Process", it, !busy) { pickPreset(Native.PROCESS, "Process") } }
                if (status.isNotEmpty()) Text(status, style = MaterialTheme.typography.bodyMedium)
            }
            this@MainActivity.picker?.let { PickerDialog(it) }
            if (sendDialog) SendDialog()
            if (connectionDialog) ConnectionDialog()
            scene.pose?.let { pose ->
                ObjectPanel(pose, Modifier.align(Alignment.BottomCenter).safeDrawingPadding().padding(12.dp))
            }
        }
    }

    @Composable
    private fun PresetRow(label: String, value: String, enabled: Boolean, onClick: () -> Unit) {
        TextButton(onClick = onClick, enabled = enabled, contentPadding = androidx.compose.foundation.layout.PaddingValues(0.dp)) {
            Text("$label: $value", maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    /** Confirms what goes where: starting a print moves a real machine. */
    @Composable
    private fun SendDialog() {
        val close = { sendDialog = false }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = close,
            title = { Text("Send to Klipper") },
            text = { Text("$modelName.gcode → ${prefs.getString("moonraker_url", "")}") },
            confirmButton = { TextButton(onClick = { close(); send(print = true) }) { Text("Upload and print") } },
            dismissButton = {
                Row {
                    TextButton(onClick = { close(); connectionDialog = true }) { Text("Connection") }
                    TextButton(onClick = { close(); send(print = false) }) { Text("Upload only") }
                }
            },
        )
    }

    /** Moonraker address and optional API key, with a reachability test. */
    @Composable
    private fun ConnectionDialog() {
        var url by remember { mutableStateOf(prefs.getString("moonraker_url", "")!!) }
        var key by remember { mutableStateOf(prefs.getString("moonraker_key", "")!!) }
        var result by remember { mutableStateOf("") }
        val close = { connectionDialog = false }
        androidx.compose.material3.AlertDialog(
            onDismissRequest = close,
            title = { Text("Klipper (Moonraker)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(url, { url = it }, label = { Text("Address, e.g. 192.168.1.50:7125") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                    // shortcut: key kept in app-private prefs (sandboxed, not encrypted); use Keystore if keys get stricter scope.
                    OutlinedTextField(key, { key = it }, label = { Text("API key (optional)") }, singleLine = true)
                    TextButton(onClick = {
                        result = "Testing…"
                        lifecycleScope.launch {
                            result = withContext(Dispatchers.IO) {
                                runCatching { "Klipper ${Moonraker(url, key).info()}" }.getOrElse { "Failed: ${it.message}" }
                            }
                        }
                    }) { Text("Test") }
                    if (result.isNotEmpty()) Text(result)
                }
            },
            confirmButton = {
                TextButton(enabled = url.isNotBlank(), onClick = {
                    prefs.edit().putString("moonraker_url", url.trim()).putString("moonraker_key", key.trim()).apply()
                    close()
                    if (slicedRevision == scene.revision) sendDialog = true
                }) { Text("Save") }
            },
            dismissButton = { TextButton(onClick = close) { Text("Cancel") } },
        )
    }

    /** Drill-down list (maker > model > nozzle, brand > material > profile); levels with one choice are skipped. Search finds profiles at any level. */
    @Composable
    private fun PickerDialog(p: Picker) {
        var query by remember(p) { mutableStateOf("") }
        var chosen by remember(p) { mutableStateOf(listOf<String>()) }
        val dismiss = { picker = null; p.onCancel() }
        val depth = p.rows.maxOf { it.path.size }
        // Follow single-choice levels down so nobody taps through a one-item list.
        var path = chosen
        fun options(prefix: List<String>) = p.rows.filter { it.path.take(prefix.size) == prefix }
            .map { it.path[prefix.size] }.distinct()
            .sortedWith(compareBy<String> { it != "Generic" }.thenBy(String.CASE_INSENSITIVE_ORDER) { it }) // Generic: the usual pick
        while (path.size < depth - 1 && options(path).size == 1) path = path + options(path).single()
        Dialog(onDismissRequest = dismiss) {
            Card {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text((listOf(p.title) + path).joinToString(" › "), style = MaterialTheme.typography.titleMedium)
                    OutlinedTextField(query, { query = it }, label = { Text("Search") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    val q = query.trim()
                    // (label, row to pick or null to go one level deeper)
                    val entries: List<Pair<String, PickRow?>> = if (q.isNotEmpty())
                        p.rows.filter { it.value.contains(q, true) || it.path.any { l -> l.contains(q, true) } }
                            .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.value }).map { it.value to it }
                    else options(path).map { label ->
                        label to if (path.size == depth - 1) p.rows.first { it.path == path + label } else null
                    }
                    LazyColumn(Modifier.heightIn(max = 480.dp)) {
                        items(entries) { (label, row) ->
                            TextButton(onClick = {
                                if (row != null) { picker = null; p.onPick(row.value) } else chosen = path + label
                            }, modifier = Modifier.fillMaxWidth()) {
                                Text(if (row == null) "$label  ›" else label, modifier = Modifier.fillMaxWidth())
                            }
                        }
                    }
                    Row(Modifier.align(Alignment.End)) {
                        if (chosen.isNotEmpty() && q.isEmpty()) TextButton(onClick = {
                            // Back past levels that were skipped automatically.
                            var back = chosen.dropLast(1)
                            while (back.isNotEmpty() && options(back.dropLast(1)).size == 1) back = back.dropLast(1)
                            chosen = back
                        }) { Text("Back") }
                        TextButton(onClick = dismiss) { Text("Cancel") }
                    }
                }
            }
        }
    }

    /** Exact values and actions for the selected object (Orca's gizmo fields + right-click menu). */
    @Composable
    private fun ObjectPanel(pose: Pose, modifier: Modifier) {
        val deg = (180 / PI).toFloat()
        Card(modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("X mm", pose.x, Modifier.weight(1f)) { scene.applyPose(pose.copy(x = it)) }
                    NumField("Y mm", pose.y, Modifier.weight(1f)) { scene.applyPose(pose.copy(y = it)) }
                    NumField("Rot Z°", pose.rz * deg, Modifier.weight(1f)) { scene.applyPose(pose.copy(rz = it / deg)) }
                    NumField("Scale %", pose.scale * 100, Modifier.weight(1f)) {
                        if (it > 0f) scene.applyPose(pose.copy(scale = it / 100))
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    val quarter = (PI / 2).toFloat()
                    OutlinedButton(onClick = { scene.applyPose(pose.copy(rx = pose.rx + quarter)) }) { Text("X+90°") }
                    OutlinedButton(onClick = { scene.applyPose(pose.copy(ry = pose.ry + quarter)) }) { Text("Y+90°") }
                    OutlinedButton(onClick = { scene.duplicateSelected() }) { Text("Copy") }
                    OutlinedButton(onClick = { scene.deleteSelected() }) { Text("Delete") }
                }
            }
        }
    }

    /** Number field that commits on the keyboard's Done action; shows the live value otherwise. */
    @Composable
    private fun NumField(label: String, value: Float, modifier: Modifier, onCommit: (Float) -> Unit) {
        val shown = String.format(Locale.US, "%.1f", value)
        var text by remember(shown) { mutableStateOf(shown) }
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            label = { Text(label) },
            singleLine = true,
            modifier = modifier,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { text.replace(',', '.').toFloatOrNull()?.let(onCommit) }),
        )
    }

    /** libslic3r needs a real path with the original extension: copy the picked document into the cache. */
    private fun copyToCache(uri: Uri): File {
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        } ?: "model.stl"
        val file = File(cacheDir, File(name).name) // File(name).name drops any path in a hostile display name
        contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }
}
