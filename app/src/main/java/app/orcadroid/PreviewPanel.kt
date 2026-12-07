package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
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
 * Orca's layer slider (its "Jump to layer"), "Pause" is the slider's "Add Pause" / "Delete Pause" menu at the top layer,
 * typed as a layer number, with the plate's pauses listed. [setLayers] shows layers low..high (0-based); [onTicksChanged] slices the plate
 * again, as a changed tick leaves Orca's slice result invalid.
 */
@Composable
fun PreviewCard(state: PreviewState, enabled: Boolean, setLayers: (Int, Int) -> Unit, onTicksChanged: () -> Unit, modifier: Modifier) {
    var open by rememberSaveable { mutableStateOf(false) }
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val maxHeight = (LocalConfiguration.current.screenHeightDp * 0.38f).dp
    Surface(modifier, shape = MaterialTheme.shapes.extraLarge, color = MaterialTheme.colorScheme.surfaceContainerLow, shadowElevation = 8.dp) {
        Column {
            Row(Modifier.fillMaxWidth().padding(start = 10.dp, end = 4.dp, top = 6.dp, bottom = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                PillTabs(listOf("Layers", "Pause"), tab, small = true) { i -> if (i == tab) open = !open else { tab = i; open = true } }
                Spacer(Modifier.weight(1f))
                LineIconButton(if (open) LineIcons.ChevronDown else LineIcons.ChevronUp, if (open) "Fold" else "Unfold") { open = !open }
            }
            // Folded, it stays composed at zero height, as the tool card.
            Column(Modifier.then(if (open) Modifier.heightIn(max = maxHeight) else Modifier.height(0.dp)).clipToBounds()
                .verticalScroll(rememberScrollState()).padding(start = 12.dp, end = 12.dp, bottom = 10.dp)) {
                val zs = remember(state.layers) { Native.previewLayerZs() }
                if (tab == 0) LayerFields(state, zs, enabled, setLayers) else PausePanel(state, zs, enabled, setLayers, onTicksChanged)
            }
        }
    }
}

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

/** Orca's slider menu at the top layer: Add Pause, or delete the tick there; then the plate's ticks, each to show or delete. */
@Composable
private fun PausePanel(state: PreviewState, zs: FloatArray, enabled: Boolean, setLayers: (Int, Int) -> Unit, onTicksChanged: () -> Unit) {
    var revision by remember { mutableIntStateOf(0) }
    val ticks = remember(revision, state.layers) {
        Native.layerGcodes().mapNotNull { l -> l.split('\t').takeIf { it.size == 2 }?.let { (t, z) -> (t.toIntOrNull() ?: -1) to (z.toFloatOrNull() ?: 0f) } }
    }
    val pauseGcode = remember(revision) { Native.pauseGcode() }
    val change = { z: Float, on: Boolean -> if (Native.setLayerPause(z, on)) { revision++; onTicksChanged() } }
    val z = zs.getOrNull(state.high) ?: return
    val here = ticks.firstOrNull { abs(it.second - z) < 1e-3f }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        // The layer to pause at, typed or stepped; it becomes the top layer shown, as Orca's slider thumb is.
        LayerField("Pause at layer", state.high, zs, enabled) { setLayers(state.low.coerceAtMost(it), it.coerceIn(0, zs.size - 1)) }
        if (here == null) SmallButton("Add pause", Modifier.fillMaxWidth(), enabled) { change(z, true) }
        else SmallButton("Delete ${TICK_NAMES.getOrElse(here.first) { "G-code" }.lowercase()}", Modifier.fillMaxWidth(), enabled) { change(z, false) }
        Text("Insert a pause command at the beginning of this layer. The plate is sliced again to apply it.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (pauseGcode.isBlank()) Text("This printer's Pause G-code (Printer settings › Machine G-code) is empty: the printer will not stop.",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        ticks.forEach { (type, tz) ->
            val layer = zs.indexOfFirst { abs(it - tz) < 1e-3f }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("${TICK_NAMES.getOrElse(type) { "G-code" }} · " + (if (layer >= 0) "layer ${layer + 1} · " else "") + mm(tz),
                    Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                if (layer >= 0) TextButton({ setLayers(state.low.coerceAtMost(layer), layer) }, enabled = enabled) { Text("Show") }
                LineIconButton(LineIcons.Close, "Delete") { if (enabled) change(tz, false) }
            }
        }
    }
}
