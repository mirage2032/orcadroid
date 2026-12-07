package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.border
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.abs

/** Orca's names for the layer slider's ticks (CustomGCode::Type), by type number. */
private val TICK_NAMES = listOf("Color change", "Pause", "Tool change", "Template", "Custom G-code")

/**
 * The preview's card under the 3D view, built like Prepare's tool card: "Layers" types the bottom and top layer of
 * Orca's layer slider (its "Jump to layer"); "Pause" and "Filament" are the slider's menu (Add Pause, Change Filament,
 * delete) at a typed layer, which becomes the top layer shown, with the plate's layer G-codes listed under it. Filament
 * shows with two filaments or more, as Orca's menu. [setLayers] shows layers low..high (0-based); [onTicksChanged]
 * slices the plate again, as a changed tick leaves Orca's slice result invalid.
 */
@Composable
fun PreviewCard(state: PreviewState, enabled: Boolean, setLayers: (Int, Int) -> Unit, onTicksChanged: () -> Unit, modifier: Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    var revision by remember { mutableIntStateOf(0) }
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.3f).dp
    val zs = remember(state.layers) { Native.previewLayerZs() }
    // "filaments, can change filament, object by object, has a template", and the filaments' colours, re-read after each change.
    val mode = remember(revision, state.layers) { Native.layerGcodeState().split('\t') }
    val colours = remember(revision, state.layers) { Native.filaments().map { it.substringAfter('\t', "") } }
    val tabs = if ((mode.getOrNull(0)?.toIntOrNull() ?: 1) > 1) listOf("Layers", "Pause", "Filament", "G-code") else listOf("Layers", "Pause", "G-code")
    if (tab >= tabs.size) tab = 0
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                PillTabs(tabs, tab, small = true) { i -> if (i == tab) open = !open else { tab = i; open = true } }
                Spacer(Modifier.weight(1f))
                LineIconButton(if (open) LineIcons.ChevronDown else LineIcons.ChevronUp, if (open) "Fold" else "Unfold") { open = !open }
            }
            // Folded, it stays composed at zero height, as the tool card. Open, it grows up to maxHeight and then its
            // whole content scrolls: the layer controls go out of sight as the list of layer G-codes comes in.
            Column(Modifier.then(if (open) Modifier.heightIn(max = maxHeight) else Modifier.height(0.dp)).clipToBounds()
                .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                if (tab == 0) LayerFields(state, zs, enabled, setLayers)
                else {
                    val ticks = remember(revision, state.layers) {
                        Native.layerGcodes().mapNotNull { l -> l.split('\t').takeIf { it.size == 3 }?.let { (t, z, e) ->
                            Tick(t.toIntOrNull() ?: -1, z.toFloatOrNull() ?: 0f, e.toIntOrNull() ?: 1) } }
                    }
                    val change = { z: Float, type: Int, extruder: Int ->
                        if (Native.setLayerGcode(z, type, extruder)) { revision++; onTicksChanged() }
                    }
                    // The layer the menu acts on, typed or stepped; it becomes the top layer shown, as Orca's slider thumb is.
                    val name = tabs[tab]
                    LayerField(when (name) { "Pause" -> "Pause at layer"; "G-code" -> "G-code at layer"; else -> "Change at layer" }, state.high, zs, enabled) {
                        setLayers(state.low.coerceAtMost(it), it.coerceIn(0, zs.size - 1))
                    }
                    val z = zs.getOrNull(state.high) ?: return@Column
                    val here = ticks.firstOrNull { abs(it.z - z) < 1e-3f }
                    if (mode.getOrNull(2) == "1") Note("Not while printing object by object, as in Orca.", error = true)
                    else if (name == "Pause") PauseControls(here, enabled) { type -> change(z, type, 1) }
                    else if (name == "G-code") CustomGcodeControls(z, here, enabled, template = mode.getOrNull(3) == "1",
                        onTemplate = { type -> change(z, type, 1) }) { text ->
                        if (Native.setLayerCustomGcode(z, text)) { revision++; onTicksChanged() }
                    }
                    else FilamentControls(here, colours, mode.getOrNull(1) == "1", enabled) { type, e -> change(z, type, e) }
                    if (ticks.isNotEmpty()) TickList(ticks, zs, colours, enabled,
                        show = { layer -> setLayers(state.low.coerceAtMost(layer), layer) }, delete = { tz -> change(tz, -1, 0) })
                }
            }
        }
    }
}

@Composable
private fun Note(text: String, error: Boolean = false) = Text(text, style = MaterialTheme.typography.bodySmall,
    color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant)

/** Add Pause, or delete the layer G-code already at this layer; warns when the printer's pause G-code is empty. */
@Composable
private fun PauseControls(here: Tick?, enabled: Boolean, onChange: (Int) -> Unit) {
    val pauseGcode = remember { Native.pauseGcode() }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (here == null) SmallButton("Add pause", Modifier.fillMaxWidth(), enabled) { onChange(1) }
        else SmallButton("Delete ${TICK_NAMES.getOrElse(here.type) { "G-code" }.lowercase()}", Modifier.fillMaxWidth(), enabled) { onChange(-1) }
        Note("Insert a pause command at the beginning of this layer. The plate is sliced again to apply it.")
        if (pauseGcode.isBlank()) Note("This printer's Pause G-code (Printer settings › Machine G-code) is empty: the printer will not stop.", error = true)
    }
}

/**
 * Orca's Add / Edit Custom G-code: the text written at the beginning of this layer, as typed. Saving it empty deletes it.
 * With the printer's Template Custom G-code set, also Orca's Add Custom Template ([onTemplate] 3 adds, -1 deletes).
 */
@Composable
private fun CustomGcodeControls(z: Float, here: Tick?, enabled: Boolean, template: Boolean, onTemplate: (Int) -> Unit, onSave: (String) -> Unit) {
    if (here?.type == 3) {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Note("This layer has the printer's Template Custom G-code (Printer settings › Machine G-code).")
            SmallButton("Delete custom template", Modifier.fillMaxWidth(), enabled) { onTemplate(-1) }
        }
        return
    }
    if (here != null && here.type != 4) {
        Note("This layer has a ${TICK_NAMES.getOrElse(here.type) { "G-code" }.lowercase()}; delete it to add G-code here.")
        return
    }
    val saved = remember(z, here) { if (here != null) Native.layerCustomGcode(z) else "" }
    var text by remember(z, here) { mutableStateOf(saved) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        androidx.compose.material3.OutlinedTextField(text, { text = it }, Modifier.fillMaxWidth(), enabled = enabled,
            label = { Text("Custom G-code") }, minLines = 2, maxLines = 6,
            textStyle = MaterialTheme.typography.bodyMedium.copy(fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace))
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton(if (here == null) "Add custom G-code" else "Save", Modifier.weight(1f), enabled && text.isNotBlank() && text != saved) { onSave(text) }
            if (here != null) SmallButton("Delete", Modifier.weight(1f), enabled) { onSave("") }
        }
        Note("Inserted at the beginning of this layer. The plate is sliced again to apply it.")
        if (here == null && template) SmallButton("Add custom template", Modifier.fillMaxWidth(), enabled) { onTemplate(3) }
    }
}

/** Orca's Change Filament: one button per filament (its colour); on a filament change already here, picks another. */
@Composable
private fun FilamentControls(here: Tick?, colours: List<String>, canChange: Boolean, enabled: Boolean, onChange: (Int, Int) -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        if (here != null && here.type != 2) {
            Note("This layer has a ${TICK_NAMES.getOrElse(here.type) { "G-code" }.lowercase()}; delete it to change filament here.")
            return@Column
        }
        if (!canChange) {
            Note("Orca changes filament by layer only when everything on the plate prints with one filament, and not in spiral vase mode.", error = true)
            return@Column
        }
        Note("Change filament at the beginning of this layer. The plate is sliced again to apply it.")
        androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            colours.forEachIndexed { i, c -> FilamentButton(i + 1, c, enabled) { onChange(2, i + 1) } }
        }
        if (here != null) SmallButton("Delete filament change", Modifier.fillMaxWidth(), enabled) { onChange(-1, 0) }
    }
}

@Composable
private fun FilamentButton(n: Int, colour: String, enabled: Boolean, onClick: () -> Unit) {
    TonalButton(Modifier, enabled, onClick) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            ColourDot(colour)
            Text("Filament $n")
        }
    }
}

@Composable
private fun ColourDot(colour: String) {
    val c = runCatching { androidx.compose.ui.graphics.Color(android.graphics.Color.parseColor(colour)) }.getOrNull() ?: return
    androidx.compose.foundation.layout.Box(Modifier.size(14.dp).background(c, androidx.compose.foundation.shape.CircleShape)
        .border(1.dp, MaterialTheme.colorScheme.outline, androidx.compose.foundation.shape.CircleShape))
}

/** The plate's layer G-codes, by height, each to show (its layer on top) or delete. */
@Composable
private fun TickList(ticks: List<Tick>, zs: FloatArray, colours: List<String>, enabled: Boolean,
                     show: (Int) -> Unit, delete: (Float) -> Unit) {
    Column(Modifier.padding(top = 6.dp)) {
        Text("On this plate", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Column {
            ticks.forEach { (type, tz, extruder) ->
                val layer = zs.indexOfFirst { abs(it - tz) < 1e-3f }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    // A filament change names its filament and colour, as Orca's tick tooltip.
                    if (type == 2) ColourDot(colours.getOrElse(extruder - 1) { "" })
                    Text((if (type == 2) "Filament $extruder" else TICK_NAMES.getOrElse(type) { "G-code" }) + " · " +
                        (if (layer >= 0) "layer ${layer + 1} · " else "") + mm(tz), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                    if (layer >= 0) TextButton({ show(layer) }, enabled = enabled) { Text("Show") }
                    LineIconButton(LineIcons.Close, "Delete") { if (enabled) delete(tz) }
                }
            }
        }
    }
}

/** One of the plate's layer G-codes: its CustomGCode::Type, height and filament (1-based). */
private data class Tick(val type: Int, val z: Float, val extruder: Int)

private fun mm(z: Float) = String.format(Locale.US, "%.2f mm", z)

/** Bottom and top layer as numbers (1-based, as the slider's labels), each with a step down and up. */
@Composable
private fun LayerFields(state: PreviewState, zs: FloatArray, enabled: Boolean, setLayers: (Int, Int) -> Unit) {
    val last = state.layers - 1
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        LayerField("Top layer", state.high, zs, enabled) { setLayers(state.low.coerceAtMost(it), it.coerceIn(0, last)) }
        LayerField("Bottom layer", state.low, zs, enabled) { setLayers(it.coerceIn(0, last), state.high.coerceAtLeast(it)) }
    }
}

@Composable
private fun LayerField(label: String, layer: Int, zs: FloatArray, enabled: Boolean, onSet: (Int) -> Unit) {
    val shown = (layer + 1).toString()
    var text by remember(shown) { mutableStateOf(shown) }
    val focus = LocalFocusManager.current
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        SmallButton("−", Modifier, enabled && layer > 0) { onSet(layer - 1) }
        OutlinedTextField(text, { text = it.filter(Char::isDigit) }, Modifier.weight(1f), enabled = enabled, singleLine = true,
            label = { Text(label) }, supportingText = { Text(zs.getOrNull(layer)?.let(::mm) ?: "") },
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { text.toIntOrNull()?.let { onSet(it - 1) }; focus.clearFocus() }))
        SmallButton("+", Modifier, enabled && layer < zs.size - 1) { onSet(layer + 1) }
    }
}
