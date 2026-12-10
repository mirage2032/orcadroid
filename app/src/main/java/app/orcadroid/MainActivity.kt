package app.orcadroid

import androidx.compose.ui.graphics.asImageBitmap
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.size
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.height
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.foundation.horizontalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.ui.unit.sp
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class MainActivity : ComponentActivity() {
    private lateinit var view: ModelView
    private lateinit var scene: Scene
    private lateinit var startup: Job
    private val prefs by lazy { getSharedPreferences("presets", MODE_PRIVATE) }
    private val presets by lazy { Presets(prefs) }
    /** Saved / uploaded G-code name: the current plate's. */
    private val gcodeName get() = plateGcodeName(scene.currentPlate)
    /** The current plate's G-code: each plate keeps its own slice, as in Orca. */
    private val gcodeFile get() = File(cacheDir, "plate_${scene.currentPlate + 1}.gcode")
    /** Orca's name for plate [p]'s G-code (the printer's filename_format, from the slice). Plates that come out with
     *  the same name get "_plate_N", so saving or sending them all does not overwrite one with another. */
    private fun plateGcodeName(p: Int): String {
        val name = gcodeNames[p] ?: return "${modelName}_plate_${p + 1}.gcode"
        return if (slicedPlates.count { gcodeNames[it] == name } > 1) name.substringBeforeLast('.') + "_plate_${p + 1}." + name.substringAfterLast('.', "gcode") else name
    }
    private val gcodeNames = mutableMapOf<Int, String>()
    private fun plateGcodeFile(p: Int) = File(cacheDir, "plate_${p + 1}.gcode")
    /** Plates whose G-code is up to date with the model (Orca's "all sliced plates"). */
    private val slicedPlates get() = if (gcodeOnly) listOf(0) else validPlates.filter { it < scene.plateCount }.sorted()

    /** Selected printer, filament and process names, by Native.PRINTER/FILAMENT/PROCESS; null before a printer is chosen. */
    private var presetNames by mutableStateOf(arrayOfNulls<String>(3))
    /** Orca's filament list (filament 1 = presetNames[FILAMENT]). */
    private var filaments by mutableStateOf(listOf<Filament>())
    private var colourFor by mutableStateOf(-1)
    private var picker by mutableStateOf<Picker?>(null)
    private var status by mutableStateOf("")
    private var busy by mutableStateOf(false)
    /** Running slice: percent and Orca's step text; null when not slicing. */
    private var progress by mutableStateOf<Pair<Int, String>?>(null)
    /**
     * Plates whose kept slice is still their G-code (Native.plateSliced, checked once edits settle): as Orca, a change
     * on one plate leaves the others sliced. Send and Save check again before using a file.
     */
    private var validPlates by mutableStateOf(emptySet<Int>())
    /**
     * Plates whose G-code is out of date but whose toolpaths still hold (Native.plateToolpathsKept): a pause or filament
     * change since the slice. Preview keeps showing them with the new marks, as Orca's, until the plate is sliced again.
     */
    private var keptPlates by mutableStateOf(emptySet<Int>())
    /**
     * The edit state (model, settings, filaments) right after the last layer-slider change: while it holds, the plates
     * then kept stay kept. A filament change that adds a prime tower also redoes the skirt, as moving an object does,
     * so Print::apply alone cannot tell it from an edit that moves toolpaths.
     */
    private var keptState: Any? = null
    private fun editState(): Any = listOf(scene.revision, settingsRevision, filaments, scene.plateCount)
    /** Orca's preview-only mode after Open G-code: plate 1 shows the file's moves, until objects or a new project come. */
    private var gcodeOnly by mutableStateOf(false)
    private val plateSliced get() = scene.currentPlate in validPlates || (gcodeOnly && scene.currentPlate == 0)

    /** Null when [plates] are all still sliced, else the message to show instead of using their G-code. */
    private fun staleMessage(plates: List<Int>) = if (gcodeOnly) null else
        plates.firstOrNull { !Native.plateSliced(it) }?.let { "Plate ${it + 1} changed since it was sliced: slice it again" }

    /** Orca's Delete plate; the plates after it move up with their G-code files, as their slices do natively. */
    private fun deletePlate(p: Int) {
        val count = scene.plateCount
        runCatching { scene.deletePlate(p) }.onFailure { status = it.message.orEmpty(); return }
        plateGcodeFile(p).delete()
        for (k in p + 1 until count) plateGcodeFile(k).renameTo(plateGcodeFile(k - 1))
        val names = gcodeNames.toMap()
        gcodeNames.clear()
        names.forEach { (k, v) -> if (k < p) gcodeNames[k] = v else if (k > p) gcodeNames[k - 1] = v }
        validPlates = validPlates.filter { it != p }.map { if (it > p) it - 1 else it }.toSet()
        keptPlates = keptPlates.filter { it != p }.map { if (it > p) it - 1 else it }.toSet()
    }
    private var modelName = "plate"
    private var sendDialog by mutableStateOf(false)
    private var connectionDialog by mutableStateOf(false)
    // The selected printer preset's connection (readConnection): Moonraker address, API key, web page if set apart.
    private var moonrakerUrl by mutableStateOf("")
    private var moonrakerKey = ""
    private var printerWebUi by mutableStateOf("")
    /** Opens the system file picker; set by the composition (it owns the launcher). */
    private var openFile: () -> Unit = {}
    private var openProject: () -> Unit = {}
    private var openGcode: () -> Unit = {}
    private var replaceTarget = -1 to -1
    /** Orca's Replace with 3D file for volume vol of object obj: a file picker, then the mesh swap. */
    var replaceFile: (obj: Int, vol: Int) -> Unit = { _, _ -> }
        private set // Home's Open project: a project loads as one, without the question
    private var addFile: () -> Unit = {}
    private var saveAllFiles: () -> Unit = {}
    private var importConfigsFile: () -> Unit = {}
    private var importReport by mutableStateOf<String?>(null)
    private var exportConfigsFile: () -> Unit = {}
    private var saveProjectFile: () -> Unit = {}
    /** Exports every object (-1) or one as STL (or DRC), through the system's save dialog. */
    private var exportStlFile: (Int, Boolean) -> Unit = { _, _ -> }
    private var exportObjectFilesTo: (Boolean) -> Unit = {}
    private var stlObject = -1
    private var copied = -1 // object index remembered by Ctrl+C
    /** Prepare, Preview or Device (Orca's top tabs). */
    /** Orca's Preferences (File > Preferences…). */
    val appPrefs by lazy { AppPreferences(prefs) }
    private var preferencesDialog by mutableStateOf(false)
    private var graphics by mutableStateOf(Graphics())
    private var tab by mutableIntStateOf(TAB_HOME) // Orca's "Default page": Home, or Prepare (set in onCreate)
    // Orca's Collapse sidebar (Shift+Tab, or the button at the sidebar's edge): the 3D view takes the whole width.
    // Kept across runs, as Orca's app config keeps the collapsed sidebar.
    private var sidebarOpen by mutableStateOf(true)
    private fun toggleSidebar() { sidebarOpen = !sidebarOpen; prefs.edit().putBoolean("sidebar_open", sidebarOpen).apply() }
    /** Orca's Simple/Advanced/Expert mode (index into MODES). */
    private var mode by mutableIntStateOf(0)
    /** Bumped when presets are switched, so settings panels reload their values. */
    private var settingsRevision by mutableIntStateOf(0)
    /** Settings changed from the saved preset, per type (Orca shows "(modified)"). */
    private var dirty by mutableStateOf(IntArray(3))
    /** Preset type whose settings are open full screen (printer or filament), or -1. */
    private var settingsDialog by mutableIntStateOf(-1)
    /** Preset type being saved under a new name, or -1. */
    private var saveDialog by mutableIntStateOf(-1)
    /** Runs after the save dialog saved (a preset switch waiting on "Save"). */
    private var afterSave: (() -> Unit)? = null
    /** A preset switch that would drop unsaved edits: Orca's UnsavedChangesDialog asks first. */
    private var unsaved by mutableStateOf<PendingSwitch?>(null)
    /** Phones: the settings or object-list sheet open over the 3D view, or SHEET_NONE. */
    private var sheet by mutableIntStateOf(SHEET_NONE)

    /** Android 17's local network permission, asked when the printer is first needed; a refusal shows in the status. */
    private val localNetwork = registerForActivityResult(androidx.activity.result.contract.ActivityResultContracts.RequestPermission()) { ok ->
        if (!ok) status = "Without local network access OrcaDroid cannot reach the printer (Android settings > Apps > OrcaDroid > Permissions)."
    }
    private var askedLocalNetwork = false

    private fun askLocalNetwork() {
        if (android.os.Build.VERSION.SDK_INT < 37 || askedLocalNetwork) return
        val perm = "android.permission.ACCESS_LOCAL_NETWORK"
        if (checkSelfPermission(perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) return
        askedLocalNetwork = true // once per launch: a refused prompt is not repeated on every tab switch
        localNetwork.launch(perm)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge() // status bar icons follow the light theme instead of white on white
        super.onCreate(savedInstanceState)
        sidebarOpen = prefs.getBoolean("sidebar_open", true)
        if (appPrefs.defaultPage == 1) tab = TAB_PREPARE
        Native.init(filesDir.absolutePath, cacheDir.absolutePath, File(filesDir, "resources").absolutePath)
        Native.setKeepPainting(appPrefs.keepPainting)
        appPrefs.graphics.nativeKeys().forEach { (k, v) -> Native.appConfigSet(k, v) }
        Native.appConfigSet("preview_last_view_type", appPrefs.lastViewType)
        val renderer = ModelRenderer().apply {
            meshSource = { Native.getMesh(it) }; overlaySource = { Native.getVolumeOverlay(it) }; graphics = appPrefs.graphics
        }
        graphics = renderer.graphics
        scene = Scene(renderer) { if (::view.isInitialized) view.requestRender() }
        scene.density = resources.displayMetrics.density
        renderer.markerPx = 10 * resources.displayMetrics.density
        renderer.dp = resources.displayMetrics.density
        view = ModelView(this, scene)
        view.onEmptyLongPress = { x, y -> if (tab == TAB_PREPARE && !busy) emptyMenuAt = androidx.compose.ui.geometry.Offset(x, y) }
        view.onObjectLongPress = { obj, x, y ->
            if (tab == TAB_PREPARE && !busy) {
                // After the menu's Select multiple, the next long press adds its object to the selected one.
                if (selectMultiple && scene.selected >= 0 && obj != scene.selected) { selectMultiple = false; scene.toggleInGroup(obj) }
                else { selectMultiple = false; scene.select(obj); objectMenuAt = androidx.compose.ui.geometry.Offset(x, y) }
            }
        }
        renderer.onFrame = { runOnUiThread { scene.frame++ } }
        mode = prefs.getInt("mode", 0)
        setContent { OrcaTheme { Surface(Modifier.fillMaxSize()) { AppShell() } } }
        startup = lifecycleScope.launch {
            busy = true
            status = "Preparing printer profiles…"
            val ok = withContext(Dispatchers.Default) {
                runCatching { unpackProfiles(this@MainActivity); scene.renderer.resourcesReady = true; presets.restore(); selectTestPresets() }
                    .onFailure { status = "Profiles failed: ${it.message}" }.isSuccess
            }
            if (ok) launch(Dispatchers.Default) { printerModels } // the printer search's model list, ready before it is needed
            refreshPresets()
            moveAppConnection()
            // The process outlived the screen (Back, rotation…): show the plate the native side still holds.
            if (Native.objectCount() > 0 && scene.objectCount == 0) scene.reload()
            else if (ok && backupFile.exists() && intent.getStringExtra("model") == null && intent.action != Intent.ACTION_VIEW) restoreQuestion = true
            if (ok && scene.objectCount == 0 && !gcodeOnly)
                status = if (presetNames[Native.PRINTER] == null) "Pick a printer, then open a model." else "Open an STL, OBJ or 3MF file."
            busy = false
        }
        handleViewIntent(intent)
        // Debug builds only: `am start --es model <path in app storage> [--ez slice true]` loads (and slices) a model
        // without the picker or taps, for adb testing on devices nobody may tap remotely.
        val debuggable = applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
        intent.getStringExtra("model")?.takeIf { debuggable }?.let { path ->
            load(then = if (intent.getBooleanExtra("slice", false)) ({ slice() }) else null) { File(path) }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleViewIntent(intent)
    }

    /** "Open with OrcaDroid" from a file manager, browser download or chat app. */
    private fun handleViewIntent(intent: Intent?) {
        val uri = intent?.data?.takeIf { intent.action == Intent.ACTION_VIEW } ?: return
        // A website's "Open in slicer" button in the browser (orcaslicer://open?file=…), as Orca's associate_url.
        // shortcut: fetched without a browser user agent, files.printables.com currently answers 403 (seen 2026-12-10);
        // the same file from the Printables tab downloads fine.
        if (uri.scheme != "content" && uri.scheme != "file") {
            slicerLinkFile(uri.toString())?.let { downloadModel(it, null) } ?: run { status = "Not a slicer link: ${uri.scheme}://" }
            return
        }
        // A G-code file opens in the preview, as Orca's load_files sends .gcode to load_gcode.
        val gcode = contentResolver.getType(uri).orEmpty().contains("gcode") || displayName(uri).orEmpty().endsWith(".gcode", ignoreCase = true)
        // Into Recent projects when the sending app lets the permission last (most file managers do not: then skipped).
        confirmClose { if (gcode) loadGcodeFile(uri) else { recent.remember(uri); load { copyToCache(uri) } } }
    }

    override fun onResume() { super.onResume(); view.onResume() }
    override fun onPause() { view.onPause(); super.onPause() }
    // Android may close the app any time it is in the background: back up now, as Orca's timer would.
    override fun onStop() { super.onStop(); backup() }

    // ---- backup (Orca's "Backup" preference: the project saved every 10 s while it has unsaved changes) ----

    private val backupFile by lazy { ProjectBackup(filesDir) }
    private var restoreQuestion by mutableStateOf(false)
    private var backedUp = "" // the change state last backed up or saved

    /**
     * What the backup would hold: the model's change state from the undo stack (undone back to the saved state, it is
     * the saved one again, as Orca), the settings and the filaments.
     * shortcut: settings changes are counted, not compared, so a setting changed and changed back still counts.
     */
    private fun backupState() = "${Native.modelGeneration()}/$settingsRevision/${filaments.hashCode()}/$modelName"

    /**
     * Orca's backup (export_3mf with SaveStrategy::Backup) when the project changed since. An empty plate writes none and
     * keeps the last one (the plate is empty at startup, before a restore); New project drops it.
     */
    private fun backup() {
        if (!appPrefs.backup || busy || restoreQuestion || !::startup.isInitialized || !startup.isCompleted || scene.objectCount == 0 || scene.posing) return // after the gesture: its last pose
        val state = backupState()
        if (state == backedUp) return
        backedUp = state
        val name = modelName
        lifecycleScope.launch(Dispatchers.IO) { runCatching { backupFile.write(name) } }
    }

    /** A project just opened or saved has nothing to restore, and no unsaved changes. */
    private fun newProject() {
        Native.newProject(); modelName = "plate"; gcodeOnly = false; validPlates = emptySet(); keptPlates = emptySet()
        scene.clearMeasure(); scene.reload(); projectOpened()
    }

    /** Orca's Open G-code (Plater::load_gcode): a new project whose plate 1 previews the file; Save and Send use it as is. */
    private fun loadGcodeFile(uri: Uri) {
        lifecycleScope.launch {
            startup.join() // "Open with" at launch: after the profiles, whose status would replace this one
            busy = true
            newProject()
            val name = displayName(uri) ?: "file.gcode"
            val summary = withContext(Dispatchers.IO) {
                runCatching {
                    val file = plateGcodeFile(0)
                    contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
                    Native.loadGcode(file.path)
                }
            }
            summary.onSuccess {
                gcodeNames[0] = name
                modelName = name.substringBeforeLast('.')
                gcodeOnly = true
                tab = TAB_PREVIEW
                status = "$name: $it"
            }.onFailure { status = "Failed to load $name: ${it.message}" }
            busy = false
        }
    }

    // ---- Printables tab: the site's "Open in slicer" links and downloads, loaded as Orca's Downloader does ----

    private val printables by lazy { PrintablesBrowser(this, onError = { status = "Download failed: $it" }) { url, agent -> downloadModel(url, agent) } }
    private var download by mutableStateOf<Float?>(null) // null: none; 0..1, or -1 while the size is unknown
    private var downloadName by mutableStateOf("")
    @Volatile private var downloadCancelled = false
    private var zipChoice by mutableStateOf<Pair<File, List<ZipModel>>?>(null)

    /**
     * Downloads a model and loads it as Orca's Downloader::on_complete (Plater::load_files): a model is added to the plate,
     * a 3MF asks project or geometry, a ZIP offers its models, G-code opens in the preview.
     * shortcut: one download at a time; a second link while one runs is refused.
     */
    private fun downloadModel(url: String, userAgent: String?) {
        if (download != null) { status = "A download is already running"; return }
        // Thingiverse's "Download all files" builds its ZIP in the page: a blob: address only the page can read.
        // shortcut: not fetched; its files download one by one.
        if (url.startsWith("blob:") || url.startsWith("data:")) { status = "This file is made inside the page and cannot be fetched: download the files one by one"; return }
        if (!downloadAllowed(url)) { status = "Not downloaded: only Printables and Thingiverse files can be opened"; return }
        downloadName = Uri.decode(url.substringBefore('?').substringAfterLast('/')).ifBlank { "Printables" }
        download = -1f
        downloadCancelled = false
        lifecycleScope.launch {
            startup.join() // a link that started the app: after the profiles, whose status would replace this one
            status = "Downloading $downloadName…"
            val dir = File(cacheDir, "downloads").apply { deleteRecursively() } // the last download's files: loaded already
            val result = withContext(Dispatchers.IO) {
                runCatching { downloadFile(url, dir, userAgent, { download = it }, { downloadCancelled }) }
            }
            download = null
            val file = result.getOrElse { status = "Download failed: ${it.message}"; return@launch }
            when {
                file.name.endsWith(".zip", true) -> {
                    val models = withContext(Dispatchers.IO) { runCatching { zipModels(file) }.getOrDefault(emptyList()) }
                    if (models.isEmpty()) status = "${file.name}: no models inside"
                    else if (models.size == 1) loadFromZip(file, models.map { it.path }) else zipChoice = file to models
                }
                file.name.endsWith(".gcode", true) -> loadGcodeFile(Uri.fromFile(file))
                !isModelFile(file.name) -> status = "${file.name}: not a model file"
                else -> openDownloaded(file)
            }
        }
    }

    /**
     * A downloaded file joins what is on the plate, so several downloads make one print: added as Orca's Add (geometry
     * only, each object in a free spot). On an empty plate a project 3MF opens with its settings, as Orca's load_files.
     * shortcut: unlike Orca, whose load_files opens a project 3MF (asking project or geometry) even over a full plate.
     */
    private suspend fun openDownloaded(file: File) {
        tab = TAB_PREPARE
        if (scene.objectCount == 0 && withContext(Dispatchers.IO) { projectPrinter(file) } != null) load { file }
        else addFiles(listOf { file })
    }

    /** The picked models of a downloaded ZIP: one opens as a downloaded file; several are all added to the plate. */
    private fun loadFromZip(zip: File, entries: List<String>) {
        lifecycleScope.launch {
            val files = withContext(Dispatchers.IO) { runCatching { unzipModels(zip, entries, File(zip.parentFile, "unzipped")) } }
                .getOrElse { status = "Failed to unzip ${zip.name}: ${it.message}"; return@launch }
            // shortcut: several files are all added as geometry; Orca opens the first project 3MF among them as a project.
            if (files.size == 1) openDownloaded(files[0]) else { tab = TAB_PREPARE; addFiles(files.map { f -> { f } }) }
        }
    }

    private fun projectOpened() { backupFile.delete(); backedUp = backupState(); savedState = backedUp }

    // ---- Orca's close_with_confirm: unsaved changes are offered for saving before the project is replaced ----

    private var savedState = "" // the change state last opened or saved
    private var closeQuestion by mutableStateOf<(() -> Unit)?>(null)
    private var afterProjectSave: (() -> Unit)? = null // what a Yes waits for: runs once the project is saved
    private var afterProjectSaveOnCancel = false // a remembered Yes: Orca goes on unsaved when the save is cancelled
    private var rememberChoice by mutableStateOf(false)

    private fun confirmClose(then: () -> Unit) {
        if (scene.objectCount <= 0 || backupState() == savedState) return then()
        when (appPrefs.saveProjectChoice) { // Orca's "Remember my choice."
            "no" -> then()
            "yes" -> { afterProjectSave = then; afterProjectSaveOnCancel = true; saveProjectFile() }
            else -> closeQuestion = then
        }
    }

    // ---- presets ----

    /** Reads the native selection into the UI and the saved preferences, and the bed into the viewer. */
    private fun refreshPresets() {
        val vendor = presets.vendor
        presetNames = Array(3) { t -> if (vendor == null) null else Native.presetNames(t).firstOrNull() }
        presets.remember()
        dirty = IntArray(3) { Native.dirtyCount(it) }
        filaments = readFilaments()
        readConnection()
        settingsRevision++
        scene.changed()
        scene.refreshBed()
    }

    /**
     * The printer connection is part of the printer preset, as in Orca (host_type, print_host, printhost_apikey,
     * print_host_webui), so each printer has its own and a printer from Orca on a PC brings its address. The app speaks
     * Moonraker, which also answers Orca's default "Octo/Klipper" type.
     * shortcut: other host types (PrusaLink, Duet, ...) are not supported yet, so their address is not used.
     */
    private fun readConnection() {
        val v = if (presetNames[Native.PRINTER] == null) List(4) { "" }
            else Native.optionValues(Native.PRINTER, arrayOf("host_type", "print_host", "printhost_apikey", "print_host_webui"))
                .map { it.substringBefore('\u001e').trim() }
        val moonraker = v[0] == "moonraker" || v[0] == "octoprint"
        moonrakerUrl = if (moonraker) v[1] else ""
        moonrakerKey = if (moonraker) v[2] else ""
        printerWebUi = v[3]
    }

    /**
     * Orca's printer connection dialog (PhysicalPrinterDialog): the address goes into the printer preset, which is saved;
     * a maker's profile is saved as the user's copy first, as any edit of it. False when it could not be saved.
     */
    private fun saveConnection(url: String, key: String): Boolean {
        val printer = presetNames[Native.PRINTER] ?: run { status = "Pick a printer first"; return false }
        val type = Native.optionValues(Native.PRINTER, arrayOf("host_type")).first().substringBefore('\u001e')
        runCatching {
            if (type != "moonraker" && type != "octoprint") Native.setOption(Native.PRINTER, "host_type", "moonraker")
            Native.setOption(Native.PRINTER, "print_host", url.trim())
            Native.setOption(Native.PRINTER, "printhost_apikey", key.trim())
        }.onFailure { status = it.message ?: "Could not set the connection"; return false }
        return when {
            Native.dirtyCount(Native.PRINTER) == 0 -> true
            Native.isUserPreset(Native.PRINTER) -> savePreset(Native.PRINTER, printer)?.let { status = it; false } ?: true
            else -> copyIfSystem(Native.PRINTER)
        }
    }

    /** Older builds kept one address for the app: it moves once into the current printer's preset, where Orca has it. */
    private fun moveAppConnection() {
        val url = prefs.getString("moonraker_url", null) ?: return
        if (presetNames[Native.PRINTER] == null) return // no printer yet: next start
        val key = prefs.getString("moonraker_key", "").orEmpty()
        prefs.edit().remove("moonraker_url").remove("moonraker_key").remove("connection_from").apply()
        if (url.isNotBlank() && (url != moonrakerUrl || key != moonrakerKey) && saveConnection(url, key))
            status = "The printer address is now part of the ${presetNames[Native.PRINTER]} preset, as in Orca"
    }

    /** After an edit of the filament list: re-read it; the slice is out of date. */
    private fun filamentsChanged() {
        filaments = readFilaments()
        presets.saveFilamentList()
        scene.changed()
    }

    private fun suggestedName(type: Int) = presets.suggestedName(type, presetNames[type].orEmpty())

    private fun savePreset(type: Int, name: String): String? =
        runCatching { Native.savePreset(type, name) }.exceptionOrNull()?.let { it.message ?: "Save failed" }
            ?: run { refreshPresets(); null }

    private fun deletePreset(type: Int) {
        runCatching {
            // A deleted preset leaves the favourites too (the maker list would otherwise offer a printer that is gone).
            val name = presetNames[type].orEmpty()
            val parent = Native.deletePreset(type)
            val value = presets.favouriteValue(type, name)
            if (value in presets.favourites(type)) toggleFavourite(type, value)
            // Back to the preset it was based on, like Orca; printers also re-pick filament and process.
            if (parent.isEmpty() || !Native.selectPreset(type, parent)) Native.selectPreset(type, presetRows(type).first().value)
        }.onFailure { status = it.message ?: "Delete failed" }
        refreshPresets()
    }

    /** Save as / Delete, next to the settings of a preset type. */
    @Composable
    private fun PresetActions(type: Int) {
        Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            OutlinedButton(enabled = !busy, onClick = { saveDialog = type }) { Text("Save as…") }
            if (presetNames[type] != null && Native.isUserPreset(type))
                TextButton(enabled = !busy, onClick = { deletePreset(type) }) { Text("Delete") }
        }
    }

    /** A setting was edited: the G-code is stale, and printer edits can change the bed. */
    private fun settingChanged(type: Int) {
        if (copyIfSystem(type)) return
        dirty = dirty.copyOf().also { it[type] = Native.dirtyCount(type) }
        scene.changed()
        if (type == Native.PRINTER) { scene.refreshBed(); settingsRevision++ } // process rules read printer settings
    }

    /**
     * The maker's own profiles stay as shipped: the first edit of one saves it, edit included, as a user preset
     * ("<name> - Copy", numbered when taken) and selects that, so only the user's own presets are ever changed.
     * shortcut: unlike Orca, which keeps edits of a system preset unsaved until Save as.
     */
    private fun copyIfSystem(type: Int): Boolean {
        if (Native.isUserPreset(type) || Native.dirtyCount(type) == 0) return false
        val name = presets.freeName(type, suggestedName(type))
        savePreset(type, name)?.let { status = it; return false }
        status = "Saved your change as \"$name\": the maker's profile stays as it was"
        refreshPresets()
        if (type == Native.PRINTER) scene.refreshBed()
        return true
    }

    /**
     * A new printer loads its maker's profiles, which drops every edit: ask before that. Process and filament edits can be
     * transferred to the presets the new printer gets (Native.cacheTransfer); printer edits cannot, as in Orca.
     */
    private fun pickPrinter() {
        clearTransfer()
        if (dirty.sum() == 0) pickPrinterMaker()
        else unsaved = PendingSwitch(Native.PRINTER, "another printer", dirty.sum(), true) { pickPrinterMaker() }
    }

    private fun clearTransfer() { for (t in listOf(Native.FILAMENT, Native.PROCESS)) Native.cacheTransfer(t, emptyArray()) }

    // ---- favourites (Presets); the revision redraws the stars ----
    private fun toggleFavourite(type: Int, value: String) { presets.toggleFavourite(type, value); favouritesRevision++ }
    private var favouritesRevision by mutableIntStateOf(0)

    /** Star for the selected preset of [type] (settings title, process title bar), as the pickers' stars. */
    @Composable
    private fun FavouriteStar(type: Int) {
        val name = presetNames[type] ?: return
        val value = presets.favouriteValue(type, name)
        @Suppress("UNUSED_EXPRESSION") favouritesRevision // redraw on a toggle
        val on = value in presets.favourites(type)
        TextButton(onClick = { toggleFavourite(type, value) }) {
            Text(if (on) "★" else "☆", style = MaterialTheme.typography.titleLarge)
        }
    }

    /** A filament or process picker with stars; favourites the current printer cannot use are not listed. */
    private fun presetPicker(type: Int, title: String, onPick: (String) -> Unit): Picker {
        val rows = presetRows(type)
        return Picker(title, rows, favourites = { rows.filter { it.value in presets.favourites(type) } },
            isFavourite = { it in presets.favourites(type) }, star = { toggleFavourite(type, it) }, onPick = onPick)
    }

    private fun pickPrinterMaker() {
        // Favourite printers first: one tap loads their maker and selects them.
        // The user's own printers too, of any maker, under User presets (one tap, as favourites).
        val own = Native.userPrinters().map { it.split('\t') }.sortedBy { it[0].lowercase() }
            .map { (name, vendor) -> PickRow(listOf(name), "\u0001" + presets.printerFavourite(vendor, name)) }
        val ownValues = own.map { it.value }.toSet()
        val favs = { presets.favourites(Native.PRINTER).sorted().map { PickRow(listOf(it.substringAfter('\t')), "\u0001$it", locked = "\u0001$it" !in ownValues) } }
        picker = Picker("Printer maker", flatRows(Native.listVendors()), favourites = favs, userRows = own, search = { printerModels }) { v ->
            if (v.startsWith('\u0001')) v.drop(1).split('\t', limit = 2).let { (vendor, printer) -> loadPrinters(vendor, printer) }
            else if (v.startsWith('\u0002')) v.drop(1).split('\t', limit = 2).let { (vendor, model) -> loadPrinters(vendor, null, model) }
            else loadPrinters(v, null)
        }
    }

    /**
     * Every maker's printer models (machine_model_list in profiles/<maker>.json, what Orca's printer wizard lists), so the
     * maker list's search finds a printer by model; read once, off the main thread at startup.
     */
    private val printerModels: List<PickRow> by lazy {
        File(filesDir, "resources/profiles").listFiles { f -> f.extension == "json" }.orEmpty().flatMap { f ->
            runCatching {
                val models = org.json.JSONObject(f.readText()).optJSONArray("machine_model_list") ?: return@runCatching emptyList()
                (0 until models.length()).map { models.getJSONObject(it).getString("name") }
                    .map { PickRow(listOf(it), "\u0002${f.nameWithoutExtension}\t$it", locked = true) }
            }.getOrDefault(emptyList())
        }
    }

    /**
     * Debug builds only: `am start --es printer <name> [--es process <name>] [--es filament <name>]` selects those system
     * presets as picking them would, with that one filament (tools/parity.sh's STL cases: what a printer change sets up).
     */
    private fun selectTestPresets() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE == 0) return
        val printer = intent.getStringExtra("printer") ?: return
        val vendor = Native.presetVendor(printer).ifEmpty { error("No maker has printer $printer") }
        Native.loadVendor(vendor)
        check(Native.selectPreset(Native.PRINTER, printer)) { "No printer $printer" }
        intent.getStringExtra("process")?.let { check(Native.selectPreset(Native.PROCESS, it)) { "No process $it" } }
        intent.getStringExtra("filament")?.let { check(Native.selectPreset(Native.FILAMENT, it)) { "No filament $it" } }
        Native.setFilaments(emptyArray(), emptyArray())
        presets.rememberPrinter(vendor, printer)
    }

    /** Loads a maker's profiles, then selects [printer] or, when null or gone, lets the user pick one ([model]: opened at it). */
    private fun loadPrinters(vendor: String, printer: String?, model: String? = null) {
        busy = true
        status = "Loading $vendor profiles…"
        lifecycleScope.launch {
            val printers = withContext(Dispatchers.Default) { runCatching { Native.loadVendor(vendor) } }
            busy = false
            printers.onFailure { status = "Failed: ${it.message}"; restoreAfterCancel() }
            printers.onSuccess { names ->
                status = ""
                fun use(name: String) {
                    Native.selectPreset(Native.PRINTER, name)
                    presets.restoreFilamentList() // that printer's filaments, as Orca's update_selections
                    presets.rememberPrinter(vendor, name)
                    // Transferred edits (pickPrinter) make the new process and filament copies, as any edit of a system preset.
                    for (t in listOf(Native.PROCESS, Native.FILAMENT)) copyIfSystem(t)
                    refreshPresets()
                }
                // A user printer is not among the maker's printer names, but is loaded with them.
                if (printer != null && (printer in names || Native.presetExists(Native.PRINTER, printer))) return@onSuccess use(printer)
                val rows = presetRows(Native.PRINTER)
                picker = Picker(vendor, rows, onCancel = ::restoreAfterCancel, start = listOfNotNull(model?.takeIf { m -> rows.any { it.path[0] == m } }),
                    favourites = { rows.filter { presets.printerFavourite(vendor, it.value) in presets.favourites(Native.PRINTER) } },
                    isFavourite = { presets.printerFavourite(vendor, it) in presets.favourites(Native.PRINTER) },
                    star = { toggleFavourite(Native.PRINTER, presets.printerFavourite(vendor, it)) }, onPick = ::use)
            }
        }
    }

    /** Loading a vendor replaced the native profiles: put the saved selection back. */
    private fun restoreAfterCancel() {
        clearTransfer()
        busy = true
        lifecycleScope.launch {
            withContext(Dispatchers.Default) { runCatching { presets.restore() } }
            refreshPresets()
            busy = false
        }
    }

    private fun pickPreset(type: Int, title: String) {
        picker = presetPicker(type, title) { name -> switchPreset(type, name) { Native.selectPreset(type, name, it) } }
    }

    /**
     * Selects a preset, first asking what to do with unsaved edits it would drop (Tab::may_discard_current_dirty_preset).
     * [select] gets "transfer".
     */
    private fun switchPreset(type: Int, name: String, select: (Boolean) -> Unit) {
        if (dirty[type] == 0 || name == presetNames[type]) { select(false); refreshPresets(); return }
        unsaved = PendingSwitch(type, name, dirty[type], Native.canTransfer(type, name), select)
    }

    // ---- model, slicing, output ----

    /** Orca's ProjectDropDialog's answers, and the app's own: the project with its settings moved onto the user's printer. */
    private enum class OpenAs { PROJECT, GEOMETRY, MY_PRINTER }

    /** Orca's ProjectDropDialog, waiting for an answer (null = cancel). */
    private class ProjectQuestion(val file: String, val printer: String, val current: String?,
                                  val answer: kotlinx.coroutines.CompletableDeferred<OpenAs?>)
    private var projectQuestion by mutableStateOf<ProjectQuestion?>(null)

    /**
     * The maker of the printer a project 3MF was set up for: its printer preset's, else the system printer it is based on
     * (the last of inherits_group), or null.
     */
    private fun projectVendor(f: File): String? = runCatching {
        java.util.zip.ZipFile(f).use { zip ->
            val entry = zip.getEntry("Metadata/project_settings.config") ?: return null
            val json = org.json.JSONObject(zip.getInputStream(entry).bufferedReader().readText())
            val inherits = json.optJSONArray("inherits_group")?.let { a -> if (a.length() > 0) a.optString(a.length() - 1) else null }
            listOfNotNull(json.optString("printer_settings_id"), inherits).map { Native.presetVendor(it) }.firstOrNull { it.isNotEmpty() }
        }
    }.getOrNull()

    /** The printer preset a project 3MF was set up for (its project_settings.config), or null for plain 3MFs and other files. */
    private fun projectPrinter(f: File): String? = if (!f.name.endsWith(".3mf", true)) null else runCatching {
        java.util.zip.ZipFile(f).use { zip ->
            val entry = zip.getEntry("Metadata/project_settings.config") ?: return null
            org.json.JSONObject(zip.getInputStream(entry).bufferedReader().readText()).optString("printer_settings_id").ifBlank { null }
        }
    }.getOrNull()

    private fun load(then: (() -> Unit)? = null, asProject: Boolean = false, file: () -> File) {
        busy = true
        status = "Loading…"
        lifecycleScope.launch {
            startup.join() // the printer's bed decides where the model lands
            busy = true
            var project = false
            var moved = false
            status = withContext(Dispatchers.Default) {
                runCatching {
                    val model = file()
                    // Orca asks "Open as project / Import geometry only" when the plate is not empty (ask_when_relevant).
                    // shortcut: also asked when the project is for another printer, which Orca opens silently.
                    val printer = projectPrinter(model)
                    var geometryOnly = false
                    var onMyPrinter = false
                    // Opened to be sliced right away (the "slice" intent extra, tools/parity.sh): no question, as a project.
                    // Orca's Open project and Recent projects load the project without asking (Plater::load_project).
                    if (printer != null && then == null && !asProject && (scene.objectCount > 0 || printer != presetNames[Native.PRINTER])) {
                        val answer = kotlinx.coroutines.CompletableDeferred<OpenAs?>()
                        projectQuestion = ProjectQuestion(model.name, printer, presetNames[Native.PRINTER], answer)
                        val how = answer.await() ?: return@runCatching "Not opened"
                        geometryOnly = how == OpenAs.GEOMETRY
                        onMyPrinter = how == OpenAs.MY_PRINTER
                    }
                    val myVendor = presets.vendor
                    val myPrinter = Native.restorableName(Native.PRINTER)
                    modelName = model.nameWithoutExtension.ifBlank { "plate" }
                    // A project for another maker's printer: that maker's profiles first, so its printer and filaments
                    // are system presets (Bambu printers' own G-code paths, the settings' "modified" markers...).
                    val vendor = if (printer != null && !geometryOnly) projectVendor(model) else null
                    if (vendor != null && vendor != presets.vendor) Native.loadVendor(vendor)
                    val n = try { Native.loadModel(model.path, geometryOnly) } catch (e: RuntimeException) {
                        if (vendor != null && vendor != presets.vendor) presets.restore() // back to the user's maker and presets
                        throw e
                    }
                    if (n < 0 && vendor != null && vendor != presets.vendor)
                        Native.restorableName(Native.PRINTER).takeIf { it.isNotEmpty() }?.let { presets.rememberPrinter(vendor, it) }
                    project = n < 0
                    if (project && onMyPrinter && myVendor != null && myPrinter.isNotEmpty()) {
                        moveProjectTo(myVendor, myPrinter)
                        moved = true
                        return@runCatching "${model.name}: project with ${-n} object(s), its process and filament changes on $myPrinter"
                    }
                    if (project) "${model.name}: project with ${-n} object(s) and its settings" else "${model.name}: $n object(s)"
                }.getOrElse { "Failed: ${it.message}" }
            }
            if (moved) for (t in listOf(Native.PROCESS, Native.FILAMENT)) copyIfSystem(t) // as after any Transfer
            if (project) refreshPresets()
            scene.reload()
            if (project) projectOpened()
            if (tab == TAB_HOME && scene.objectCount > 0) tab = TAB_PREPARE
            busy = false
            then?.invoke()
        }
    }

    /**
     * "Open with my printer", the app's shortcut for Orca's two steps: open the project, then change printer back with
     * Transfer. The project's process and filament edits go on the presets [printer] gets (printer edits do not transfer,
     * as in Orca); its filament count and colours stay, so the objects keep their filaments (worker thread).
     * shortcut: filaments 2 and up take their preset of that name if [printer] has it, else filament 1's, without their
     * edits, and the project's own project settings (prime tower places...) are reset as on a printer change.
     */
    private fun moveProjectTo(vendor: String, printer: String) {
        for (t in listOf(Native.PROCESS, Native.FILAMENT))
            Native.cacheTransfer(t, Native.dirtyOptions(t).map { it.substringBefore('\u001e') }.toTypedArray())
        val filaments = Native.filaments().map { it.split('\t') }
        try {
            Native.loadVendor(vendor)
            check(Native.selectPreset(Native.PRINTER, printer)) { "Your printer $printer is gone" }
        } catch (e: RuntimeException) {
            clearTransfer()
            presets.restore()
            throw e
        }
        Native.setFilaments(filaments.drop(1).map { it[0] }.toTypedArray(), filaments.map { it.getOrElse(1) { "" } }.toTypedArray())
        presets.rememberPrinter(vendor, printer)
    }

    /** Orca's File > Import > Import Configs: user presets from .json or Orca's exported bundles. */
    private fun importConfigs(uris: List<Uri>) {
        lifecycleScope.launch {
            val dir = File(cacheDir, "configs")
            val n = withContext(Dispatchers.IO) {
                runCatching {
                    dir.apply { deleteRecursively(); mkdirs() }
                    val files = uris.map { uri ->
                        val display = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                            if (it.moveToFirst()) it.getString(0) else null
                        }
                        var name = File(display ?: "config").name
                        if ('.' !in name) name += if ("json" in contentResolver.getType(uri).orEmpty()) ".json" else ".zip"
                        File(dir, name).also { f -> contentResolver.openInputStream(uri)!!.use { i -> f.outputStream().use { i.copyTo(it) } } }
                    }
                    val paths = files.map { it.path }.toTypedArray()
                    // Orca's ConfigsOverwriteConfirmDialog for each name already taken: No, Yes, No to All, Yes to All.
                    val keep = ArrayList<String>()
                    var all = -1
                    for (name in Native.importConflicts(paths)) {
                        val answer = if (all >= 0) all else withContext(Dispatchers.Main) {
                            val d = kotlinx.coroutines.CompletableDeferred<Int>()
                            overwriteQuestion = name to d
                            d.await().also { overwriteQuestion = null }
                        }
                        if (answer >= 2) all = answer - 2
                        if ((if (answer >= 2) answer - 2 else answer) == 0) keep += name
                    }
                    Native.importPresets(paths, keep.toTypedArray())
                }.also { dir.deleteRecursively() }
            }
            n.onSuccess { lines ->
                refreshPresets()
                importReport = importReportText(lines.map { it.split('\t') })
            }.onFailure { status = "Import failed: ${it.message}" }
        }
    }

    /** What Import configs did: each preset imported or skipped (and why), and settings this Orca version changed. */
    private fun importReportText(rows: List<List<String>>): String {
        val ok = rows.filter { it[0] == "1" }.map { it[1] }
        val skipped = rows.filter { it[0] == "0" }
        val changed = rows.firstOrNull { it[0] == "2" }?.getOrNull(1)
        return buildString {
            if (ok.isEmpty() && skipped.isEmpty()) append("No presets found in the selected files.")
            if (ok.isNotEmpty()) append(if (ok.size == 1) "Imported 1 preset:\n" else "Imported ${ok.size} presets:\n")
            ok.forEach { append("• ").append(it).append('\n') }
            if (skipped.isNotEmpty()) append(if (skipped.size == 1) "\nSkipped 1 preset:\n" else "\nSkipped ${skipped.size} presets:\n")
            skipped.forEach { append("• ").append(it[1]).append(": ").append(it.getOrElse(2) { "" }).append('\n') }
            if (changed != null) append("\n$changed settings this app's Orca version doesn't know were changed to the nearest it supports or left out.")
        }.trim()
    }

    /** Orca's File > Export > Export Configs, as one .zip of .json presets (Import configs reads it back). */
    private fun exportConfigs(uri: Uri) {
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = File(cacheDir, "export").apply { deleteRecursively(); mkdirs() }
                    val files = Native.exportPresets(dir.path)
                    contentResolver.openOutputStream(uri)!!.use { out ->
                        java.util.zip.ZipOutputStream(out).use { zip ->
                            files.forEach { f -> zip.putNextEntry(java.util.zip.ZipEntry(File(f).name)); File(f).inputStream().use { it.copyTo(zip) }; zip.closeEntry() }
                        }
                    }
                    dir.deleteRecursively()
                    // Orca's Export result message.
                    (if (files.size == 1) "There is 1 config exported." else "There are ${files.size} configs exported.") + " (Only non-system configs)"
                }.getOrElse { "Export failed: ${it.message}" }
            }
        }
    }

    /**
     * Orca's menu on empty space (MenuFactory::create_default_menu): Add Models, Add Primitive, Add Handy models. With
     * [plate], a long press on the plate: Orca's plate menu (create_plate_menu) first, for the objects of the current plate.
     */
    @Composable
    private fun AddMenu(open: Boolean, offset: androidx.compose.ui.unit.DpOffset = androidx.compose.ui.unit.DpOffset.Zero, plate: Boolean = false,
                        onClose: () -> Unit) {
        var level by remember(open) { mutableStateOf(0) } // 0: the menu, 1: primitives, 2: handy models
        DropdownMenu(open, onDismissRequest = onClose, offset = offset) {
            val ink = MaterialTheme.colorScheme.onSurface
            @Composable fun icon(name: String) {
                val v = remember(name, ink) { SvgIcons.get(this@MainActivity, name, ink) }
                androidx.compose.material3.Icon(v, null, Modifier.size(22.dp), tint = Color.Unspecified)
            }
            when (level) {
                0 -> {
                    if (plate) {
                        val onPlate = (0 until scene.objectCount).filter { Native.objectPlate(it) == scene.currentPlate }.toSet()
                        DropdownMenuItem(text = { Text("Select All") }, enabled = onPlate.isNotEmpty(), onClick = { onClose(); scene.selectGroup(onPlate) })
                        DropdownMenuItem(text = { Text("Delete All") }, enabled = onPlate.isNotEmpty(), onClick = {
                            onClose(); scene.selectGroup(onPlate); scene.deleteGroup()
                        })
                        DropdownMenuItem(text = { Text("Arrange") }, enabled = onPlate.isNotEmpty(), onClick = { onClose(); arrange() })
                        // shortcut: Arrange and Auto Rotate act on every plate, as the toolbar's; Orca's plate menu keeps to its plate.
                        DropdownMenuItem(text = { Text("Auto Rotate") }, enabled = onPlate.isNotEmpty(), onClick = { onClose(); scene.select(-1); orient() })
                        androidx.compose.material3.HorizontalDivider()
                    }
                    DropdownMenuItem(text = { Text("Add Models…") }, leadingIcon = { icon("menu_add_part") }, onClick = { onClose(); addFile() })
                    DropdownMenuItem(text = { Text("Add Primitive") }, leadingIcon = { icon("menu_add_part") }, trailingIcon = { Text("›") },
                        onClick = { level = 1 })
                    DropdownMenuItem(text = { Text("Add Handy models") }, leadingIcon = { icon("menu_add_part") }, trailingIcon = { Text("›") },
                        onClick = { level = 2 })
                }
                1 -> for (shape in listOf("Cube", "Cylinder", "Sphere", "Cone", "Disc", "Torus"))
                    DropdownMenuItem(text = { Text(shape) }, leadingIcon = { icon("menu_obj_${shape.lowercase()}") },
                        onClick = { onClose(); addPrimitive(shape) })
                else -> for ((label, files, arrange) in handyModels())
                    DropdownMenuItem(text = { Text(label) }, onClick = { onClose(); addHandyModel(label, files, arrange) })
            }
        }
    }

    /** Where a long press on an object opened its menu (view pixels), or null. */
    private var objectMenuAt by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)
    /** The object menu's Select multiple was picked: the next long press on another object adds it to the selection. */
    private var selectMultiple = false
    /** The object menu's open dialog: "clone", "instances" or "". */
    private var objectDialog by mutableStateOf("")

    /**
     * Orca's right-click object menu (MenuFactory::create_extra_object_menu), for the selected object: Clone, Instances,
     * Center, Drop to bed, Auto orient, Transform, Modify, Delete, Printable, Export; and Select multiple: the next long
     * press on another object selects both, and further ones add or remove objects.
     */
    @Composable
    private fun ObjectMenu(onClose: () -> Unit) {
        var level by remember { mutableStateOf("") }
        val sel = scene.selected
        val info = remember(sel, scene.revision) { readObjectList().getOrNull(sel) }
        val instances = info?.instances ?: 1
        DropdownMenu(true, onDismissRequest = onClose) {
            @Composable fun item(label: String, enabled: Boolean = true, action: () -> Unit) =
                DropdownMenuItem(text = { Text(label) }, enabled = enabled, onClick = { onClose(); action() })
            @Composable fun sub(label: String, to: String) =
                DropdownMenuItem(text = { Text(label) }, trailingIcon = { Text("›") }, onClick = { level = to })
            when (level) {
                "" -> {
                    item("Clone…") { objectDialog = "clone" }
                    item("Fill bed with copies") { fillBed(false) }
                    sub("Instances", "instances")
                    androidx.compose.material3.HorizontalDivider()
                    item("Center") { scene.centerSelected() }
                    scene.pose?.takeIf { it.z < -0.001f }?.let { p -> item("Drop to bed") { scene.applyPose(p.copy(z = 0f)) } }
                    item("Auto orient") { orient() }
                    sub("Transform", "transform")
                    sub("Modify", "modify")
                    androidx.compose.material3.HorizontalDivider()
                    item("Delete") { scene.deleteSelected() }
                    androidx.compose.material3.HorizontalDivider()
                    val printable = info?.printable ?: true
                    DropdownMenuItem(text = { Text("Printable") }, onClick = { onClose(); scene.setPrintable(!printable) },
                        trailingIcon = { androidx.compose.material3.Checkbox(printable, onCheckedChange = null) })
                    sub("Export", "export")
                    item("Select multiple") { selectMultiple = true; status = "Hold another object to add it to the selection" }
                }
                "instances" -> {
                    item("Add instance") { scene.changeInstances(add = true) }
                    item("Remove instance", enabled = instances > 1) { scene.changeInstances(add = false) }
                    item("Set number of instances…") { objectDialog = "instances" }
                    item("Fill bed with instances…") { fillBed(true) }
                    item("Set as Individual Objects", enabled = instances > 1) { Native.instancesToObjects(sel); scene.reload(select = sel) }
                }
                "transform" -> {
                    listOf("X", "Y", "Z").forEachIndexed { axis, name -> item("Mirror along $name axis") { scene.mirrorSelected(axis) } }
                    item("Scale to build volume") { scene.scaleToFit() }
                    item("Convert from inch") { scene.convertSelected(fromMeter = false) }
                    item("Convert from meter") { scene.convertSelected(fromMeter = true) }
                }
                "modify" -> {
                    item("Split to objects") { scene.splitSelected(toParts = false)?.let { status = it } }
                    item("Split to parts") { scene.splitSelected(toParts = true)?.let { status = it } }
                    item("Mesh boolean") { scene.showGizmo(GIZMO_BOOLEAN); toolCardOpen = true; toolTab = true }
                    item("Simplify model") { scene.showGizmo(GIZMO_SIMPLIFY); toolCardOpen = true; toolTab = true }
                }
                else -> {
                    item("Export as one STL…") { exportStlFile(sel, false) }
                    item("Export as one DRC…") { exportStlFile(sel, true) }
                }
            }
        }
    }

    /** The object menu's Clone and Set number of instances dialogs (ObjectActions has the same two). */
    @Composable
    private fun ObjectMenuDialog() {
        when (objectDialog) {
            "clone" -> CountDialog("Clone", "Number of copies:", 1, "Auto arrange plate after cloning", { objectDialog = "" },
                checkedAtStart = remember { appPrefs.autoArrange }) { n, arr -> objectDialog = ""; scene.cloneSelected(n); if (arr) arrange() }
            "instances" -> CountDialog("Copies of the selected object", "Number of copies:", readObjectList().getOrNull(scene.selected)?.instances ?: 1,
                null, { objectDialog = "" }) { n, _ -> objectDialog = ""; scene.setInstances(n) }
        }
    }

    /** Where a long press on empty space opened Orca's add menu (view pixels), or null. */
    private var emptyMenuAt by mutableStateOf<androidx.compose.ui.geometry.Offset?>(null)

    private var handyModelList: List<Triple<String, List<String>, Boolean>>? = null
    /** Orca's handy models, as tools/extract_tabs.py read them from MenuFactory::handy_models. */
    private fun handyModels() = handyModelList ?: run {
        val a = org.json.JSONObject(assets.open("tabs.json").bufferedReader().use { it.readText() }).getJSONArray("handy_models")
        (0 until a.length()).map { i ->
            val m = a.getJSONArray(i)
            val f = m.getJSONArray(1)
            Triple(m.getString(0), (0 until f.length()).map { f.getString(it) }, m.getBoolean(2))
        }
    }.also { handyModelList = it }

    private fun addPrimitive(shape: String) {
        if (busy) return
        lifecycleScope.launch {
            startup.join()
            val obj = runCatching { Native.addPrimitive(shape) }.getOrElse { status = "Failed: ${it.message}"; -1 }
            if (scene.objectCount == 0 && obj == 0) modelName = shape
            scene.reload(select = obj)
        }
    }

    /** MenuFactory::load_handy_model: Orca's bundled files join the plate; some are arranged after. */
    private fun addHandyModel(label: String, files: List<String>, arrange: Boolean) {
        if (busy) return
        busy = true
        status = "Adding $label…"
        lifecycleScope.launch {
            startup.join()
            status = withContext(Dispatchers.Default) {
                runCatching {
                    if (scene.objectCount == 0) modelName = label.replace(' ', '_')
                    files.forEach { Native.addModel(File(filesDir, "resources/handy_models/$it").path) }
                    if (arrange) Native.arrange()
                    "$label added"
                }.getOrElse { "Failed: ${it.message}" }
            }
            scene.reload()
            busy = false
        }
    }

    /** Orca's toolbar Add: the file's objects join the plate (File > Open replaces it). */
    private fun addModel(uri: Uri) = addFiles(listOf { copyToCache(uri) })

    /** Orca's Add: each file's objects appended to the plate, each in a free spot. */
    private fun addFiles(files: List<() -> File>) {
        busy = true
        status = "Adding…"
        lifecycleScope.launch {
            startup.join()
            val empty = scene.objectCount == 0
            status = withContext(Dispatchers.Default) {
                files.mapIndexed { i, file ->
                    runCatching {
                        val model = file()
                        if (empty && i == 0) modelName = model.nameWithoutExtension.ifBlank { "plate" }
                        "${model.name}: ${Native.addModel(model.path)} object(s) added"
                    }.getOrElse { "Failed: ${it.message}" }
                }.joinToString("\n")
            }
            scene.reload()
            busy = false
        }
    }

    private var calibrationDialog by mutableStateOf(false)
    private var recentDialog by mutableStateOf(false)
    private var overwriteQuestion by mutableStateOf<Pair<String, kotlinx.coroutines.CompletableDeferred<Int>>?>(null)
    // ---- recent projects (Orca's File > Recent projects; the list itself is RecentProjects) ----

    private val recent by lazy { RecentProjects(this, prefs) { appPrefs.maxRecent } }

    /** Opens a recent project; one that was moved or deleted since, or whose permission is gone, leaves the list. */
    private fun openRecent(uri: Uri, name: String) {
        load(asProject = true) { runCatching { copyToCache(uri) }.getOrElse {
            recent.forget(uri)
            throw IllegalStateException("$name is no longer available")
        } }
        recent.remember(uri)
    }

    /** Starts an Orca calibration test: a new project with its model and Orca's settings for it. */
    private fun calibrate(test: Calibration, run: () -> Int) = confirmClose { // Orca's new_project asks to save first
        busy = true
        status = "Preparing ${test.title}…"
        lifecycleScope.launch {
            startup.join()
            // Orca's calib_* start with new_project: one plate. Without it the test went on the current plate, among
            // the other plates' emptied tabs, and the PA line (drawn in bed coordinates) came out shifted off the bed.
            newProject()
            status = withContext(Dispatchers.Default) {
                runCatching {
                    run()
                    modelName = test.title.replace(' ', '_')
                    "${test.title}: slice and print it"
                }.getOrElse { "Failed: ${it.message}" }
            }
            refreshPresets() // the test edits the selected presets, as Orca's does
            scene.reload()
            busy = false
        }
    }

    /** Orca's Arrange (A): all objects, default settings. */
    private fun arrange() = modelJob("Arranging…") {
        val misfits = Native.arrange()
        if (misfits > 0) "$misfits object(s) did not fit on the plate" else "Arranged"
    }

    /** Orca's Fill bed with copies / instances, for the selected object. */
    private fun fillBed(asInstances: Boolean) {
        val sel = scene.selected
        if (sel >= 0) modelJob("Filling…", keep = sel) {
            val n = Native.fillBed(sel, asInstances)
            if (n == 0) "No room left on the plate" else "Bed filling done: $n added"
        }
    }

    /** Orca's Auto orient (Q): the selected object, or all when none is selected. */
    private fun orient() {
        val sel = scene.selected
        modelJob("Orienting…", keep = sel) { Native.orient(sel); "Oriented" }
    }

    /** Runs a native model edit off the main thread, then redraws; [keep] stays selected. */
    private fun modelJob(text: String, keep: Int = -1, work: () -> String) {
        if (busy || scene.objectCount == 0) return
        busy = true
        status = text
        lifecycleScope.launch {
            status = withContext(Dispatchers.Default) { runCatching(work).getOrElse { "Failed: ${it.message}" } }
            scene.reload(select = keep)
            busy = false
        }
    }

    /** Orca's plate bar, over the top of the 3D view: pick the plate to slice, add one, delete the current one. */
    @Composable
    private fun PlateBar() {
        if (plateSettingsOpen) PlateSettingsDialog()
        Row(Modifier.padding(horizontal = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically) {
            val names = remember(scene.plateCount, scene.revision, plateSettingsRev) { List(scene.plateCount) { Native.plateSettings(it)[0] } }
            PillTabs(List(scene.plateCount) { names.getOrNull(it).orEmpty().ifEmpty { "Plate ${it + 1}" } }, scene.currentPlate, small = true, enabled = !busy) { scene.selectPlate(it) }
            RoundIconButton("toolbar_add_plate", "Add plate", enabled = !busy, size = 38.dp) { scene.addPlate() }
            // Orca's plate menu (right click on a plate's name there).
            Box {
                var open by remember { mutableStateOf(false) }
                LineIconButton(LineIcons.More, "Plate menu") { if (!busy) open = true }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("Arrange current plate") }, onClick = { open = false; modelJob("Arranging…") {
                        val misfits = Native.arrangePlate(); if (misfits > 0) "$misfits object(s) did not fit on the plate" else "Arranged" } })
                    DropdownMenuItem(text = { Text("Auto rotate current plate") }, onClick = { open = false
                        modelJob("Orienting…") { Native.orient(-2); "Oriented" } })
                    DropdownMenuItem(text = { Text("Delete all objects on the current plate") }, onClick = { open = false
                        Native.deletePlateObjects(); scene.clearMeasure(); scene.reload() })
                    if (scene.plateCount > 1) DropdownMenuItem(text = { Text("Slice all plates") }, enabled = canSlice,
                        onClick = { open = false; slice(all = true) })
                    if (slicedPlates.size > 1) DropdownMenuItem(text = { Text("Save all sliced plates…") }, enabled = !busy,
                        onClick = { open = false; saveAllFiles() })
                    DropdownMenuItem(text = { Text("Plate settings…") }, onClick = { open = false; plateSettingsOpen = true })
                    DropdownMenuItem(text = { Text("Duplicate Current Plate") }, enabled = !busy && scene.objectCount > 0, onClick = {
                        open = false; runCatching { scene.duplicatePlate(scene.currentPlate) }.onFailure { status = it.message.orEmpty() }
                    })
                    if (scene.plateCount > 1) DropdownMenuItem(text = { Text("Remove the selected plate") },
                        onClick = { open = false; deletePlate(scene.currentPlate) })
                }
            }
        }
    }

    private var plateSettingsOpen by mutableStateOf(false)
    private var plateSettingsRev by mutableIntStateOf(0)

    /**
     * Orca's PlateSettingsDialog for the current plate: name, bed type, print sequence, spiral vase ("Same as global"
     * unsets), and the first and other layers' filament sequences (Auto unsets).
     */
    @Composable
    private fun PlateSettingsDialog() {
        val plate = scene.currentPlate
        val v = remember(plate) { Native.plateSettings(plate).toMutableList().let { androidx.compose.runtime.mutableStateListOf(*it.toTypedArray()) } }
        val count = filaments.size.coerceAtLeast(1)
        var firstSeq by remember(plate) { mutableStateOf(v[4].takeIf { it.isNotBlank() }?.let { t -> filamentOrder(t.split(',').mapNotNull { it.trim().toIntOrNull() }, count) }) }
        var otherSeq by remember(plate) { mutableStateOf(parseOtherLayers(v[5], v[6], count).takeIf { it.isNotEmpty() }) }
        val seqError = otherSeq?.let(::otherLayersError)
        androidx.compose.material3.AlertDialog(onDismissRequest = { plateSettingsOpen = false },
            title = { Text("Plate settings") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    androidx.compose.material3.OutlinedTextField(v[0], { v[0] = it }, label = { Text("Plate name") }, singleLine = true)
                    PlateChoice("Bed type", "curr_bed_type", "Same as Global Plate Type", v[1]) { v[1] = it }
                    PlateChoice("Print sequence", "print_sequence", "Same as Global Print Sequence", v[2]) { v[2] = it }
                    PlateChoice("Spiral vase", "spiral_mode", "Same as Global", v[3]) { v[3] = it }
                    SeqChoice("First layer filament sequence", firstSeq != null) { firstSeq = if (it) filamentOrder(emptyList(), count) else null }
                    firstSeq?.let { o -> FilamentOrderList(o, filaments) { firstSeq = it } }
                    SeqChoice("Other layers filament sequence", otherSeq != null) {
                        otherSeq = if (it) listOf(LayerSeq(SEQ_MIN_LAYER, SEQ_END_LAYER, filamentOrder(emptyList(), count))) else null
                    }
                    otherSeq?.let { s -> OtherLayersList(s, filaments) { otherSeq = it } }
                    seqError?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
                }
            },
            confirmButton = { TextButton(enabled = seqError == null, onClick = {
                v[4] = firstSeq?.joinToString(",").orEmpty()
                otherSeq.let { s -> if (s == null) { v[5] = ""; v[6] = "" } else serializeOtherLayers(s).let { (a, n) -> v[5] = a; v[6] = n } }
                status = runCatching { Native.setPlateSettings(plate, v.toTypedArray()); scene.changed() }.exceptionOrNull()?.message ?: status
                plateSettingsRev++; plateSettingsOpen = false
            }) { Text("OK") } },
            dismissButton = { TextButton(onClick = { plateSettingsOpen = false }) { Text("Cancel") } })
    }

    /** Orca's Auto / Customize choice for a filament sequence. */
    @Composable
    private fun SeqChoice(label: String, custom: Boolean, onPick: (Boolean) -> Unit) {
        var open by remember { mutableStateOf(false) }
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Box {
                TextButton(onClick = { open = true }) { Text((if (custom) "Customize" else "Auto") + " ▾") }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    DropdownMenuItem(text = { Text("Auto") }, onClick = { open = false; onPick(false) })
                    DropdownMenuItem(text = { Text("Customize") }, onClick = { open = false; onPick(true) })
                }
            }
        }
    }

    /** One of the dialog's choices: "same as global" ("") or one of the option's values (Enable/Disable for spiral vase). */
    @Composable
    private fun PlateChoice(label: String, key: String, global: String, value: String, onPick: (String) -> Unit) {
        val def = SettingsLayout.def(key)
        val choices = listOf("" to global) + if (key == "spiral_mode") listOf("1" to "Enable", "0" to "Disable")
            else def?.enumValues.orEmpty().mapIndexed { i, e -> e to (def?.enumLabels?.getOrNull(i) ?: e) }
        var open by remember { mutableStateOf(false) }
        Column {
            Text(label, style = MaterialTheme.typography.labelLarge)
            Box {
                TextButton(onClick = { open = true }) { Text((choices.firstOrNull { it.first == value }?.second ?: value) + " ▾") }
                DropdownMenu(open, onDismissRequest = { open = false }) {
                    choices.forEach { (k, l) -> DropdownMenuItem(text = { Text(l) }, onClick = { open = false; onPick(k) }) }
                }
            }
        }
    }

    /** Orca's gizmos (keys M, R, S, F, C, U…), for the selection, with Orca's toolbar icons. */
    private class Tool(val gizmo: Int, val label: String, val icon: String)
    // In GLGizmosManager::init_gizmos' order.
    private val tools = listOf(Tool(GIZMO_MOVE, "Move", "toolbar_move"), Tool(GIZMO_ROTATE, "Rotate", "toolbar_rotate"),
        Tool(GIZMO_SCALE, "Scale", "toolbar_scale"), Tool(GIZMO_FLATTEN, "Lay on face", "toolbar_flatten"),
        Tool(GIZMO_CUT, "Cut", "toolbar_cut"), Tool(GIZMO_BOOLEAN, "Boolean", "toolbar_meshboolean"),
        Tool(GIZMO_SUPPORT, "Support painting", "toolbar_support"), Tool(GIZMO_SEAM, "Seam painting", "toolbar_seam"),
        Tool(GIZMO_FUZZY, "Fuzzy skin painting", "toolbar_fuzzy_skin_paint"), Tool(GIZMO_COLOR, "Color painting", "mmu_segmentation"),
        Tool(GIZMO_TEXT, "Text", "toolbar_text"), Tool(GIZMO_SVG, "SVG", "svg_part"), Tool(GIZMO_MEASURE, "Measure", "toolbar_measure"),
        Tool(GIZMO_SIMPLIFY, "Simplify", "reduce_triangles"), Tool(GIZMO_BRIM, "Brim ears", "toolbar_brimears"))
    /** The tool card shows its controls; it starts folded on each new selection and opens when a tool is picked. */
    private var toolCardOpen by mutableStateOf(false)
    /** The card's tab: the object's own actions (false) or the tool chosen on the rail (true). */
    private var toolTab by mutableStateOf(true)

    /** One icon of the tool rail; a long press names it. */
    @OptIn(androidx.compose.foundation.ExperimentalFoundationApi::class)
    @Composable
    private fun RailButton(icon: String, label: String, selected: Boolean = false, enabled: Boolean = true, onClick: () -> Unit) {
        val ink = MaterialTheme.colorScheme.onSurface
        val vector = remember(icon, ink) { SvgIcons.get(this, icon, ink) }
        Box(Modifier.size(46.dp).clip(MaterialTheme.shapes.medium)
            .background(if (selected) MaterialTheme.colorScheme.primaryContainer else androidx.compose.ui.graphics.Color.Transparent)
            .combinedClickable(enabled = enabled, onLongClick = { status = label }, onClick = onClick),
            contentAlignment = Alignment.Center) {
            androidx.compose.material3.Icon(vector, label, Modifier.size(32.dp).alpha(if (enabled) 1f else 0.3f),
                tint = androidx.compose.ui.graphics.Color.Unspecified)
        }
    }

    /** Orca's canvas toolbar as a see-through rail on the right edge of the 3D view: one column, scrolling when short. */
    @Composable
    private fun ToolRail(modifier: Modifier) {
        Surface(modifier, shape = MaterialTheme.shapes.large, color = MaterialTheme.colorScheme.surface.copy(alpha = 0.7f)) {
            Column(Modifier.verticalScroll(rememberScrollState()).padding(3.dp), verticalArrangement = Arrangement.spacedBy(2.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                RailButton("topbar_undo", "Undo", enabled = !busy && scene.undoSteps.first > 0) { scene.undo() }
                RailButton("topbar_redo", "Redo", enabled = !busy && scene.undoSteps.second > 0) { scene.undo(redo = true) }
                androidx.compose.material3.HorizontalDivider(Modifier.width(34.dp).padding(vertical = 4.dp))
                // Orca's main toolbar, in GLCanvas3D::_init_main_toolbar's order; selection items greyed without one.
                // A group takes only the transform tools (Orca greys the rest out on a multi-selection).
                val sel = !busy && scene.selected >= 0 && scene.group.isEmpty()
                Box {
                    var open by remember { mutableStateOf(false) }
                    RailButton("toolbar_open", "Add", enabled = !busy) { open = true }
                    AddMenu(open) { open = false }
                }
                RailButton("toolbar_add_plate", "Add plate", enabled = !busy) { scene.addPlate() }
                RailButton("toolbar_orient", if (scene.selected >= 0) "Orient" else "Orient all", enabled = !busy && scene.objectCount > 0) {
                    if (scene.group.isNotEmpty()) scene.orientGroup() else orient()
                }
                RailButton("toolbar_arrange", "Arrange", enabled = !busy && scene.objectCount > 0, onClick = ::arrange)
                RailButton("instance_add", "Add instance", enabled = sel) { scene.changeInstances(add = true) }
                RailButton("instance_remove", "Remove instance", enabled = sel) { scene.changeInstances(add = false) }
                RailButton("split_objects", "Split to objects", enabled = sel) { scene.splitSelected(toParts = false)?.let { status = it } }
                RailButton("split_parts", "Split to parts", enabled = sel) { scene.splitSelected(toParts = true)?.let { status = it } }
                RailButton("toolbar_variable_layer_height", "Variable layer height", selected = scene.selected >= 0 && scene.gizmo == GIZMO_LAYERS,
                    enabled = sel) { scene.showGizmo(GIZMO_LAYERS); toolCardOpen = true; toolTab = true }
                androidx.compose.material3.HorizontalDivider(Modifier.width(34.dp).padding(vertical = 4.dp))
                tools.forEach { t ->
                    val forGroup = t.gizmo == GIZMO_MOVE || t.gizmo == GIZMO_ROTATE || t.gizmo == GIZMO_SCALE
                    RailButton(t.icon, t.label, selected = scene.selected >= 0 && scene.gizmo == t.gizmo,
                        enabled = scene.selected >= 0 && (forGroup || scene.group.isEmpty())) {
                        scene.showGizmo(t.gizmo); toolCardOpen = true; toolTab = true
                    }
                }
            }
        }
    }

    /** The strip under the 3D view: Orca's canvas toolbar in Prepare, the output actions in Preview, and Slice. */
    @Composable
    private fun BottomBar(save: () -> Unit, wide: Boolean) {
        Surface(color = MaterialTheme.colorScheme.surfaceContainer) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(2.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    if (!wide) {
                        // Printer and filament, the process settings, the object list: each its own sheet.
                        BarItem("printer", "Printer") { sheet = SHEET_PRINTER }
                        BarItem("cog", "Settings") { sheet = SHEET_SETTINGS }
                        if (tab == TAB_PREPARE) BarItem("menu_obj_cube", "Objects") { sheet = SHEET_OBJECTS }
                    }
                }
                OutputActions(save)
            }
        }
    }

    /** Save G-code and Send (Preview), then Slice: in the bottom strip on phones, the top bar on tablets. */
    @Composable
    private fun OutputActions(save: () -> Unit, wide: Boolean = false) {
        if (tab == TAB_DEVICE || tab == TAB_PRINTABLES) return
        if (tab == TAB_PREVIEW) {
            val pad = PaddingValues(horizontal = if (wide) 24.dp else 16.dp)
            OutlinedButton(enabled = canSend, onClick = save, modifier = Modifier.height(48.dp), contentPadding = pad) { Text(if (wide) "Save G-code" else "Save") }
            FilledTonalButton(enabled = canSend, onClick = { if (moonrakerUrl.isBlank()) connectionDialog = true else sendDialog = true },
                modifier = Modifier.height(48.dp), contentPadding = pad) { Text("Send") }
        }
        Button(enabled = canSlice, onClick = { slice() }, modifier = Modifier.height(48.dp), contentPadding = PaddingValues(horizontal = if (tab == TAB_PREVIEW && !wide) 20.dp else 28.dp)) {
            Text("Slice", style = MaterialTheme.typography.titleMedium)
        }
    }

    /** The selection's tool controls, floating over the bottom of the 3D view so the model stays in sight. */
    @Composable
    private fun ToolCard(modifier: Modifier) {
        val pose = scene.pose ?: return
        val open = toolCardOpen
        val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.38f).dp
        Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 8.dp) {
            Column {
                Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    // Two tabs: the object (left) and the rail's tool (right); tapping one opens the card on it.
                    val toolLabel = if (scene.gizmo == GIZMO_LAYERS) "Layer height" else tools.firstOrNull { it.gizmo == scene.gizmo }?.label ?: "Move"
                    PillTabs(listOf(if (scene.group.isEmpty()) "Object" else "${scene.group.size} objects", toolLabel), if (toolTab) 1 else 0, small = true) { i ->
                        val tool = i == 1
                        if (tool == toolTab) toolCardOpen = !open else { toolTab = tool; toolCardOpen = true }
                    }
                    Spacer(Modifier.weight(1f))
                    LineIconButton(if (open) LineIcons.ChevronDown else LineIcons.ChevronUp, if (open) "Fold" else "Unfold") { toolCardOpen = !open }
                    LineIconButton(LineIcons.Close, "Deselect") { scene.select(-1) }
                }
                // Folded, the panel stays composed at zero height, so its choices (cut options…) survive folding.
                Column(Modifier.then(if (open) Modifier.heightIn(max = maxHeight) else Modifier.height(0.dp)).clipToBounds()
                    .verticalScroll(rememberScrollState()).padding(start = 8.dp, end = 8.dp, bottom = 8.dp)) {
                    if (scene.group.isNotEmpty()) {
                        if (toolTab) GroupTransformPanel(scene, scene.gizmo) else GroupActions(scene, !busy) { status = it }
                    } else if (toolTab) ToolPanel(pose) else ObjectActions(scene, !busy, onArrange = ::arrange, onFillBed = ::fillBed) { exportStlFile(scene.selected, it) }
                }
            }
        }
    }

    @Composable
    private fun ToolPanel(pose: Pose) = when (scene.gizmo) {
        GIZMO_CUT -> CutPanel(scene)
        GIZMO_MEASURE -> MeasurePanel(scene)
        GIZMO_SIMPLIFY -> SimplifyPanel(scene)
        GIZMO_BOOLEAN -> BooleanPanel(scene)
        GIZMO_TEXT -> TextPanel(scene)
        GIZMO_SVG -> SvgPanel(scene)
        GIZMO_BRIM -> BrimEarsPanel(scene)
        GIZMO_SUPPORT, GIZMO_SEAM, GIZMO_FUZZY, GIZMO_COLOR -> PaintPanel(scene)
        GIZMO_LAYERS -> LayersPanel(scene)
        GIZMO_FLATTEN -> Column(Modifier.padding(8.dp)) {
            // Redrawn after each change: laying a face moves the others.
            androidx.compose.runtime.LaunchedEffect(scene.selected, scene.revision) { scene.showFlattenPlanes() }
            androidx.compose.runtime.DisposableEffect(Unit) { onDispose { scene.highlightVolumes(-1, IntArray(0), FloatArray(0)) } }
            Text("Tap a highlighted face of the object to put it on the bed.", style = MaterialTheme.typography.bodySmall)
            scene.flattenError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
        else -> TransformPanel(scene, pose, scene.gizmo) // Move, Rotate, Scale
    }

    /** Objects over their plate's edge or too tall: slicing would refuse them (GLCanvas3D's object_clashed_text). */
    private var clashes by mutableStateOf<List<String>>(emptyList())

    private var closedClashes by mutableStateOf<List<String>>(emptyList())

    /** The last slice's notices (Orca's notifications: errors, conflicts, missing supports, ...); they stay until closed. */
    private var notices by mutableStateOf<List<Notice>>(emptyList())

    /** Orca's notification stack: the plate clash (Prepare only, PLATER_ERROR in Orca), then the slice's notices. */
    @Composable
    private fun Notices() {
        val clash = if (clashes.isEmpty() || tab != TAB_PREPARE || clashes == closedClashes) emptyList() else listOf(Notice(Notice.Level.ERROR,
            "${clashes.joinToString { "\"$it\"" }}: laid over the boundary of the plate or exceeds the height limit (the darker part). " +
                "Move it totally on or off the plate, or tap it and use Scale to fit."))
        // Closing the clash hides it until other objects clash.
        NoticeStack(clash + notices, onClose = { n -> if (n in clash) closedClashes = clashes else notices = notices - n },
            onCloseAll = { notices = emptyList(); closedClashes = clashes },
            onJump = { n -> if (n.obj < scene.objectCount) { tab = TAB_PREPARE; scene.select(n.obj) } })
    }

    /** Status or slicing progress, a small bubble over the 3D view (tap to dismiss a message). */
    @Composable
    private fun StatusBubble(modifier: Modifier) {
        if (progress == null && status.isEmpty()) return
        // Results fade after a while; failures and the first-run hints (no model yet) stay until tapped.
        androidx.compose.runtime.LaunchedEffect(status, progress == null, scene.objectCount > 0) { // a hint goes once a model is added
            if (progress == null && scene.objectCount > 0 && !status.contains("fail", ignoreCase = true)) { delay(6000); status = "" }
        }
        Surface(modifier.clickable(enabled = progress == null) { status = "" }, shape = MaterialTheme.shapes.medium,
            tonalElevation = 2.dp, shadowElevation = 4.dp) {
            Box(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) { StatusLine() }
        }
    }

    private val canSlice get() = !busy && presetNames[Native.PRINTER] != null && scene.objectCount > 0
    private val canSend get() = !busy && plateSliced

    /**
     * The printer's G-code thumbnails, rendered on the GL thread before slicing (Orca renders them when the export asks).
     * Without a render (no GL thread running), the G-code has none.
     */
    private suspend fun renderThumbnails() {
        val sizes = runCatching { Native.thumbnailSizes() }.getOrDefault(IntArray(0))
        val images = if (sizes.isEmpty()) emptyList() else onGlThread { scene.renderer.renderThumbnails(sizes, thumbnailColour()) } ?: emptyList()
        Native.setThumbnails(sizes, images.toTypedArray())
    }

    /** Orca's project pictures (THUMBNAIL_SIZE_3MF): each plate at 512x512; an empty array for a plate with no object. */
    private suspend fun plateThumbnails(): Array<ByteArray> {
        val colour = thumbnailColour()
        val plates = scene.plateCount
        return (onGlThread { (0 until plates).map { scene.renderer.renderThumbnails(intArrayOf(512, 512), colour, it).firstOrNull() ?: ByteArray(0) } }
            ?: emptyList()).toTypedArray()
    }
    private var projectThumbnails = emptyArray<ByteArray>() // rendered when Save project is chosen

    /** The first filament's colour, which thumbnails are drawn in. */
    private fun thumbnailColour(): FloatArray {
        val hex = runCatching { Native.filamentColour() }.getOrDefault("")
        val rgb = Regex("#([0-9A-Fa-f]{6})").find(hex)?.groupValues?.get(1)?.toInt(16)
        return rgb?.let { v -> floatArrayOf((v shr 16 and 255) / 255f, (v shr 8 and 255) / 255f, (v and 255) / 255f) }
            ?: floatArrayOf(0.95f, 0.55f, 0.15f)
    }

    /** Runs [block] on the GL thread; null when it fails or no GL thread answers within 5 s. */
    private suspend fun <T> onGlThread(block: () -> T): T? {
        val done = kotlinx.coroutines.CompletableDeferred<T?>()
        view.queueEvent { done.complete(runCatching(block).getOrNull()) }
        return kotlinx.coroutines.withTimeoutOrNull(5000) { done.await() }
    }

    /** Orca's Slice plate, or Slice all ([all]): every plate in turn, the current one last so the preview shows it. */
    private fun slice(all: Boolean = false) {
        if (!canSlice) return
        busy = true
        status = ""
        notices = emptyList()
        progress = 0 to "Starting"
        val current = scene.currentPlate
        val plates = if (all) (0 until scene.plateCount).filter { it != current } + current else listOf(current)
        // The slice notification needs this on Android 13+; asked once, slicing works either way.
        if (android.os.Build.VERSION.SDK_INT >= 33 && !prefs.getBoolean("asked_notifications", false)) {
            prefs.edit().putBoolean("asked_notifications", true).apply()
            requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 0)
        }
        SliceService.start(this)
        lifecycleScope.launch {
            var label = ""
            val poll = launch {
                var shown = -1
                while (isActive) {
                    val (pct, text) = Native.sliceProgress().split('\t', limit = 2)
                    progress = (pct.toIntOrNull() ?: 0) to label + text
                    if (progress!!.first != shown) { shown = progress!!.first; SliceService.update(this@MainActivity, shown, label + text) }
                    delay(200)
                }
            }
            var result: Result<String> = Result.success("")
            val failed = mutableListOf<String>()
            var empty = 0
            try {
                for ((k, p) in plates.withIndex()) {
                    if (plates.size > 1) {
                        label = "Plate ${p + 1} (${k + 1}/${plates.size}): "
                        scene.selectPlate(p, frame = false)
                    }
                    renderThumbnails()
                    val file = gcodeFile
                    result = withContext(Dispatchers.Default) {
                        // First line: the summary; then one line per notice (Orca's slicing notifications).
                        runCatching {
                            val lines = Native.slice(file.path, modelName).split('\n')
                            val (summary, name) = lines[0].split('\t')
                            gcodeNames[p] = name
                            val plate = if (plates.size > 1) p else -1
                            notices = (notices + lines.drop(1).mapNotNull { Notice.parse(it, plate) }).distinctBy { it.text to it.plate }
                            "Sliced: $summary, ${file.length() / 1024} KB"
                        }
                    }
                    // A failed slice is an error notice that stays until closed, as Orca's slicing error.
                    result.exceptionOrNull()?.message?.takeIf { it != Native.CANCELED && !(plates.size > 1 && it == Native.NOTHING_TO_SLICE) }
                        ?.let { notices = notices + Notice(Notice.Level.ERROR, it.trim(), Native.sliceErrorObject(), if (plates.size > 1) p else -1) }
                    if (result.isSuccess) { validPlates = validPlates + p; keptPlates = keptPlates - p }
                    else if (result.exceptionOrNull()?.message == Native.CANCELED) break
                    else if (plates.size > 1 && result.exceptionOrNull()?.message == Native.NOTHING_TO_SLICE) empty++ // Orca skips empty plates
                    else failed += "plate ${p + 1}: ${result.exceptionOrNull()?.message}"
                }
            } finally {
                SliceService.stop(this@MainActivity) // also when the activity goes away mid-slice
            }
            poll.cancel()
            progress = null
            status = when {
                result.exceptionOrNull()?.message == Native.CANCELED -> "Slicing canceled"
                plates.size == 1 -> result.getOrElse { "Slicing failed" }
                failed.isEmpty() -> "Sliced ${plates.size - empty} plate(s)" + if (empty > 0) ", $empty empty" else ""
                else -> "Sliced ${plates.size - failed.size - empty} of ${plates.size} plates"
            }
            if (plateSliced) tab = TAB_PREVIEW // Orca shows the result right after slicing
            busy = false
        }
    }

    /** Upload every sliced plate (upload only: Klipper prints one file at a time). */
    private fun sendAll() {
        busy = true
        val plates = slicedPlates
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                staleMessage(plates)?.let { return@withContext it }
                val host = Moonraker(moonrakerUrl, moonrakerKey)
                var done = 0
                val error = plates.firstNotNullOfOrNull { p ->
                    runCatching { host.upload(plateGcodeFile(p), plateGcodeName(p), false); done++ }.exceptionOrNull()
                }
                if (error == null) "Uploaded $done plates" else "Upload failed after $done of ${plates.size} plates: ${error.message}"
            }
            busy = false
        }
    }

    /** Orca's "Export all sliced files": each sliced plate's G-code into the chosen folder. */
    private fun exportAllGcode(tree: Uri) {
        val plates = slicedPlates
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                staleMessage(plates) ?: runCatching {
                    val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,
                        android.provider.DocumentsContract.getTreeDocumentId(tree))
                    for (p in plates) {
                        val doc = android.provider.DocumentsContract.createDocument(contentResolver, dir, "text/x.gcode", plateGcodeName(p))
                            ?: error("could not create ${plateGcodeName(p)}")
                        contentResolver.openOutputStream(doc)!!.use { out -> plateGcodeFile(p).inputStream().use { it.copyTo(out) } }
                    }
                    "Saved ${plates.size} plates"
                }.getOrElse { "Save failed: ${it.message}" }
            }
        }
    }

    private fun send(print: Boolean) {
        busy = true
        status = "Uploading…"
        val name = gcodeName
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                staleMessage(listOf(scene.currentPlate)) ?: runCatching { Moonraker(moonrakerUrl, moonrakerKey).upload(gcodeFile, name, print) }
                    .fold({ (path, queued) -> when { !print -> "Uploaded $path"; queued -> "Queued $path: the printer starts it when ready"; else -> "Printing $path" } },
                        { "Upload failed: ${it.message}" })
            }
            busy = false
        }
    }

    /** File > Save project: an Orca .3mf with the plate and the edited settings. */
    private fun exportProject(uri: Uri) {
        busy = true
        lifecycleScope.launch {
            val thumbnails = projectThumbnails
            status = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(cacheDir, "project.3mf")
                    Native.saveProject(tmp.path, thumbnails)
                    contentResolver.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    tmp.delete()
                    withContext(Dispatchers.Main) {
                        recent.remember(uri, write = true); projectOpened()
                        afterProjectSave?.let { afterProjectSave = null; it() }
                    }
                    "Saved project $modelName.3mf"
                }.getOrElse { "Save failed: ${it.message}" }
            }
            busy = false
        }
    }

    private fun exportStl(uri: Uri, obj: Int, drc: Boolean) {
        val ext = if (drc) "drc" else "stl"
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    val tmp = File(cacheDir, "export.$ext")
                    Native.exportStl(tmp.path, obj, drc, appPrefs.drcBits)
                    contentResolver.openOutputStream(uri)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    tmp.delete()
                    "Exported $modelName.$ext"
                }.getOrElse { "Export failed: ${it.message}" }
            }
        }
    }

    /**
     * Orca's Export all objects as STLs / DRCs (Plater::export_stl with multi_stls): one file per object in a picked
     * folder, named after the object without a model extension or leading and trailing dots and spaces.
     * shortcut: each object keeps its place on the bed (Orca takes off the import shift, origin_translation).
     */
    private fun exportObjectFiles(tree: Uri, drc: Boolean) {
        val ext = if (drc) "drc" else "stl"
        val names = readObjectList().map { it.name }
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                runCatching {
                    val dir = android.provider.DocumentsContract.buildDocumentUriUsingTree(tree,
                        android.provider.DocumentsContract.getTreeDocumentId(tree))
                    val tmp = File(cacheDir, "export.$ext")
                    names.forEachIndexed { k, name ->
                        Native.exportStl(tmp.path, k, drc, appPrefs.drcBits)
                        val file = "${objectFileName(name)}.$ext"
                        val doc = android.provider.DocumentsContract.createDocument(contentResolver, dir, "application/octet-stream", file)
                            ?: error("could not create $file")
                        contentResolver.openOutputStream(doc)!!.use { out -> tmp.inputStream().use { it.copyTo(out) } }
                    }
                    tmp.delete()
                    "Exported ${names.size} objects"
                }.getOrElse { "Export failed: ${it.message}" }
            }
        }
    }

    /** Plater::export_stl's get_save_file: the name without model extensions (x.stl.stl too) or edge dots and spaces. */
    private fun objectFileName(name: String): String {
        val exts = listOf(".gcode.3mf", ".zip.amf", ".stl", ".3mf", ".obj", ".step", ".stp", ".amf", ".xml", ".drc", ".ply",
            ".svg", ".oltp", ".gltf", ".glb", ".fbx", ".usd", ".usda", ".usdc", ".usdz", ".abc")
        var base = name
        do {
            base = base.trim('.', ' ')
            val e = exts.firstOrNull { base.endsWith(it, ignoreCase = true) }
            if (e != null) base = base.dropLast(e.length)
        } while (e != null)
        return base.ifEmpty { "object" }
    }

    private fun exportGcode(uri: Uri) {
        lifecycleScope.launch {
            status = withContext(Dispatchers.IO) {
                staleMessage(listOf(scene.currentPlate)) ?: runCatching {
                    contentResolver.openOutputStream(uri)!!.use { out -> gcodeFile.inputStream().use { it.copyTo(out) } }
                    "Saved $gcodeName"
                }.getOrElse { "Save failed: ${it.message}" }
            }
        }
    }

    // ---- keyboard (Orca's desktop shortcuts, for tablets and Chromebooks) ----

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // A text field being edited: keys it leaves (Backspace in an empty field, digits it refuses) are not
        // shortcuts, or Backspace would delete the selected objects.
        if ((getSystemService(INPUT_METHOD_SERVICE) as android.view.inputmethod.InputMethodManager).isAcceptingText)
            return super.onKeyDown(keyCode, event)
        val r = scene.renderer
        val step = if (event.isShiftPressed) 10f else 1f
        val handled = when {
            event.isCtrlPressed -> when (keyCode) {
                KeyEvent.KEYCODE_O -> { confirmClose { openFile() }; true }
                KeyEvent.KEYCODE_S -> { saveProjectFile(); true }
                KeyEvent.KEYCODE_Z -> { if (!busy) scene.undo(redo = event.isShiftPressed); true }
                KeyEvent.KEYCODE_Y -> { if (!busy) scene.undo(redo = true); true }
                KeyEvent.KEYCODE_R -> { slice(); true }
                // Orca's Select all (Ctrl+A): every object on the current plate.
                KeyEvent.KEYCODE_A -> { scene.selectGroup((0 until scene.objectCount).filter { Native.objectPlate(it) == scene.currentPlate }.toSet()); true }
                KeyEvent.KEYCODE_C -> { copied = scene.selected; true }
                KeyEvent.KEYCODE_V -> { if (copied in 0 until scene.objectCount) scene.reload(select = Native.duplicateObject(copied)); true }
                else -> false
            }
            keyCode == KeyEvent.KEYCODE_TAB && event.isShiftPressed -> { toggleSidebar(); true }
            keyCode == KeyEvent.KEYCODE_DEL || keyCode == KeyEvent.KEYCODE_FORWARD_DEL -> { if (scene.group.isNotEmpty()) scene.deleteGroup() else scene.deleteSelected(); true }
            keyCode == KeyEvent.KEYCODE_A && event.isShiftPressed && scene.group.isNotEmpty() -> { status = scene.arrangeGroup(); true } // Arrange selection
            keyCode == KeyEvent.KEYCODE_A && !event.isShiftPressed -> { arrange(); true }
            keyCode == KeyEvent.KEYCODE_Q -> { orient(); true }
            keyCode == KeyEvent.KEYCODE_M -> { scene.showGizmo(GIZMO_MOVE); true }
            keyCode == KeyEvent.KEYCODE_R -> { scene.showGizmo(GIZMO_ROTATE); true }
            keyCode == KeyEvent.KEYCODE_S -> { scene.showGizmo(GIZMO_SCALE); true }
            keyCode == KeyEvent.KEYCODE_C && scene.selected >= 0 -> { scene.showGizmo(GIZMO_CUT); true }
            keyCode == KeyEvent.KEYCODE_U && scene.selected >= 0 -> { scene.showGizmo(GIZMO_MEASURE); true }
            keyCode == KeyEvent.KEYCODE_F && scene.selected >= 0 -> { scene.showGizmo(GIZMO_FLATTEN); true }
            keyCode == KeyEvent.KEYCODE_ESCAPE && scene.selected >= 0 -> { scene.select(-1); true }
            keyCode == KeyEvent.KEYCODE_Z -> { r.fitView(); true }
            keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_6 -> {
                // 0 iso, 1 top, 2 bottom, 3 front, 4 rear, 5 left, 6 right
                val (yaw, pitch) = listOf(-60f to 35f, -90f to 89f, -90f to -89f, -90f to 0f, 90f to 0f, 180f to 0f, 0f to 0f)[keyCode - KeyEvent.KEYCODE_0]
                r.setView(yaw, pitch); true
            }
            keyCode in listOf(KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN) -> {
                val p = scene.pose
                if (p != null) {
                    val dx = when (keyCode) { KeyEvent.KEYCODE_DPAD_LEFT -> -step; KeyEvent.KEYCODE_DPAD_RIGHT -> step; else -> 0f }
                    val dy = when (keyCode) { KeyEvent.KEYCODE_DPAD_DOWN -> -step; KeyEvent.KEYCODE_DPAD_UP -> step; else -> 0f }
                    if (scene.group.isNotEmpty()) scene.applyGroup(scene.groupMatrices(), GroupXf.move(dx, dy, 0f))
                    else scene.applyPose(p.copy(x = p.x + dx, y = p.y + dy))
                }
                p != null
            }
            else -> false
        }
        if (handled) view.requestRender()
        return handled || super.onKeyDown(keyCode, event)
    }

    // ---- UI ----

    /** The 3D view fills the screen; tablets add Orca's sidebar beside it, phones open settings as a sheet on demand. */
    @OptIn(ExperimentalMaterial3Api::class)
    @Composable
    private fun AppShell() {
        val openDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) { recent.remember(uri); load { copyToCache(uri) } }
        }
        val saveDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/x.gcode")) { uri ->
            if (uri != null) exportGcode(uri)
        }
        openFile = { openDocument.launch(arrayOf("*/*")) }
        val openProjectDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) { recent.remember(uri); load(asProject = true) { copyToCache(uri) } }
        }
        openProject = { openProjectDocument.launch(arrayOf("*/*")) }
        val openGcodeDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) loadGcodeFile(uri)
        }
        openGcode = { openGcodeDocument.launch(arrayOf("*/*")) }
        val saveAllTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) exportAllGcode(uri)
        }
        saveAllFiles = { saveAllTree.launch(null) }
        var objectFilesDrc by remember { mutableStateOf(false) }
        val objectFilesTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            if (uri != null) exportObjectFiles(uri, objectFilesDrc)
        }
        exportObjectFilesTo = { drc -> objectFilesDrc = drc; objectFilesTree.launch(null) }
        val addDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            if (uri != null) addModel(uri)
        }
        addFile = { addDocument.launch(arrayOf("*/*")) }
        val replaceDocument = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
            val (obj, vol) = replaceTarget
            if (uri != null && obj >= 0) {
                busy = true
                lifecycleScope.launch {
                    status = withContext(Dispatchers.IO) {
                        runCatching { val f = copyToCache(uri); Native.replaceVolume(obj, vol, f.path, appPrefs.keepPainting); "Replaced with ${f.name}" }
                            .getOrElse { "Error during replacement: ${it.message}" }
                    }
                    scene.reload(select = obj)
                    busy = false
                }
            }
        }
        replaceFile = { obj, vol -> replaceTarget = obj to vol; replaceDocument.launch(arrayOf("*/*")) }
        val configDocuments = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) importConfigs(uris)
        }
        importConfigsFile = { configDocuments.launch(arrayOf("*/*")) }
        val exportConfigsDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
            if (uri != null) exportConfigs(uri)
        }
        exportConfigsFile = { exportConfigsDocument.launch("OrcaDroid configs.zip") }
        val saveProjectDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("model/3mf")) { uri ->
            if (uri != null) exportProject(uri)
            else { // not saved: Orca's Cancel, or with a remembered Yes, on without saving
                val then = afterProjectSave.takeIf { afterProjectSaveOnCancel }
                afterProjectSave = null; afterProjectSaveOnCancel = false
                then?.invoke()
            }
        }
        // The plate pictures are rendered before the picker opens: behind it the GL context may be lost (the emulator's is).
        saveProjectFile = { if (!busy && scene.objectCount > 0) lifecycleScope.launch { projectThumbnails = plateThumbnails(); saveProjectDocument.launch("$modelName.3mf") } }
        val stlDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("model/stl")) { uri ->
            if (uri != null) exportStl(uri, stlObject, false)
        }
        val drcDocument = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
            if (uri != null) exportStl(uri, stlObject, true)
        }
        exportStlFile = { obj, drc ->
            stlObject = obj
            val name = if (obj >= 0) readObjectList().getOrNull(obj)?.name?.substringBeforeLast('.') ?: modelName else modelName
            if (!busy && scene.objectCount > 0) if (drc) drcDocument.launch("$name.drc") else stlDocument.launch("$name.stl")
        }
        val save = { saveDocument.launch(gcodeName) }
        androidx.compose.runtime.LaunchedEffect(Unit) { while (true) { kotlinx.coroutines.delay(appPrefs.backupInterval * 1000L); backup() } }
        closeQuestion?.let { then ->
            androidx.compose.material3.AlertDialog(onDismissRequest = { closeQuestion = null }, title = { Text("Save") },
                text = { Column {
                    Text("The current project has unsaved changes. Would you like to save before continuing?")
                    Row(Modifier.fillMaxWidth().clickable { rememberChoice = !rememberChoice }, verticalAlignment = Alignment.CenterVertically) {
                        androidx.compose.material3.Checkbox(rememberChoice, { rememberChoice = it })
                        Text("Remember my choice.")
                    }
                } },
                confirmButton = { Row {
                    TextButton(onClick = { closeQuestion = null; rememberChoice = false }) { Text("Cancel") }
                    TextButton(onClick = {
                        if (rememberChoice) appPrefs.saveProjectChoice = "no"
                        closeQuestion = null; rememberChoice = false; then()
                    }) { Text("No") }
                    TextButton(onClick = {
                        if (rememberChoice) appPrefs.saveProjectChoice = "yes"
                        closeQuestion = null; rememberChoice = false; afterProjectSave = then; saveProjectFile()
                    }) { Text("Yes") }
                } })
        }
        if (preferencesDialog) PreferencesDialog(appPrefs, viewTypes(this), onGraphics = { g ->
            g.nativeKeys().forEach { (k, v) -> Native.appConfigSet(k, v) }
            scene.renderer.graphics = g; graphics = g; view.requestRender()
        }) { preferencesDialog = false }
        if (restoreQuestion) androidx.compose.material3.AlertDialog(onDismissRequest = {}, title = { Text("Restore") },
            text = { Text("Previously unsaved items have been detected. Do you want to restore them?") },
            confirmButton = { TextButton(onClick = {
                restoreQuestion = false
                val name = backupFile.name()
                // Under its own name, so the plate keeps it; the backup stays until the project is saved.
                // Backed up again at the next tick; unsaved until saved.
                load(asProject = true, then = { backedUp = ""; savedState = "" }) {
                    File(cacheDir, "$name.3mf").also { backupFile.file.copyTo(it, overwrite = true) }
                }
            }) { Text("Yes") } },
            dismissButton = { TextButton(onClick = { restoreQuestion = false; backupFile.delete() }) { Text("No") } })
        val wide = LocalConfiguration.current.screenWidthDp >= 600
        val shown = plateSliced || scene.currentPlate in keptPlates
        val previewing = tab == TAB_PREVIEW && shown
        // A plate sliced earlier shows its own result again (the preview holds one at a time).
        androidx.compose.runtime.LaunchedEffect(scene.currentPlate, shown) { if (shown) Native.showPlateResult(scene.currentPlate) }
        // Orca's per-plate Print::apply after changes: which plates' slices still hold, once edits settle (a drag is
        // many revisions; the check copies the model).
        androidx.compose.runtime.LaunchedEffect(scene.revision, settingsRevision, filaments, scene.plateCount, busy) {
            if (gcodeOnly && scene.objectCount > 0) gcodeOnly = false // objects added: the G-code is no longer the plate's
            if (busy || validPlates.isEmpty() && keptPlates.isEmpty()) return@LaunchedEffect
            kotlinx.coroutines.delay(300)
            val plates = validPlates + keptPlates
            val onlyTicks = keptState == editState() // nothing but layer-slider changes since they were kept
            val (valid, kept) = withContext(Dispatchers.Default) {
                val valid = plates.filter { Native.plateSliced(it) }.toSet()
                valid to (plates - valid).filter { (onlyTicks && it in keptPlates) || Native.plateToolpathsKept(it) }.toSet()
            }
            validPlates = valid; keptPlates = kept
        }
        // The objects' filament colours for the project thumbnails (the 3D view colours each part itself, in Orca's GLVolumes;
        // shortcut: in the thumbnails a part on another filament is drawn in its object's colour).
        // The prime tower follows the objects (its height), the filaments, the plate and the settings.
        androidx.compose.runtime.LaunchedEffect(scene.revision, filaments, settingsRevision, scene.currentPlate) { scene.refreshWipeTower() }
        androidx.compose.runtime.LaunchedEffect(scene.revision, filaments) {
            val cols = filaments.map { hexColour(it.colour).let { c -> floatArrayOf(c.red, c.green, c.blue) } }
            scene.renderer.objectColors = runCatching { readObjectList() }.getOrDefault(emptyList()).map { cols.getOrNull(it.extruder - 1) ?: floatArrayOf(0.95f, 0.55f, 0.15f) }
            view.requestRender()
        }
        androidx.compose.runtime.SideEffect {
            if (scene.renderer.preview != previewing) {
                scene.renderer.preview = previewing
                if (previewing) scene.select(-1) // objects are not editable in the preview
                view.requestRender()
            }
        }
        androidx.compose.runtime.LaunchedEffect(scene.selected, scene.toolEnded) { toolCardOpen = false }
        // Orca's ObjectClashed warning, live: rechecked a moment after each edit or printer change.
        androidx.compose.runtime.LaunchedEffect(scene.revision, settingsRevision, scene.objectCount) {
            delay(300)
            clashes = if (scene.objectCount == 0) emptyList() else withContext(Dispatchers.Default) { runCatching { Native.clashes().toList() }.getOrDefault(emptyList()) }
        }
        androidx.compose.runtime.LaunchedEffect(scene.notice) { if (scene.notice.isNotEmpty()) { status = scene.notice; scene.notice = "" } }
        // The printer is about to be used: Device tab, connection test, sending.
        androidx.compose.runtime.LaunchedEffect(tab == TAB_DEVICE || connectionDialog || sendDialog) {
            if (tab == TAB_DEVICE || connectionDialog || sendDialog) askLocalNetwork()
        }
        // Back leaves the tool first, like Esc: deselecting ends it (only then does Back leave the app).
        androidx.activity.compose.BackHandler(enabled = tab == TAB_PREPARE && scene.selected >= 0) { scene.select(-1) }
        androidx.activity.compose.BackHandler(enabled = tab == TAB_PRINTABLES && printables.canGoBack) { printables.view.goBack() }
        // One GL view for both layouts: moved, not recreated, when the layout switches (rotation, fold).
        val viewport = remember { movableContentOf { AndroidView(factory = { view },
            // Clipped: Android 11's SurfaceView punches its hole with an unbounded drawColor(CLEAR), which without a clip
            // wiped everything drawn before it (top bar, sidebar, status bar strip went black on a Black Shark 4).
            modifier = Modifier.fillMaxSize().clipToBounds()) } }
        // The 3D view with what floats over it: plates on top, status and the tool's controls at the bottom.
        val canvas = @Composable {
            // The camera centres on the part of the view the rail and the tool card leave free.
            var railW by remember { mutableIntStateOf(0) }
            var cardH by remember { mutableIntStateOf(0) }
            var previewCardH by remember { mutableIntStateOf(0) }
            val density = androidx.compose.ui.platform.LocalDensity.current
            val pad = with(density) { 8.dp.toPx() }
            val prepare = tab == TAB_PREPARE
            // Animated, so the model glides when the card opens or closes instead of jumping.
            // Preview: its layer slider on the right and the moves slider at the bottom.
            val sliders = with(density) { 64.dp.toPx() }
            val right by androidx.compose.animation.core.animateFloatAsState(
                if (prepare) railW + pad else if (previewing) sliders else 0f, label = "insetRight")
            val bottom by androidx.compose.animation.core.animateFloatAsState(
                if (prepare && scene.pose != null) cardH + pad else if (previewing) sliders + previewCardH else 0f, label = "insetBottom")
            val insets = right to bottom
            val dark = androidx.compose.foundation.isSystemInDarkTheme()
            androidx.compose.runtime.SideEffect {
                if (scene.renderer.insets != insets || scene.renderer.dark != dark) {
                    scene.renderer.insets = insets; scene.renderer.dark = dark; view.requestRender()
                }
            }
            Box(Modifier.fillMaxSize()) {
                viewport()
                if (graphics.fpsOverlay || graphics.timings)
                    FrameStats(scene.renderer, graphics, Modifier.align(Alignment.TopStart).padding(top = 64.dp, start = 8.dp)) // Orca: top right, where the rail is here
                if (tab == TAB_PREVIEW) PreviewOverlay(!previewing, onTicksChanged = {
                    scene.changed()
                    if (shown) { keptPlates = keptPlates + scene.currentPlate; keptState = editState() }
                    Native.showPlateResult(scene.currentPlate) // a filament change is drawn already, see repaint_filament_changes
                    view.requestRender()
                }, onCardHeight = { previewCardH = it }) { action ->
                    view.queueEvent { action(); view.requestRender() } }
                if (tab == TAB_PREPARE && (scene.objectCount > 0 || scene.undoSteps.first > 0)) PlateBar()
                emptyMenuAt?.let { at ->
                    Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(at.x.toInt(), at.y.toInt()) }.size(1.dp)) {
                        AddMenu(true, plate = true) { emptyMenuAt = null }
                    }
                }
                objectMenuAt?.let { at ->
                    if (scene.selected < 0) objectMenuAt = null
                    else Box(Modifier.offset { androidx.compose.ui.unit.IntOffset(at.x.toInt(), at.y.toInt()) }.size(1.dp)) {
                        ObjectMenu { objectMenuAt = null }
                    }
                }
                ObjectMenuDialog()
                if (tab == TAB_PREPARE && scene.selected >= 0 && scene.gizmo == GIZMO_MEASURE) MeasureLabels(scene)
                if (tab == TAB_PREPARE && scene.selected >= 0 && scene.gizmo == GIZMO_CUT) CutLabel(scene)
                if (tab == TAB_PREPARE) ToolRail(Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 6.dp, bottom = 8.dp)
                    .onSizeChanged { railW = it.width })
                // Left of the rail, so the two never overlap.
                Column(Modifier.align(Alignment.BottomStart).widthIn(max = 560.dp).padding(start = 8.dp, top = 8.dp, bottom = 8.dp,
                    end = if (tab == TAB_PREPARE) with(LocalDensity.current) { railW.toDp() } + 12.dp else 8.dp).padding(bottom = if (tab == TAB_PREVIEW) 56.dp + with(LocalDensity.current) { previewCardH.toDp() } else 0.dp), // above the moves slider and card
                    verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Notices()
                    if (!wide && tab != TAB_HOME) StatusBubble(Modifier)
                    if (tab == TAB_PREPARE) ToolCard(Modifier.fillMaxWidth().onSizeChanged { cardH = it.height })
                }
            }
        }

        Column(Modifier.fillMaxSize().safeDrawingPadding()) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 10.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                // Tabs take the leftover width on phones; File keeps its one line.
                if (wide && (tab == TAB_PREPARE || tab == TAB_PREVIEW)) LineIconButton(if (sidebarOpen) LineIcons.ChevronLeft else LineIcons.ChevronRight,
                    if (sidebarOpen) "Collapse sidebar" else "Expand sidebar") { toggleSidebar() }
                RoundIconButton("tab_home_active", "Home", selected = tab == TAB_HOME) { tab = TAB_HOME }
                // Icons only (Prepare, Preview, Device, Models), on every screen.
                PillTabs(List(4) { "" }, if (tab == TAB_HOME) -1 else tab,
                    icons = listOf("tab_3d_active", "tab_preview_active", "tab_monitor_active", "tab_design_active")) { tab = it }
                Spacer(Modifier.weight(1f))
                FileMenu()
                if (wide && tab != TAB_HOME && tab != TAB_PRINTABLES) OutputActions(save, wide = true) // tablets: no bottom strip, the sidebar has settings and objects
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
                if (wide) Row(Modifier.fillMaxSize()) {
                    // Tablets keep Orca's sidebar: it sits beside the model, not over it.
                    if (sidebarOpen) Column(Modifier.width(360.dp).fillMaxHeight().verticalScroll(rememberScrollState()).padding(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        StatusLine()
                        PresetsCard()
                        if (tab == TAB_PREPARE) ObjectList(scene, !busy)
                        ProcessSettings()
                    }
                    Box(Modifier.weight(1f).fillMaxHeight()) { canvas() }
                } else canvas()
                if (tab == TAB_DEVICE) DeviceTab(printerWebUi.ifBlank { null }?.let(::deviceWebUi) ?: deviceUrl(moonrakerUrl), onSetup = { connectionDialog = true })
                if (tab == TAB_PRINTABLES) PrintablesTab(printables, download, downloadName, onCancelDownload = { downloadCancelled = true })
                if (tab == TAB_HOME) HomePage()
            }
            if ((tab == TAB_PREPARE || tab == TAB_PREVIEW) && !wide) BottomBar(save, wide)
        }

        zipChoice?.let { (zip, models) ->
            ZipChooser(zip.name, models, onDismiss = { zipChoice = null }) { picked -> zipChoice = null; loadFromZip(zip, picked) }
        }
        // Phones: settings and the object list only when asked for, as a sheet the model shows above.
        if (!wide && sheet != SHEET_NONE) ModalBottomSheet(onDismissRequest = { sheet = SHEET_NONE }) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)) {
                when (sheet) {
                    SHEET_PRINTER -> PresetsCard()
                    SHEET_SETTINGS -> ProcessSettings()
                    else -> ObjectList(scene, !busy)
                }
            }
        }

        picker?.let { p -> PickerDialog(p, onClose = { picker = null }) }
        if (settingsDialog >= 0) SettingsDialog(settingsDialog)
        if (saveDialog >= 0) {
            val type = saveDialog
            var saved by remember(type) { mutableStateOf(false) }
            androidx.compose.runtime.key(type) {
                SavePresetDialog(remember(type) { suggestedName(type) }, onDismiss = {
                    // Closing after a save continues a waiting preset switch; Cancel abandons it.
                    val next = afterSave.takeIf { saved }
                    saveDialog = -1
                    afterSave = null
                    next?.invoke()
                }) { name -> savePreset(type, name).also { saved = it == null } }
            }
        }
        unsaved?.let { u ->
            UnsavedChangesDialog(u, presetNames[u.type].orEmpty(), onDismiss = { unsaved = null },
                onSave = {
                    unsaved = null
                    // Each modified preset in turn (a printer switch drops all three), then the switch.
                    val types = if (u.type == Native.PRINTER) (0..2).filter { dirty[it] > 0 } else listOf(u.type)
                    fun saveNext(rest: List<Int>) {
                        if (rest.isEmpty()) { u.select(false); refreshPresets(); return }
                        afterSave = { saveNext(rest.drop(1)) }
                        saveDialog = rest.first()
                    }
                    saveNext(types)
                },
                onTransfer = { keys ->
                    unsaved = null
                    if (u.type == Native.PRINTER) {
                        for ((t, k) in keys) Native.cacheTransfer(t, k.toTypedArray())
                        u.select(true)
                    } else {
                        // Unticked edits are dropped: back to the saved values, so the transfer moves only the ticked ones.
                        val moved = keys[u.type].orEmpty().toSet()
                        Native.dirtyOptions(u.type).map { it.substringBefore('\u001e') }.filter { it !in moved }
                            .forEach { Native.revertOption(u.type, it) }
                        u.select(true)
                        copyIfSystem(u.type)
                    }
                    refreshPresets()
                },
                onDiscard = { unsaved = null; u.select(false); refreshPresets() })
        }
        projectQuestion?.let { q ->
            val done = { how: OpenAs? -> projectQuestion = null; q.answer.complete(how) }
            val other = q.current != null && q.current != q.printer
            androidx.compose.material3.AlertDialog(
                onDismissRequest = { done(null) },
                title = { Text("Open ${q.file}") },
                text = {
                    Text("This project was set up for the printer \"${q.printer}\"" +
                        (if (q.current != null && q.current != q.printer) "; yours is \"${q.current}\"." else ".") +
                        "\n\nOpen as project: its objects with its settings" +
                        (if (q.current != q.printer) ", switching to its printer." else ".") +
                        "\nImport geometry only: its objects with your current settings." +
                        (if (other) "\nOpen with my printer: as a project, its process and filament changes moved onto your printer's presets." else ""))
                },
                confirmButton = {
                    Column(horizontalAlignment = Alignment.End) {
                        TextButton(onClick = { done(OpenAs.GEOMETRY) }) { Text("Import geometry only") }
                        TextButton(onClick = { done(OpenAs.PROJECT) }) { Text("Open as project") }
                        if (other) TextButton(onClick = { done(OpenAs.MY_PRINTER) }) { Text("Open with my printer") }
                        TextButton(onClick = { done(null) }) { Text("Cancel") }
                    }
                },
            )
        }
        if (sendDialog) SendDialog(gcodeName, moonrakerUrl, onDismiss = { sendDialog = false },
            onUpload = ::send, onConnection = { connectionDialog = true },
            allPlates = slicedPlates.size.takeIf { it > 1 }, onUploadAll = ::sendAll)
        importReport?.let { text ->
            androidx.compose.material3.AlertDialog(onDismissRequest = { importReport = null }, title = { Text("Import configs") },
                text = { Text(text, Modifier.verticalScroll(rememberScrollState())) },
                confirmButton = { TextButton(onClick = { importReport = null }) { Text("OK") } })
        }
                if (connectionDialog) ConnectionDialog(moonrakerUrl, moonrakerKey, onDismiss = { connectionDialog = false }) { url, key ->
            if (saveConnection(url, key) && canSend) sendDialog = true
        }
    }

    @Composable
    private fun HomeMenuItem(image: String, title: String, line: String, modifier: Modifier, onClick: () -> Unit) {
        val bitmap = remember(image) { assets.open("icons/$image").use { android.graphics.BitmapFactory.decodeStream(it) }.asImageBitmap() }
        Row(modifier.clip(MaterialTheme.shapes.medium).background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable(enabled = !busy, onClick = onClick).padding(12.dp).alpha(if (busy) 0.4f else 1f),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            androidx.compose.foundation.Image(bitmap, null, Modifier.size(48.dp))
            Column {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1)
                Text(line, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }

    /** Orca's Home page: New project, Open project and the recent projects with their pictures. Shown at launch. */
    @Composable
    private fun HomePage() {
        val recentList = remember(recent.revision) { recent.list() }
        Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface).padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)) {
            // Orca's Home menu items: its picture, the title and a line under it.
            Row(Modifier.widthIn(max = 640.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                HomeMenuItem("home_i4.png", "New Project", "Create new project", Modifier.weight(1f)) { confirmClose {
                    if (scene.objectCount > 0 || gcodeOnly) newProject()
                    tab = TAB_PREPARE
                } }
                HomeMenuItem("home_i5.png", "Open Project", "3mf", Modifier.weight(1f)) { confirmClose { openProject() } }
            }
            if (scene.objectCount > 0) TextButton(onClick = { tab = TAB_PREPARE }) { Text("Back to $modelName") }
            if (status.startsWith("Failed") || status.endsWith("no longer available")) Text(status, color = MaterialTheme.colorScheme.error)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Recent projects", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                if (recentList.isNotEmpty()) TextButton(onClick = { recent.clear() }) { Text("Clear") }
            }
            if (recentList.isEmpty()) Text("Projects you open or save show here.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            androidx.compose.foundation.lazy.grid.LazyVerticalGrid(androidx.compose.foundation.lazy.grid.GridCells.Adaptive(150.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                items(recentList.size) { i ->
                    val (uri, name) = recentList[i]
                    val thumb by androidx.compose.runtime.produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, uri) {
                        value = withContext(Dispatchers.IO) { recent.thumbnail(uri)?.asImageBitmap() }
                    }
                    Card(onClick = { if (!busy) confirmClose { openRecent(uri, name) } }) {
                        Box(Modifier.fillMaxWidth().height(150.dp).background(MaterialTheme.colorScheme.surfaceContainerHighest),
                            contentAlignment = Alignment.Center) {
                            thumb?.let { androidx.compose.foundation.Image(it, null, Modifier.fillMaxSize()) }
                                ?: Text("3MF", color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(name.removeSuffix(".3mf"), Modifier.padding(8.dp), maxLines = 2, overflow = TextOverflow.Ellipsis,
                            style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    /** Orca's File menu, the parts that apply here: open a model or project, save the project. */
    @Composable
    private fun FileMenu() {
        var open by remember { mutableStateOf(false) }
        Box {
            RoundIconButton("menu_open", "File", enabled = !busy) { open = true }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                DropdownMenuItem(text = { Text("New project") }, enabled = scene.objectCount > 0 || gcodeOnly, onClick = {
                    open = false; confirmClose { newProject() }
                })
                // Orca's Edit > Delete all: the objects go, plates and settings stay (undo brings them back).
                DropdownMenuItem(text = { Text("Delete all") }, enabled = scene.objectCount > 0, onClick = {
                    open = false; Native.deleteAll(); scene.clearMeasure(); scene.reload()
                })
                DropdownMenuItem(text = { Text("Open…") }, onClick = { open = false; confirmClose { openFile() } })
                DropdownMenuItem(text = { Text("Open G-code…") }, enabled = !busy, onClick = { open = false; confirmClose { openGcode() } })
                DropdownMenuItem(text = { Text("Recent projects…") }, enabled = recent.list().isNotEmpty(),
                    onClick = { open = false; recentDialog = true })
                DropdownMenuItem(text = { Text("Save project…") }, enabled = scene.objectCount > 0, onClick = { open = false; saveProjectFile() })
                DropdownMenuItem(text = { Text("Preferences…") }, onClick = { open = false; preferencesDialog = true })
                DropdownMenuItem(text = { Text("Export all objects as one STL…") }, enabled = scene.objectCount > 0, onClick = { open = false; exportStlFile(-1, false) })
                DropdownMenuItem(text = { Text("Export all objects as STLs…") }, enabled = scene.objectCount > 0, onClick = { open = false; exportObjectFilesTo(false) })
                DropdownMenuItem(text = { Text("Export all objects as one DRC…") }, enabled = scene.objectCount > 0, onClick = { open = false; exportStlFile(-1, true) })
                DropdownMenuItem(text = { Text("Export all objects as DRCs…") }, enabled = scene.objectCount > 0, onClick = { open = false; exportObjectFilesTo(true) })
                DropdownMenuItem(text = { Text("Import configs…") }, enabled = presetNames[Native.PRINTER] != null,
                    onClick = { open = false; importConfigsFile() })
                DropdownMenuItem(text = { Text("Export configs…") }, enabled = presetNames[Native.PRINTER] != null,
                    onClick = { open = false; exportConfigsFile() })
                DropdownMenuItem(text = { Text("Calibration…") }, onClick = { open = false; calibrationDialog = true })
            }
        }
        overwriteQuestion?.let { (name, answer) ->
            // Orca's wording; dismissing answers No, its default button.
            androidx.compose.material3.AlertDialog(onDismissRequest = { answer.complete(0) }, title = { Text("Overwrite config") },
                text = { Text("A config exists with the same name: $name. Do you want to overwrite it?") },
                confirmButton = { Column(horizontalAlignment = Alignment.End) {
                    TextButton(onClick = { answer.complete(1) }) { Text("Yes") }
                    TextButton(onClick = { answer.complete(0) }) { Text("No") }
                    TextButton(onClick = { answer.complete(3) }) { Text("Yes to All") }
                    TextButton(onClick = { answer.complete(2) }) { Text("No to All") }
                } })
        }
        if (recentDialog) {
            var list by remember { mutableStateOf(recent.list()) }
            androidx.compose.material3.AlertDialog(onDismissRequest = { recentDialog = false }, title = { Text("Recent projects") },
                text = {
                    Column(Modifier.verticalScroll(rememberScrollState())) {
                        list.forEach { (uri, name) ->
                            TextButton(onClick = { recentDialog = false; confirmClose { openRecent(uri, name) } }, modifier = Modifier.fillMaxWidth()) { Text(name, Modifier.fillMaxWidth(), maxLines = 1, overflow = TextOverflow.Ellipsis) }
                        }
                    }
                },
                confirmButton = { TextButton(onClick = { recentDialog = false }) { Text("Close") } },
                dismissButton = { TextButton(onClick = {
                    recent.clear(); list = emptyList(); recentDialog = false
                }) { Text("Clear") } })
        }
        if (calibrationDialog) CalibrationDialog(onDismiss = { calibrationDialog = false },
            onFlow = { type, pattern -> calibrationDialog = false; calibrate(Calibration.FLOW_RATE) { Native.calibrateFlow(type, pattern) } },
            onMotion = { test, model, start, end, fx0, fx1, fy0, fy1, shaper -> calibrationDialog = false
                calibrate(test) { Native.calibrateMotion(test.mode, model, start, end, fx0, fx1, fy0, fy1, shaper) } },
        ) { test, mode, start, end, step, resize, accels, speeds ->
            calibrationDialog = false
            calibrate(test) { Native.calibrate(mode, start, end, step, resize, accels, speeds) }
        }
    }

    @Composable
    private fun StatusLine() {
        val p = progress
        if (p != null) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("${p.first}% ${p.second}", Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    TextButton(onClick = { Native.cancelSlice() }) { Text("Cancel") }
                }
                LinearProgressIndicator(progress = { p.first / 100f }, modifier = Modifier.fillMaxWidth())
            }
        } else if (status.isNotEmpty()) {
            Text(status, style = MaterialTheme.typography.bodyMedium)
        }
    }

    /** Printer and filament (Orca's sidebar top); the process is picked in its settings header, as Orca's Process section. */
    @Composable
    private fun PresetsCard() {
        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp)) {
                PresetRow("Printer", presetNames[Native.PRINTER] ?: "Choose…", Native.PRINTER, !busy, ::pickPrinter)
                if (presetNames[Native.FILAMENT] != null) FilamentList()
            }
        }
        if (colourFor >= 0) ColourDialog(filaments.getOrNull(colourFor)?.colour.orEmpty(), onDismiss = { colourFor = -1 }) { hex ->
            Native.setFilamentColour(colourFor, hex); filamentsChanged()
        }
    }

    /**
     * Orca's sidebar Filament section: one row per filament (colour, preset), "+" adds one and "✕" removes it.
     * Edit opens that filament's settings; edits belong to its preset, so filaments on the same preset share them, as in Orca.
     */
    @Composable
    private fun FilamentList() {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Filament", Modifier.weight(1f), style = MaterialTheme.typography.labelMedium)
            TextButton(enabled = !busy, onClick = { Native.addFilament(); filamentsChanged() }) { Text("+ Add") }
        }
        val editing = remember(filaments, presetNames) { Native.editedFilament() }
        filaments.forEachIndexed { i, f ->
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilamentSwatch(i, f.colour) { if (!busy) colourFor = i }
                val edited = f.preset == presetNames[Native.FILAMENT] // shows the tab's edits
                val name = if (i == editing) presetNames[Native.FILAMENT].orEmpty() else f.preset
                // The mark is its own text so a long preset name cannot ellipsize it away.
                Row(Modifier.weight(1f).clickable(enabled = !busy) {
                    if (i == editing) pickPreset(Native.FILAMENT, "Filament ${i + 1}")
                    else picker = presetPicker(Native.FILAMENT, "Filament ${i + 1}") { n -> Native.setFilament(i, n); filamentsChanged() }
                }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (Native.isSystemPreset(Native.FILAMENT, name)) LockMark(Modifier.padding(end = 6.dp))
                    Text(Native.presetLabel(Native.FILAMENT, name), Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.primary)
                    if (edited && dirty[Native.FILAMENT] > 0) Text(" (modified)", style = MaterialTheme.typography.labelSmall, maxLines = 1)
                }
                TextButton(enabled = !busy, onClick = {
                    // Another preset to show: ask about unsaved edits first, as Orca does when the tab switches.
                    switchPreset(Native.FILAMENT, f.preset) { transfer -> Native.editFilament(i, transfer); settingsDialog = Native.FILAMENT }
                }) { Text("Edit") }
                if (filaments.size > 1) TextButton(enabled = !busy, onClick = { Native.deleteFilament(i); filamentsChanged() }) { Text("✕") }
            }
        }
    }

    /** Orca shows the process settings right in the sidebar. */
    @Composable
    private fun ProcessSettings() {
        val name = presetNames[Native.PROCESS] ?: return
        // One row, as Orca's Process title bar: the preset, the mode switch and save.
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Row(Modifier.weight(1f).clickable(enabled = !busy) { pickPreset(Native.PROCESS, "Process") }, verticalAlignment = Alignment.CenterVertically) {
                if (Native.isSystemPreset(Native.PROCESS, name)) LockMark(Modifier.padding(end = 6.dp))
                Text("$name ▾", style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            FavouriteStar(Native.PROCESS)
            ModeMenu(mode) { mode = it; prefs.edit().putInt("mode", it).apply() }
            val ink = MaterialTheme.colorScheme.onSurface
            val save = remember(ink) { SvgIcons.get(this@MainActivity, "menu_save", ink) }
            androidx.compose.material3.IconButton(enabled = !busy, onClick = { saveDialog = Native.PROCESS }) {
                androidx.compose.material3.Icon(save, "Save as…", Modifier.size(22.dp), tint = androidx.compose.ui.graphics.Color.Unspecified)
            }
            if (Native.isUserPreset(Native.PROCESS)) TextButton(enabled = !busy, onClick = { deletePreset(Native.PROCESS) }) { Text("Delete") }
        }
        LockedNote(Native.PROCESS)
        SettingsPanel(this, Native.PROCESS, mode, settingsRevision) { settingChanged(Native.PROCESS) }
    }

    /** Printer or filament settings, full screen (Orca opens them from the edit icon next to the preset). */
    @Composable
    private fun SettingsDialog(type: Int) {
        androidx.compose.ui.window.Dialog(onDismissRequest = { settingsDialog = -1 },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)) {
            androidx.compose.material3.Surface(Modifier.fillMaxSize()) {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val which = if (type == Native.FILAMENT && filaments.size > 1) "Filament ${Native.editedFilament() + 1}: " else ""
                        if (presetNames[type]?.let { Native.isSystemPreset(type, it) } == true) LockMark(Modifier.padding(end = 8.dp).size(18.dp))
                        Text(which + presetNames[type].orEmpty(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        FavouriteStar(type)
                        if (dirty[type] > 0) TextButton(onClick = {
                            Native.revertOption(type, null); settingsRevision++; settingChanged(type)
                        }) { Text("Revert all") }
                        TextButton(onClick = { settingsDialog = -1 }) { Text("Done") }
                    }
                    LockedNote(type)
                    PresetActions(type)
                    ModeSwitch(mode) { mode = it; prefs.edit().putInt("mode", it).apply() }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        SettingsPanel(this@MainActivity, type, mode, settingsRevision) { settingChanged(type) }
                    }
                }
            }
        }
    }

    @Composable
    private fun LockedNote(type: Int) {
        // A maker's profile is never changed (copyIfSystem): say so before the first edit makes the copy.
        if (presetNames[type]?.let { Native.isSystemPreset(type, it) } != true) return
        Text("Maker profile: your first change is saved as your own copy.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    @Composable
    private fun PresetRow(label: String, value: String, type: Int, enabled: Boolean, onClick: () -> Unit) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // Plain clickable row: a TextButton's pill shape clips the first letters of left-aligned text.
            Column(Modifier.weight(1f).clickable(enabled = enabled, onClick = onClick).padding(vertical = 6.dp)) {
                Text(label, style = MaterialTheme.typography.labelMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (presetNames[type]?.let { Native.isSystemPreset(type, it) } == true) LockMark(Modifier.padding(end = 6.dp))
                    Text(if (dirty[type] > 0) "$value (modified)" else value, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        color = MaterialTheme.colorScheme.primary)
                }
            }
            if (type != Native.PROCESS && presetNames[type] != null) TextButton(enabled = enabled, onClick = { settingsDialog = type }) { Text("Edit") }
        }
    }

    /** libslic3r needs a real path with the model's extension: copy the document into the cache. */
    private fun displayName(uri: Uri): String? = (contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    } ?: uri.lastPathSegment)?.let { File(it).name }

    private fun copyToCache(uri: Uri): File {
        var name = displayName(uri) ?: "model" // .name drops any path in a hostile display name
        if ('.' !in name) { // some apps hand out names without extension: take it from the MIME type
            val type = contentResolver.getType(uri).orEmpty()
            name += when { "3mf" in type || "3dmanufacturing" in type -> ".3mf"; "obj" in type -> ".obj"; else -> ".stl" }
        }
        val file = File(cacheDir, name)
        contentResolver.openInputStream(uri)!!.use { input -> file.outputStream().use { input.copyTo(it) } }
        return file
    }
}

private const val TAB_PREPARE = 0
private const val TAB_PREVIEW = 1
private const val TAB_DEVICE = 2
private const val TAB_PRINTABLES = 3 // after Device: the pill tabs' index is the tab
private const val TAB_HOME = 4
private const val SHEET_NONE = 0
private const val SHEET_SETTINGS = 1
private const val SHEET_OBJECTS = 2
private const val SHEET_PRINTER = 3

/** GLCanvas3D's FPS overlay and render timings, top left of the 3D view, updated twice a second. */
@Composable
private fun FrameStats(renderer: ModelRenderer, g: Graphics, modifier: Modifier) {
    var text by remember { mutableStateOf("") }
    androidx.compose.runtime.LaunchedEffect(g) {
        var frames = renderer.frames
        while (true) {
            kotlinx.coroutines.delay(500)
            val now = renderer.frames
            text = listOfNotNull(
                // The app redraws the 3D scene in every frame it presents: both counts are the same.
                if (g.fpsOverlay) "FPS: ${(now - frames) * 2}\n3D: ${(now - frames) * 2}" else null,
                if (g.timings) String.format(java.util.Locale.US, "CPU %.1f ms\nGPU %.1f ms", renderer.cpuMs, renderer.gpuMs) else null,
            ).joinToString("\n")
            frames = now
        }
    }
    Text(text, modifier.background(Color.Black.copy(alpha = 0.5f), androidx.compose.foundation.shape.RoundedCornerShape(4.dp)).padding(6.dp),
        color = Color.White, style = MaterialTheme.typography.labelSmall)
}
