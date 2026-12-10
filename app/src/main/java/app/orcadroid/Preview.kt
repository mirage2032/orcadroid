package app.orcadroid

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.clickable

import androidx.compose.ui.draw.alpha

import androidx.compose.foundation.layout.widthIn

import androidx.compose.foundation.layout.PaddingValues

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RangeSlider
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.zIndex
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale

/** GCodeViewer's format_compact_weight: "12.34 g", "1.20 kg". */
fun formatWeight(grams: Float): String =
    if (grams >= 1000f) String.format(Locale.US, "%.2f kg", grams / 1000f) else String.format(Locale.US, "%.2f g", grams)

/** Snapshot of the native preview (see Native.previewState). */
data class PreviewState(val layers: Int, val low: Int, val high: Int, val movesFirst: Int, val movesLast: Int, val moveShown: Int,
                        val viewType: Int, val seconds: Float, val grams: Float, val error: String) {
    companion object {
        fun read(): PreviewState {
            val f = Native.previewState().split('\t')
            return PreviewState(f[0].toInt(), f[1].toInt(), f[2].toInt(), f[3].toInt(), f[4].toInt(), f[5].toInt(), f[6].toInt(),
                f[7].toFloat(), f[8].toFloat(), f.getOrElse(9) { "" })
        }
    }
}

/** libvgcode::EOptionType index, name and icon, in Orca's legend order (travel, retract, unretract, wipe, seams; then the markers). */
private val PREVIEW_OPTIONS = listOf(Triple(0, "Travel", "param_travel_speed"), Triple(2, "Retract", "param_retraction"),
    Triple(3, "Unretract", "retraction"), Triple(1, "Wipe", "custom-gcode_motion"), Triple(4, "Seams", "param_seam"),
    Triple(5, "Tool changes", "param_toolchange"), Triple(6, "Color changes", "custom-gcode_filament"), Triple(7, "Pause", "im_gcode_pause"),
    Triple(8, "Custom G-code", "im_gcode_custom"))

/** Orca's icon for each colour scheme (its parameter icons), shown in the menu. */
private val VIEW_ICONS = mapOf(1 to "custom-gcode_quality", 2 to "menu_filament", 3 to "param_speed", 4 to "param_speed",
    14 to "param_acceleration", 15 to "param_jerk", 5 to "param_layer_height", 6 to "param_line_width", 7 to "param_volumetric_speed",
    8 to "param_volumetric_speed", 9 to "custom-gcode_time", 10 to "custom-gcode_time", 11 to "param_cooling_fan",
    12 to "param_temperature", 13 to "param_flow_ratio_and_pressure_advance")

@Composable
private fun MenuIcon(name: String?) {
    if (name == null) return
    val context = androidx.compose.ui.platform.LocalContext.current
    val ink = MaterialTheme.colorScheme.onSurface
    val vector = remember(name, ink) { SvgIcons.find(context, name, ink) } ?: return
    androidx.compose.material3.Icon(vector, null, Modifier.size(22.dp), tint = Color.Unspecified)
}

/**
 * Orca's colour schemes (libvgcode::EViewType ordinal, name), in its menu order: tabs.json's "view_types", which the build
 * reads from GCodeViewer.cpp. Summary (0) is Orca's statistics panel, not a colouring.
 */
private var viewTypes: List<Pair<Int, String>>? = null
internal fun viewTypes(context: android.content.Context) = viewTypes ?: run {
    val a = org.json.JSONObject(context.assets.open("tabs.json").bufferedReader().use { it.readText() }).getJSONArray("view_types")
    (0 until a.length()).map { a.getJSONArray(it).let { t -> t.getInt(0) to t.getString(1) } }.filter { it.first != 0 }
}.also { viewTypes = it }

/** Rotates a horizontal control to vertical (swaps the layout axes), for Orca's vertical layer slider. */
// Where the Material 3 slider's track starts and ends inside it: half its thumb.
private val SLIDER_INSET = 2.dp

private fun Modifier.vertical() = layout { measurable, constraints ->
    val placeable = measurable.measure(Constraints(minWidth = constraints.minHeight, maxWidth = constraints.maxHeight,
        minHeight = constraints.minWidth, maxHeight = constraints.maxWidth))
    layout(placeable.height, placeable.width) { placeable.placeWithLayer(-(placeable.width - placeable.height) / 2, (placeable.width - placeable.height) / 2) { rotationZ = -90f } }
}

fun formatTime(seconds: Float): String {
    val s = seconds.toLong()
    return if (s >= 3600) "${s / 3600}h ${s % 3600 / 60}m" else if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s"
}

/**
 * Orca's preview controls over the 3D view: layer range (right), moves of the top layer (bottom), colour scheme and legend.
 * [onGl] runs a change on the GL thread (libvgcode uploads GL data in its setters) and asks for a frame; the sliders
 * show the new value at once and the polling below picks up what the viewer made of it.
 */
@Composable
fun PreviewOverlay(stale: Boolean, onTicksChanged: () -> Unit, onCardHeight: (Int) -> Unit, onGl: (() -> Unit) -> Unit) {
    var state by remember { mutableStateOf(PreviewState.read()) }
    // The plate's layer G-codes as (layer, colour) for the slider's marks, as Orca's IMSlider draws its ticks:
    // a filament change in its filament's colour, a pause or G-code in the error colour.
    var ticksRevision by remember { mutableIntStateOf(0) }
    val tickColour = MaterialTheme.colorScheme.error
    val ticks = remember(ticksRevision, state.layers) {
        val zs = Native.previewLayerZs()
        val colours = Native.filaments().map { it.substringAfter('\t', "") }
        Native.layerGcodes().mapNotNull { line ->
            val f = line.split('\t')
            val z = f.getOrNull(1)?.toFloatOrNull() ?: return@mapNotNull null
            val layer = zs.indexOfFirst { kotlin.math.abs(it - z) < 1e-3f }.takeIf { it >= 0 } ?: return@mapNotNull null
            val colour = if (f[0] == "2") runCatching { Color(android.graphics.Color.parseColor(colours[(f.getOrNull(2)?.toIntOrNull() ?: 1) - 1])) }.getOrNull() else null
            layer to (colour ?: tickColour)
        }
    }
    val appContext = androidx.compose.ui.platform.LocalContext.current
    val viewTypes = viewTypes(appContext)
    var legend by remember { mutableStateOf(emptyList<List<String>>()) }
    val tableScroll = androidx.compose.foundation.rememberScrollState()
    var menu by remember { mutableStateOf(false) }
    var optionsMenu by remember { mutableStateOf(false) }
    var options by remember { mutableStateOf("") }
    // A toggle runs on the GL thread: re-read the legend and options a moment later.
    var toggled by remember { mutableStateOf(0) }
    LaunchedEffect(toggled) {
        delay(120)
        legend = Native.previewLegend().map { it.split('\t') }
        options = Native.previewOptions()
    }
    // The legend covers most of a phone's view: start it folded there, open on tablets like Orca.
    val wide = androidx.compose.ui.platform.LocalConfiguration.current.screenWidthDp >= 600
    var showLegend by remember { mutableStateOf(wide) }
    // The GL thread loads a new slice on its next frame and recomputes move ranges as sliders change: keep polling.
    LaunchedEffect(Unit) {
        while (true) {
            val s = PreviewState.read()
            if (s != state) { state = s; legend = Native.previewLegend().map { it.split('\t') }; options = Native.previewOptions() }
            delay(150)
        }
    }
    var boxH by remember { mutableStateOf(0) }
    androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize().onSizeChanged { boxH = it.height }) {
        // Bottom: the moves of the top layer, then the card (kept while the plate slices again, so it stays open).
        val setLayers = { lo: Int, hi: Int -> state = state.copy(low = lo, high = hi); onGl { Native.previewSetLayers(lo, hi) } }
        var bottomH by remember { mutableStateOf(0) }
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().zIndex(1f).onSizeChanged { bottomH = it.height }) {
            if (!stale && state.movesLast > state.movesFirst) Slider(
                value = state.moveShown.toFloat().coerceIn(state.movesFirst.toFloat(), state.movesLast.toFloat()),
                onValueChange = { v -> state = state.copy(moveShown = v.toInt()); onGl { Native.previewSetMove(v.toInt()) } },
                valueRange = state.movesFirst.toFloat()..state.movesLast.toFloat(),
                modifier = Modifier.fillMaxWidth().padding(start = 16.dp, end = 72.dp),
            )
            if (state.layers > 0) PreviewCard(state, !stale, setLayers, { ticksRevision++; onTicksChanged() },
                Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, bottom = 8.dp).onSizeChanged { onCardHeight(it.height) })
            else androidx.compose.runtime.SideEffect { onCardHeight(0) }
        }
        if (stale || state.layers == 0) {
            Surface(Modifier.align(Alignment.Center), shape = RoundedCornerShape(8.dp), tonalElevation = 2.dp) {
                Text(when {
                    state.error.isNotEmpty() -> "Preview failed: ${state.error}"
                    stale -> "Slice the plate to see the preview."
                    else -> "Loading preview…"
                }, Modifier.padding(16.dp))
            }
            return@BoxWithConstraints
        }
        // Colour scheme, total time and legend (top left): one compact row; the legend opens under it.
        // Over the layer slider's label, which sits left of the upper thumb and would cover the legend's last column.
        Column(Modifier.align(Alignment.TopStart).zIndex(1f).padding(8.dp)
            // Up to the layer slider (64 dp on the right), so the whole row fits on most phones; it scrolls when not.
            .widthIn(max = (maxWidth - 80.dp).coerceAtLeast(280.dp))
            .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(8.dp)).padding(horizontal = 8.dp, vertical = 2.dp)) {
            // One line, scrolling sideways when a long scheme name ("Pressure Advance") would wrap the buttons.
            Row(Modifier.horizontalScroll(rememberScrollState()), verticalAlignment = Alignment.CenterVertically) {
                Box {
                    TextButton(onClick = { menu = true }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                        Text((viewTypes.firstOrNull { it.first == state.viewType }?.second ?: "Colours") + " ▾", softWrap = false)
                    }
                    DropdownMenu(menu, onDismissRequest = { menu = false }) {
                        viewTypes.forEach { (t, name) ->
                            DropdownMenuItem(text = { Text(name) }, leadingIcon = { MenuIcon(VIEW_ICONS[t]) },
                                onClick = {
                                    menu = false; onGl { Native.previewSetViewType(t) }
                                    VIEW_TYPE_NAMES.getOrNull(t)?.let { AppPreferences(appContext.getSharedPreferences("presets", 0)).lastViewType = it }
                                })
                        }
                    }
                }
                // Orca's legend total: time, and the filament weight (Total: … m / … g).
                Text(formatTime(state.seconds) + if (state.grams > 0f) " · ${formatWeight(state.grams)}" else "",
                    Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.labelMedium, softWrap = false)
                TextButton(onClick = { showLegend = !showLegend }, contentPadding = PaddingValues(horizontal = 4.dp)) {
                    Text(if (showLegend) "Legend ▴" else "Legend ▾", softWrap = false)
                }
                // Orca's legend options: travel moves and markers drawn on the toolpaths.
                Box {
                    TextButton(onClick = { optionsMenu = true }, contentPadding = PaddingValues(horizontal = 4.dp)) { Text("Show ▾", softWrap = false) }
                    DropdownMenu(optionsMenu, onDismissRequest = { optionsMenu = false }) {
                        PREVIEW_OPTIONS.forEach { (i, name, icon) ->
                            DropdownMenuItem(text = { Text(name) }, leadingIcon = { MenuIcon(icon) },
                                trailingIcon = { androidx.compose.material3.Checkbox(options.getOrNull(i) == '1', onCheckedChange = null) },
                                onClick = { onGl { Native.previewToggleOption(i) }; toggled++ })
                        }
                    }
                }
            }
            val small = MaterialTheme.typography.bodySmall
            val end = androidx.compose.ui.text.style.TextAlign.End
            // Orca's columns for feature types: Line Type, Time, %, Usage.
            if (showLegend && legend.any { it.size > 6 && !it[0].startsWith('\u0003') }) Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text("Line Type", Modifier.weight(1f).padding(start = 18.dp), style = MaterialTheme.typography.labelMedium)
                Text("Time", Modifier.widthIn(min = 44.dp), style = MaterialTheme.typography.labelMedium, textAlign = end)
                Text("%", Modifier.widthIn(min = 30.dp), style = MaterialTheme.typography.labelMedium, textAlign = end)
                Text("Usage", Modifier.widthIn(min = 52.dp), style = MaterialTheme.typography.labelMedium, textAlign = end)
            }
            if (showLegend) for (row in legend) {
                // The Filament scheme's table (Orca's Filament, Model, Support, Flushed, Tower, Total): a cell is metres over grams.
                // Its rows share one horizontal scroll: wider than a phone's card, they slide together.
                if (row[0].startsWith('\u0002') || row[0].startsWith('\u0003')) {
                    val head = row[0].startsWith('\u0002')
                    val small = MaterialTheme.typography.labelSmall
                    Row(Modifier.horizontalScroll(tableScroll), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        val swatch = if (head) "" else row.getOrElse(1) { "" }
                        Box(Modifier.size(12.dp).then(if (swatch.isNotEmpty()) Modifier.background(Color(android.graphics.Color.parseColor(swatch))) else Modifier))
                        Text(row[0].drop(1), Modifier.width(48.dp), style = small, softWrap = false)
                        for (c in (if (head) row.drop(1) else row.drop(2))) {
                            val text = if (head) c else c.split('|').let { (m, g) -> String.format(Locale.US, "%.2f m\n%s", m.toFloat(), formatWeight(g.toFloat())) }
                            Text(text, Modifier.width(50.dp), style = small, textAlign = end, softWrap = false) // fixed: the rows' columns line up
                        }
                    }
                    continue
                }
                // The scheme's title (Orca's "Speed (mm/s)" over the range).
                if (row[0].startsWith('\u0001')) { Text(row[0].drop(1), style = MaterialTheme.typography.labelMedium); continue }
                // Feature types (and Travel, option "o0") hide and show on a tap, as a click in Orca's legend; hidden ones are dimmed.
                val tag = row.getOrElse(3) { "" }
                val hidden = row.getOrNull(4) == "0"
                val toggle: (() -> Unit)? = when {
                    tag.startsWith("o") -> tag.drop(1).toIntOrNull()?.let { o -> { onGl { Native.previewToggleOption(o) }; toggled++ } }
                    else -> tag.toIntOrNull()?.let { r -> { onGl { Native.previewToggleRole(r) }; toggled++ } }
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.alpha(if (hidden) 0.4f else 1f).then(if (toggle != null) Modifier.clickable { toggle() } else Modifier)) {
                    Box(Modifier.size(12.dp).background(Color(android.graphics.Color.parseColor(row[1]))))
                    Text(row[0], Modifier.weight(1f), style = small, maxLines = 1)
                    val time = row.getOrElse(2) { "" }
                    if (time.isNotEmpty() || row.size > 6)
                        Text(time.toFloatOrNull()?.let { formatTime(it) } ?: "", Modifier.widthIn(min = 44.dp), style = small, textAlign = end)
                    row.getOrNull(6)?.let { Text(it, Modifier.widthIn(min = 30.dp), style = small, textAlign = end) }
                    // Filament weight, or Travel's distance.
                    (row.getOrNull(5)?.toFloatOrNull()?.let { formatWeight(it) } ?: row.getOrNull(7))?.let {
                        Text(it, Modifier.widthIn(min = 52.dp), style = small, textAlign = end, maxLines = 1)
                    }
                }
            }
        }
        // Layer range (right), labelled with the top layer and its height like Orca's slider.
        val last = (state.layers - 1).coerceAtLeast(1)
        // Centred in the space the moves slider and the card leave above them.
        val bottomDp = with(androidx.compose.ui.platform.LocalDensity.current) { bottomH.toDp() }
        Column(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp, bottom = bottomDp), horizontalAlignment = Alignment.CenterHorizontally) {
            // At most 360 dp, shorter when the open card leaves less (its labels and the legend take ~170 dp).
            val len = with(androidx.compose.ui.platform.LocalDensity.current) { (boxH - bottomH).toDp() - 170.dp }.coerceIn(120.dp, 360.dp)
            Box {
                RangeSlider(
                    value = state.low.toFloat()..state.high.toFloat(),
                    onValueChange = { r -> setLayers(r.start.toInt(), r.endInclusive.toInt()) },
                    valueRange = 0f..last.toFloat(),
                    modifier = Modifier.vertical().width(len).drawWithContent {
                        drawContent()
                        // A short bar across the track at each mark; the track runs between the thumbs' centres.
                        val inset = SLIDER_INSET.toPx()
                        for ((layer, colour) in ticks) {
                            val x = inset + (size.width - 2 * inset) * layer / last
                            drawLine(colour, androidx.compose.ui.geometry.Offset(x, size.height / 2 - 14.dp.toPx()),
                                androidx.compose.ui.geometry.Offset(x, size.height / 2 + 14.dp.toPx()), strokeWidth = 3.dp.toPx())
                        }
                    },
                )
                // The top layer and its height beside the upper thumb, moving with it as on Orca's slider.
                val thumbY = SLIDER_INSET + (len - SLIDER_INSET * 2) * (1f - state.high.toFloat() / last)
                Text("${state.high + 1}\n${String.format(Locale.US, "%.2f", Native.previewLayerZ(state.high))}",
                    style = MaterialTheme.typography.labelSmall,
                    modifier = Modifier.layout { m, _ ->
                        val p = m.measure(Constraints())
                        layout(0, 0) { p.place(-p.width - 2.dp.roundToPx(), thumbY.roundToPx() - p.height / 2) }
                    }.background(MaterialTheme.colorScheme.surface.copy(alpha = 0.85f), RoundedCornerShape(4.dp)).padding(4.dp))
            }
            Text("${state.low + 1}", style = MaterialTheme.typography.labelSmall)
        }
    }
}
