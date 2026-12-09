package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/**
 * Orca's plate filament sequences (PlateSettingsDialog: DragCanvas, OtherLayersSeqPanel) as plate config text:
 * first_layer_print_sequence is the filament order ("2,1"); other_layers_print_sequence holds, per layer range,
 * begin layer, end layer and the order, with other_layers_print_sequence_nums the range count (ParameterUtils.cpp).
 */
data class LayerSeq(val begin: Int, val end: Int, val order: List<Int>)

/** PlateSettingsDialog's MIN_LAYER_VALUE and MAX_LAYER_VALUE ("End"): the first layer has its own sequence. */
const val SEQ_MIN_LAYER = 2
const val SEQ_END_LAYER = Int.MAX_VALUE - 1

private fun ints(text: String) = text.split(',').mapNotNull { it.trim().toIntOrNull() }

/** [saved] kept where it names filaments that exist, the others appended: 1..[count] by default (DragCanvas's order). */
fun filamentOrder(saved: List<Int>, count: Int): List<Int> =
    (saved.filter { it in 1..count }.distinct() + (1..count)).distinct()

fun parseOtherLayers(values: String, nums: String, count: Int): List<LayerSeq> {
    val n = nums.trim().toIntOrNull() ?: 0
    val all = ints(values)
    if (n <= 0 || all.size % n != 0 || all.size / n < 3) return emptyList() // as get_other_layers_print_sequence
    return all.chunked(all.size / n).map { LayerSeq(it[0], it[1], filamentOrder(it.drop(2), count)) }
}

/** Orca sorts the ranges by their first layer when the dialog is confirmed (LayerSeqInfo::operator<). */
fun serializeOtherLayers(seqs: List<LayerSeq>): Pair<String, String> =
    seqs.sortedWith(compareBy({ it.begin }, { it.end })).flatMap { listOf(it.begin, it.end) + it.order }.joinToString(",") to seqs.size.toString()

/** The filament order, top first: each filament can move up or down (Orca drags them). */
@Composable
fun FilamentOrderList(order: List<Int>, filaments: List<Filament>, onChange: (List<Int>) -> Unit) {
    Column {
        order.forEachIndexed { i, f ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                FilamentSwatch(f - 1, filaments.getOrNull(f - 1)?.colour.orEmpty(), 24)
                Text(filaments.getOrNull(f - 1)?.let { Native.presetLabel(Native.FILAMENT, it.preset) } ?: "Filament $f", Modifier.weight(1f).padding(start = 8.dp),
                    style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                fun move(to: Int) = onChange(order.toMutableList().apply { add(to, removeAt(i)) })
                // Side by side and narrow, so the name keeps the width.
                androidx.compose.material3.IconButton(onClick = { move(i - 1) }, enabled = i > 0) { Text("↑") }
                androidx.compose.material3.IconButton(onClick = { move(i + 1) }, enabled = i < order.size - 1) { Text("↓") }
            }
        }
    }
}

/** OtherLayersSeqPanel's ranges: first and last layer (blank: End), each with its own order; ranges can be added. */
@Composable
fun OtherLayersList(seqs: List<LayerSeq>, filaments: List<Filament>, onChange: (List<LayerSeq>) -> Unit) {
    val count = filaments.size.coerceAtLeast(1)
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        seqs.forEachIndexed { i, s ->
            fun set(n: LayerSeq) = onChange(seqs.toMutableList().apply { this[i] = n })
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(if (s.begin > 0) s.begin.toString() else "", { t -> set(s.copy(begin = if (t.isBlank()) 0 else t.toIntOrNull() ?: s.begin)) },
                    Modifier.width(96.dp),
                    label = { Text("From layer") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                OutlinedTextField(if (s.end >= SEQ_END_LAYER) "" else s.end.toString(),
                    { t -> set(s.copy(end = if (t.isBlank()) SEQ_END_LAYER else t.toIntOrNull() ?: s.end)) }, Modifier.width(96.dp),
                    label = { Text("To layer") }, placeholder = { Text("End") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
                if (seqs.size > 1) TextButton(onClick = { onChange(seqs.toMutableList().apply { removeAt(i) }) }) { Text("✕") }
            }
            FilamentOrderList(s.order, filaments) { set(s.copy(order = it)) }
        }
        TextButton(onClick = { onChange(seqs + LayerSeq(SEQ_MIN_LAYER, SEQ_END_LAYER, filamentOrder(emptyList(), count))) }) { Text("+ Add layer range") }
    }
}

/** Ranges Orca would refuse: a first layer below 2, or an end before the start (LayerNumberTextInput's checks). */
fun otherLayersError(seqs: List<LayerSeq>): String? = seqs.firstOrNull { it.begin < SEQ_MIN_LAYER || it.end < it.begin }?.let {
    if (it.begin < SEQ_MIN_LAYER) "Layer ranges start at layer $SEQ_MIN_LAYER: the first layer has its own sequence."
    else "A layer range ends before it starts."
}
