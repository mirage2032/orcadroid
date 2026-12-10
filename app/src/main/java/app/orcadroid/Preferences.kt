package app.orcadroid

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * Orca's Graphics preferences and the touch-relevant Camera ones, under its app_config keys and defaults
 * (AppConfig::set_defaults). shortcut: "Reuse the 3D scene while idle" and "Skip unchanged frames" are not offered: the
 * app draws a frame only when the scene changes. No 3D scene benchmark, no free camera (the camera is a yaw/pitch orbit).
 */
data class Graphics(
    val realistic: Boolean = false, val phong: Boolean = true, val realisticPreview: Boolean = false, val ssao: Boolean = false,
    val shadows: String = "off", val gloss: Boolean = true, val smoothNormals: Boolean = false,
    val msaa: Int = 4, val fxaa: Boolean = false,
    val fpsCap: Int = 0, val fpsOverlay: Boolean = false, val timings: Boolean = false,
    // OrcaDroid's default: by filament also with one (Orca's "auto" shows one filament by line type).
    val defaultView: String = "color_print", val dim: Boolean = false, val dimBrightness: Int = 40, val translucent: Boolean = true,
    val orbitMult: Float = 1f, val zoomToMouse: Boolean = false, val reverseZoom: Boolean = false,
) {
    /** The keys Orca's own GL code reads (Native.appConfigSet). */
    fun nativeKeys() = mapOf(
        "opengl_realistic_mode" to realistic, "opengl_realistic_phong" to phong, "opengl_realistic_preview" to realisticPreview,
        "opengl_phong_ssao" to ssao, "opengl_realistic_shadows" to shadows, "opengl_realistic_gloss" to gloss,
        "opengl_phong_smooth_normals" to smoothNormals, "preview_default_view_type" to defaultView,
        "preview_dim_previous_layers" to dim, "preview_dim_previous_layers_brightness" to dimBrightness,
        "preview_translucent_filaments" to translucent,
    ).mapValues { (_, v) -> if (v is Boolean) (if (v) "1" else "0") else v.toString() }
    /** GLCanvas3D::_is_realistic_view_enabled. */
    fun realisticIn(preview: Boolean) = realistic && (!preview || realisticPreview)
}

/** GCodeViewer::view_type_config_map's names, by libvgcode::EViewType ordinal. */
val VIEW_TYPE_NAMES = listOf("summary", "feature_type", "color_print", "speed", "actual_speed", "height", "width",
    "volumetric_flow_rate", "actual_volumetric_flow_rate", "layer_time_linear", "layer_time_logarithmic", "fan_speed",
    "temperature", "pressure_advance", "acceleration", "jerk")

/**
 * The preferences of Orca's Preferences dialog that apply on Android, under Orca's app_config keys and with its
 * defaults (AppConfig::set_defaults). shortcut: units, dark mode and the mouse button options are not offered.
 */
class AppPreferences(private val prefs: SharedPreferences) {
    /** "default_page": 0 Home, 1 Prepare. */
    var defaultPage: Int
        get() = prefs.getInt("default_page", 0)
        set(v) = prefs.edit().putInt("default_page", v).apply()
    var backup: Boolean
        get() = prefs.getBoolean("backup_switch", true)
        set(v) = prefs.edit().putBoolean("backup_switch", v).apply()
    /** "backup_interval", in seconds. */
    var backupInterval: Int
        get() = prefs.getInt("backup_interval", 10)
        set(v) = prefs.edit().putInt("backup_interval", v).apply()
    var maxRecent: Int
        get() = prefs.getInt("max_recent_count", 18)
        set(v) = prefs.edit().putInt("max_recent_count", v).apply()
    var autoArrange: Boolean
        get() = prefs.getBoolean("auto_arrange", true)
        set(v) = prefs.edit().putBoolean("auto_arrange", v).apply()
    var keepPainting: Boolean
        get() = prefs.getBoolean("keep_painting", false)
        set(v) { prefs.edit().putBoolean("keep_painting", v).apply(); Native.setKeepPainting(v) }
    /** "drc_bits": 0 lossless, else 8 to 30. */
    var drcBits: Int
        get() = prefs.getInt("drc_bits", 0)
        set(v) = prefs.edit().putInt("drc_bits", v).apply()
    /** "save_project_choise": "", "yes" or "no", Orca's remembered answer to the unsaved project question. */
    var saveProjectChoice: String
        get() = prefs.getString("save_project_choise", "").orEmpty()
        set(v) = prefs.edit().putString("save_project_choise", v).apply()
    var graphics: Graphics
        get() = Graphics().let { d ->
            Graphics(
                prefs.getBoolean("opengl_realistic_mode", d.realistic), prefs.getBoolean("opengl_realistic_phong", d.phong),
                prefs.getBoolean("opengl_realistic_preview", d.realisticPreview), prefs.getBoolean("opengl_phong_ssao", d.ssao),
                prefs.getString("opengl_realistic_shadows", d.shadows)!!, prefs.getBoolean("opengl_realistic_gloss", d.gloss),
                prefs.getBoolean("opengl_phong_smooth_normals", d.smoothNormals),
                prefs.getInt("opengl_antialiasing_samples", d.msaa), prefs.getBoolean("opengl_fxaa_enabled", d.fxaa),
                prefs.getInt("opengl_fps_cap", d.fpsCap), prefs.getBoolean("opengl_show_fps_overlay", d.fpsOverlay),
                prefs.getBoolean("opengl_show_render_timings", d.timings),
                prefs.getString("preview_default_view_type", d.defaultView)!!, prefs.getBoolean("preview_dim_previous_layers", d.dim),
                prefs.getInt("preview_dim_previous_layers_brightness", d.dimBrightness),
                prefs.getBoolean("preview_translucent_filaments", d.translucent),
                prefs.getFloat("camera_orbit_mult", d.orbitMult), prefs.getBoolean("zoom_to_mouse", d.zoomToMouse),
                prefs.getBoolean("reverse_mouse_wheel_zoom", d.reverseZoom))
        }
        set(g) = prefs.edit()
            .putBoolean("opengl_realistic_mode", g.realistic).putBoolean("opengl_realistic_phong", g.phong)
            .putBoolean("opengl_realistic_preview", g.realisticPreview).putBoolean("opengl_phong_ssao", g.ssao)
            .putString("opengl_realistic_shadows", g.shadows).putBoolean("opengl_realistic_gloss", g.gloss)
            .putBoolean("opengl_phong_smooth_normals", g.smoothNormals)
            .putInt("opengl_antialiasing_samples", g.msaa).putBoolean("opengl_fxaa_enabled", g.fxaa)
            .putInt("opengl_fps_cap", g.fpsCap).putBoolean("opengl_show_fps_overlay", g.fpsOverlay)
            .putBoolean("opengl_show_render_timings", g.timings)
            .putString("preview_default_view_type", g.defaultView).putBoolean("preview_dim_previous_layers", g.dim)
            .putInt("preview_dim_previous_layers_brightness", g.dimBrightness)
            .putBoolean("preview_translucent_filaments", g.translucent)
            .putFloat("camera_orbit_mult", g.orbitMult).putBoolean("zoom_to_mouse", g.zoomToMouse)
            .putBoolean("reverse_mouse_wheel_zoom", g.reverseZoom).apply()
    /** "preview_last_view_type": the colour scheme picked last, for the "Last used" default. */
    var lastViewType: String
        get() = prefs.getString("preview_last_view_type", "").orEmpty()
        set(v) { prefs.edit().putString("preview_last_view_type", v).apply(); Native.appConfigSet("preview_last_view_type", v) }
}

/** Orca's Preferences dialog, with its labels and tooltips. */
@Composable
fun PreferencesDialog(p: AppPreferences, viewTypes: List<Pair<Int, String>>, onGraphics: (Graphics) -> Unit, onDismiss: () -> Unit) {
    var page by remember { mutableIntStateOf(p.defaultPage) }
    var backup by remember { mutableStateOf(p.backup) }
    var interval by remember { mutableStateOf(p.backupInterval.toString()) }
    var recent by remember { mutableStateOf(p.maxRecent.toString()) }
    var arrange by remember { mutableStateOf(p.autoArrange) }
    var painting by remember { mutableStateOf(p.keepPainting) }
    var bits by remember { mutableStateOf(p.drcBits.toString()) }
    var choice by remember { mutableStateOf(p.saveProjectChoice) }
    var g by remember { mutableStateOf(p.graphics) }
    var fpsCap by remember { mutableStateOf(g.fpsCap.toString()) }
    var brightness by remember { mutableStateOf(g.dimBrightness.toString()) }
    var orbit by remember { mutableStateOf(g.orbitMult.toString()) }
    val fpsOk = fpsCap.toIntOrNull()?.let { it in 0..240 } == true
    val brightnessOk = brightness.toIntOrNull()?.let { it in 0..99 } == true
    val orbitOk = orbit.toFloatOrNull()?.let { it in 0.05f..2f } == true
    val msaaAtStart = remember { p.graphics.msaa }
    val intervalOk = interval.toIntOrNull()?.let { it > 0 } == true
    val recentOk = recent.toIntOrNull()?.let { it in 0..1000 } == true
    val bitsOk = bits.toIntOrNull()?.let { it == 0 || it in 8..30 } == true
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss, title = { Text("Preferences") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Default page", style = MaterialTheme.typography.titleSmall)
                Row {
                    listOf("Home", "Prepare").forEachIndexed { i, label ->
                        androidx.compose.material3.FilterChip(page == i, { page = i }, { Text(label) }, Modifier.padding(end = 8.dp))
                    }
                }
                Note("Set the page opened on startup.")
                Check("Auto backup", backup) { backup = it }
                Note("Backup your project periodically to help with restoring from an occasional crash.")
                if (backup) Number("The period of backup in seconds.", interval, intervalOk) { interval = it }
                Number("Maximum recent files", recent, recentOk) { recent = it }
                Check("Auto arrange plate after cloning", arrange) { arrange = it }
                Check("Keep painted feature after mesh change", painting) { painting = it }
                Note("Attempt to keep painted features (color/seam/support/fuzzy etc.) after changing the object mesh. " +
                    "Highly experimental! Slow and may create artifact.")
                Number("Quality level for Draco export (bits)", bits, bitsOk) { bits = it }
                Note("0 = lossless compression. Valid lossy values range from 8 to 30. Lower values produce smaller files but lose more geometric detail.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Unsaved projects")
                        Note("Clear my choice on the unsaved projects.")
                    }
                    TextButton(enabled = choice.isNotEmpty(), onClick = { choice = "" }) { Text("Clear") }
                }

                Title("Camera")
                Number("Orbit speed multiplier", orbit, orbitOk) { orbit = it }
                Note("Multiplies the orbit speed for finer or coarser camera movement.")
                Check("Zoom to mouse position", g.zoomToMouse) { g = g.copy(zoomToMouse = it) }
                Note("Zoom in towards the mouse pointer's position in the 3D view, rather than the 2D window center.")
                Check("Reverse mouse zoom", g.reverseZoom) { g = g.copy(reverseZoom = it) }
                Note("If enabled, reverses the direction of zoom with mouse wheel.")

                Title("Graphics")
                Check("Smooth normals", g.smoothNormals) { g = g.copy(smoothNormals = it) }
                Note("Applies smooth normals to the model.")
                Title("Realistic View")
                // shortcut: Orca toggles realistic view in the 3D view's menu; the app has no such menu, so it is here.
                Check("Realistic View", g.realistic) { g = g.copy(realistic = it) }
                Check("Phong shading", g.phong) { g = g.copy(phong = it) }
                Note("Uses Phong shading inside realistic view.")
                Check("Enable in Preview", g.realisticPreview) { g = g.copy(realisticPreview = it) }
                Note("Also applies realistic view to the Preview canvas, not just Prepare.")
                Check("SSAO ambient occlusion", g.ssao) { g = g.copy(ssao = it) }
                Note("Applies SSAO in realistic view.")
                Choice("Shadows", listOf("off" to "Off", "static" to "Static", "orbit" to "Orbit"), g.shadows) { g = g.copy(shadows = it) }
                Note("Renders cast shadows on the plate, other objects, and each object onto itself in realistic view.\n" +
                    "Static: the light stays fixed in the world, so the shadows are only recomputed when the scene changes.\n" +
                    "Orbit: the light turns with the camera, recomputing the shadows every frame the camera moves.")
                Check("Glossy toolpaths", g.gloss) { g = g.copy(gloss = it) }
                Note("Highlights the toolpaths in Preview as glossy plastic in realistic view.")
                Title("Anti-aliasing")
                Choice("MSAA Multiplier", listOf(0 to "Disabled", 2 to "2x", 4 to "4x", 8 to "8x", 16 to "16x"), g.msaa) { g = g.copy(msaa = it) }
                Note("Set the Multi-Sample Anti-Aliasing level.\nHigher values result in smoother edges, but the impact on performance is exponential.\n" +
                    "If disabled, its recommended to enable FXAA to reduce jagged edges with minimal performance impact.\n\nRequires application restart.")
                Check("FXAA post-processing", g.fxaa) { g = g.copy(fxaa = it) }
                Note("Applies Fast Approximate Anti-Aliasing as a screen-space pass.")
                Title("FPS")
                Number("FPS cap (0 = unlimited)", fpsCap, fpsOk) { fpsCap = it }
                Note("Limits viewport frame rate to reduce GPU load and power usage.")
                Check("Show FPS overlay", g.fpsOverlay) { g = g.copy(fpsOverlay = it) }
                Note("Displays rendering counts in the top-right corner of the viewport.\nFPS: frames presented to the screen per second.")
                Check("Show render timings", g.timings) { g = g.copy(timings = it) }
                Note("Displays how many milliseconds each frame takes, in the top-right corner of the viewport.\n" +
                    "CPU: time spent issuing the drawing commands.\nGPU: time the graphics card spent running them.\n" +
                    "Adds a small overhead to each frame while enabled.")
                Title("G-code Preview")
                Choice("Default view type", listOf("auto" to "Automatic", "last" to "Last used") +
                    viewTypes.mapNotNull { (t, name) -> VIEW_TYPE_NAMES.getOrNull(t)?.let { it to name } }, g.defaultView) { g = g.copy(defaultView = it) }
                Note("The color scheme the sliced preview opens with.\nAutomatic: Filament for multi material prints, Line Type for single material ones.\n" +
                    "Last used: the view type you selected last.\nAny other value always opens that view type.")
                Check("Dim lower layers", g.dim) { g = g.copy(dim = it) }
                Note("When scrubbing the layer slider in the sliced preview, render the layers below the current one darkened so that only the layer being viewed is shown at full brightness.")
                if (g.dim) Number("Dimmed layer brightness (%)", brightness, brightnessOk) { brightness = it }
                Check("Translucent filaments", g.translucent) { g = g.copy(translucent = it) }
                Note("Draw the toolpaths of filaments whose color is partly transparent as see-through, as the 3D view draws their objects. Turn it off to draw every filament opaque.")
                if (g.msaa != msaaAtStart) Text("Restart OrcaDroid to apply the MSAA change.", color = MaterialTheme.colorScheme.error)
            }
        },
        confirmButton = {
            TextButton(enabled = intervalOk && recentOk && bitsOk && fpsOk && brightnessOk && orbitOk, onClick = {
                p.defaultPage = page; p.backup = backup; p.backupInterval = interval.toInt(); p.maxRecent = recent.toInt()
                p.autoArrange = arrange; p.keepPainting = painting; p.drcBits = bits.toInt(); p.saveProjectChoice = choice
                val graphics = g.copy(fpsCap = fpsCap.toInt(), dimBrightness = brightness.toInt(), orbitMult = orbit.toFloat())
                p.graphics = graphics; onGraphics(graphics)
                onDismiss()
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun Title(text: String) = Text(text, style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp))

/** A combo box as a row of chips: [options] (value, label). */
@OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
@Composable
private fun <T> Choice(label: String, options: List<Pair<T, String>>, value: T, onChange: (T) -> Unit) = Column {
    Text(label)
    androidx.compose.foundation.layout.FlowRow {
        options.forEach { (v, l) -> androidx.compose.material3.FilterChip(v == value, { onChange(v) }, { Text(l) }, Modifier.padding(end = 6.dp)) }
    }
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange)
        Text(label)
    }

@Composable
private fun Number(label: String, value: String, ok: Boolean, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = !ok,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
