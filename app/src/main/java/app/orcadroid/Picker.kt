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
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.window.Dialog

/**
 * A list to choose from; [onPick] and [onCancel] run on the main thread after the dialog closes.
 * Favourites: [favourites] are listed first at the top level; with [star], each choice has a star that toggles it
 * ([isFavourite] tells which are starred). [search]: more choices that only a search lists (the makers' printer models
 * in the maker list); [start]: the level to open at.
 */
class Picker(val title: String, val rows: List<PickRow>, val onCancel: () -> Unit = {},
             val favourites: () -> List<PickRow> = { emptyList() }, val isFavourite: (String) -> Boolean = { false },
             val star: ((String) -> Unit)? = null, val userRows: List<PickRow>? = null,
             val search: () -> List<PickRow> = { emptyList() }, val start: List<String> = emptyList(), val onPick: (String) -> Unit)

/** One choice: drill-down labels (last one shown at the deepest level) and the value it picks; [locked]: a maker's profile. */
data class PickRow(val path: List<String>, val value: String, val locked: Boolean = false)

fun flatRows(values: Array<String>) = values.map { PickRow(listOf(it), it) }

/** Printers: model, then nozzle. Filaments: brand, material, profile. Processes: one list. */
fun presetRows(type: Int): List<PickRow> {
    val rows = Native.presetRows(type).map { it.split('\t') }
    // Listed by Orca's label (a maker's filament without its " @printer"), searched by both; by name where two presets
    // of a group share a label (Orca shows one of them only, the others are not visible).
    val shared = rows.groupingBy { (_, group, sub, _, label) -> listOf(group, sub, label) }.eachCount().filterValues { it > 1 }.keys
    return rows.map { (name, group, sub, system, label) ->
        val locked = system == "1"
        val shown = if (listOf(group, sub, label) in shared) name else label
        when (type) {
            Native.PRINTER -> PickRow(listOf(group, sub), name, locked)
            Native.FILAMENT -> PickRow(listOf(group, sub, shown), name, locked)
            else -> PickRow(listOf(shown), name, locked)
        }
    }
}

/** Orca's lock: marks a maker's profile, which is never changed (its first edit makes a user copy). */
@Composable
fun LockMark(modifier: Modifier = Modifier) {
    val ink = MaterialTheme.colorScheme.onSurfaceVariant
    val icon = SvgIcons.get(LocalContext.current, "lock_closed", ink)
    Icon(icon, "Maker profile", modifier.size(14.dp), tint = Color.Unspecified)
}

/** Drill-down list (maker > model > nozzle, brand > material > profile); levels with one choice are skipped. Search finds profiles at any level. */
@Composable
fun PickerDialog(p: Picker, onClose: () -> Unit) {
    var query by remember(p) { mutableStateOf("") }
    var chosen by remember(p) { mutableStateOf(p.start) }
    var stars by remember(p) { mutableStateOf(0) } // bumped by a star toggle, to redraw
    val dismiss = { onClose(); p.onCancel() }
    val depth = p.rows.maxOfOrNull { it.path.size } ?: 1
    // Preset lists, as Orca's combos: the user's presets in a section of their own, then the makers' profiles.
    // [userRows]: the maker list, whose own presets are not among its rows (makers).
    val sectioned = p.userRows != null || p.rows.any { it.locked }
    val own = p.userRows ?: if (sectioned) p.rows.filter { !it.locked }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.value }) else emptyList()
    val browse = if (p.userRows == null && sectioned) p.rows.filter { it.locked } else p.rows
    // Follow single-choice levels down so nobody taps through a one-item list.
    var path = chosen
    fun options(prefix: List<String>) = browse.filter { it.path.take(prefix.size) == prefix }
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
                    (p.rows + p.userRows.orEmpty() + p.search()).filter { it.value.contains(q, true) || it.path.any { l -> l.contains(q, true) } }
                        // Values marked with a control character (user printers, models) show their last label.
                        .map { (if (it.value.first() < ' ') it.path.last() else it.value) to it }
                        .distinctBy { it.second.value }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.first })
                else options(path).map { label ->
                    label to if (path.size == depth - 1) browse.first { it.path == path + label } else null
                }
                val top = q.isEmpty() && chosen.isEmpty()
                LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    // Sections at the top level, each under a heading and set off by a divider:
                    // favourites, the user's own presets, then the makers' profiles.
                    fun section(title: String, rows: List<Pair<String, PickRow?>>, last: Boolean = false) {
                        item { Text(title, Modifier.padding(start = 12.dp, top = 4.dp), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                        items(rows) { (label, row) -> Entry(p, label, row, onClose, { stars++ }) { chosen = path + label } }
                        if (!last) item { HorizontalDivider(Modifier.padding(vertical = 8.dp)) }
                    }
                    // Empty sections are left out.
                    if (favs.isNotEmpty()) section("Favourites", favs)
                    if (top && own.isNotEmpty()) section("User presets", own.map { it.path.last() to it })
                    if (top && sectioned) section("System presets", entries, last = true)
                    else items(entries) { (label, row) -> Entry(p, label, row, onClose, { stars++ }) { chosen = path + label } }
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
            if (row?.locked == true) LockMark(Modifier.padding(end = 6.dp))
            Text(if (row == null) "$label  ›" else label, modifier = Modifier.fillMaxWidth())
        }
        val star = p.star
        if (row != null && star != null) TextButton(onClick = { star(row.value); starred() }) {
            Text(if (p.isFavourite(row.value)) "★" else "☆", style = MaterialTheme.typography.titleMedium)
        }
    }
}
