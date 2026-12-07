package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog

/**
 * A list to choose from; [onPick] and [onCancel] run on the main thread after the dialog closes.
 * Favourites: [favourites] are listed first at the top level; with [star], each choice has a star that toggles it
 * ([isFavourite] tells which are starred).
 */
class Picker(val title: String, val rows: List<PickRow>, val onCancel: () -> Unit = {},
             val favourites: () -> List<PickRow> = { emptyList() }, val isFavourite: (String) -> Boolean = { false },
             val star: ((String) -> Unit)? = null, val onPick: (String) -> Unit)

/** One choice: drill-down labels (last one shown at the deepest level) and the value it picks. */
data class PickRow(val path: List<String>, val value: String)

fun flatRows(values: Array<String>) = values.map { PickRow(listOf(it), it) }

/** Printers: model, then nozzle. Filaments: brand, material, profile. Processes: one list. */
fun presetRows(type: Int) = Native.presetRows(type).map { row ->
    val (name, group, sub) = row.split('\t')
    when (type) {
        Native.PRINTER -> PickRow(listOf(group, sub), name)
        Native.FILAMENT -> PickRow(listOf(group, sub, name), name)
        else -> PickRow(listOf(name), name)
    }
}

/** Drill-down list (maker > model > nozzle, brand > material > profile); levels with one choice are skipped. Search finds profiles at any level. */
@Composable
fun PickerDialog(p: Picker, onClose: () -> Unit) {
    var query by remember(p) { mutableStateOf("") }
    var chosen by remember(p) { mutableStateOf(listOf<String>()) }
    var stars by remember(p) { mutableStateOf(0) } // bumped by a star toggle, to redraw
    val dismiss = { onClose(); p.onCancel() }
    val depth = p.rows.maxOfOrNull { it.path.size } ?: 1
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
                @Suppress("UNUSED_EXPRESSION") stars
                val favs = if (q.isEmpty() && chosen.isEmpty()) p.favourites().map { it.path.last() to it } else emptyList()
                val entries: List<Pair<String, PickRow?>> = if (q.isNotEmpty())
                    p.rows.filter { it.value.contains(q, true) || it.path.any { l -> l.contains(q, true) } }
                        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.value }).map { it.value to it }
                else options(path).map { label ->
                    label to if (path.size == depth - 1) p.rows.first { it.path == path + label } else null
                }
                LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    // Favourites under their own heading, set off from the full list by a divider.
                    if (favs.isNotEmpty()) {
                        item { Text("Favourites", Modifier.padding(start = 12.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        items(favs) { (label, row) -> Entry(p, label, row, onClose, { stars++ }) { chosen = path + label } }
                        item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    }
                    items(entries) { (label, row) -> Entry(p, label, row, onClose, { stars++ }) { chosen = path + label } }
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

/** One line of the picker: a choice to pick (with its star when the picker has them) or a level to open. */
@Composable
private fun Entry(p: Picker, label: String, row: PickRow?, onClose: () -> Unit, starred: () -> Unit, open: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { if (row != null) { onClose(); p.onPick(row.value) } else open() }, modifier = Modifier.weight(1f)) {
            Text(if (row == null) "$label  ›" else label, modifier = Modifier.fillMaxWidth())
        }
        val star = p.star
        if (row != null && star != null) TextButton(onClick = { star(row.value); starred() }) {
            Text(if (p.isFavourite(row.value)) "★" else "☆", style = MaterialTheme.typography.titleMedium)
        }
    }
}
