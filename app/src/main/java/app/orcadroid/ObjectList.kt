package app.orcadroid

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.DropdownMenu
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One row of Orca's object list. */
data class ListedObject(val name: String, val instances: Int, val overrides: Int, val volumes: List<ListedVolume>, val printable: Boolean = true)
data class ListedVolume(val type: Int, val name: String, val overrides: Int)

/** Orca's ModelVolumeType names, as its object list shows them. */
private fun volumeKind(type: Int) = when (type) {
    0 -> "Part"
    1 -> "Negative part"
    2 -> "Modifier"
    3 -> "Support blocker"
    4 -> "Support enforcer"
    else -> "Seam modifier"
}

fun readObjectList(): List<ListedObject> {
    val out = mutableListOf<ListedObject>()
    var volumes = mutableListOf<ListedVolume>()
    for (row in Native.objectList()) {
        val f = row.split('\t')
        if (f[0] == "object") {
            volumes = mutableListOf()
            out += ListedObject(f[1], f[2].toInt(), f[3].toInt(), volumes, f.getOrNull(4) != "0")
        } else volumes += ListedVolume(f[1].toInt(), f[2], f[3].toInt())
    }
    return out
}

/**
 * Orca's object list (Prepare sidebar): tap an object to select it, rename the selected one. Parts and modifiers show
 * under their object when there is more than a single part, as in Orca.
 */
@Composable
fun ObjectList(scene: Scene, enabled: Boolean) {
    val context = androidx.compose.ui.platform.LocalContext.current
    // Re-read on every model change.
    val objects = remember(scene.revision, scene.objectCount) { readObjectList() }
    var renaming by remember { mutableIntStateOf(-1) }
    // Selected part/modifier of the selected object (Orca selects volumes in its list), -1 for the object itself.
    var volume by remember(scene.selected) { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf<String?>(null) }
    // Orca's multi-selection (Ctrl+click there): a picking mode with check boxes, for Assemble.
    var picking by remember { mutableStateOf(false) }
    var picked by remember(scene.revision, scene.objectCount) { mutableStateOf(emptySet<Int>()) }
    if (objects.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Objects", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (picking) {
                    TextButton(enabled = enabled, onClick = { picked = objects.indices.toSet() }) { Text("Select all") }
                    TextButton(enabled = enabled && picked.size > 1, onClick = {
                        error = runCatching { val a = Native.assemble(picked.toIntArray()); picking = false; scene.reload(select = a) }
                            .exceptionOrNull()?.message
                    }) { Text("Assemble") }
                }
                if (objects.size > 1) TextButton(enabled = enabled, onClick = { picking = !picking; picked = emptySet() }) {
                    Text(if (picking) "Done" else "Select")
                }
            }
            error?.let { Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            objects.forEachIndexed { i, o ->
                val selected = scene.selected == i
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
                            RoundedCornerShape(6.dp))
                        .clickable(enabled = enabled) {
                            if (picking) picked = if (i in picked) picked - i else picked + i
                            else scene.select(if (selected) -1 else i)
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (picking) androidx.compose.material3.Checkbox(i in picked, null)
                    Text(o.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (o.instances > 1) Text("×${o.instances}", style = MaterialTheme.typography.labelMedium)
                    if (o.overrides > 0) Text("  ${o.overrides} setting(s)", style = MaterialTheme.typography.labelMedium)
                    if (!o.printable) Text("  not printable", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
                    if (selected && !picking) {
                        TextButton(enabled = enabled, onClick = { renaming = i }) { Text("Rename") }
                        AddVolumeMenu(enabled) { type, shape ->
                            error = runCatching { volume = Native.addVolume(i, type, shape); scene.reload(select = i) }.exceptionOrNull()?.message
                        }
                    }
                }
                if (o.volumes.size > 1 || o.volumes.any { it.type != 0 }) o.volumes.forEachIndexed { vi, v ->
                    val on = selected && volume == vi
                    Row(Modifier.fillMaxWidth()
                            .background(if (on) MaterialTheme.colorScheme.tertiaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f))
                            .clickable(enabled = enabled) {
                                if (!selected) scene.select(i); volume = if (on) -1 else vi
                                if (!on) scene.editEmboss(vi) // a text or SVG part opens in its tool, as in Orca
                            }
                            .padding(start = 32.dp, end = 12.dp, top = 2.dp, bottom = 2.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text("${volumeKind(v.type)}: ${v.name}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (v.overrides > 0) Text("${v.overrides} setting(s)", style = MaterialTheme.typography.labelSmall)
                        if (on) TextButton(enabled = enabled, onClick = {
                            error = runCatching { Native.deleteVolume(i, vi); volume = -1; scene.reload(select = i) }.exceptionOrNull()?.message
                        }) { Text("Delete") }
                    }
                }
                // Orca's Assemble for one object's parts: they merge into a single part.
                if (selected && !picking && o.volumes.count { it.type == 0 } > 1)
                    TextButton(enabled = enabled, modifier = Modifier.padding(start = 24.dp), onClick = {
                        error = runCatching { Native.mergeParts(i); volume = -1; scene.reload(select = i) }.exceptionOrNull()?.message
                    }) { Text("Assemble into a single part") }
                if (selected && !picking) Column(Modifier.padding(start = 24.dp, end = 4.dp)) {
                    // Parts and modifiers take settings; negative parts and support volumes have none in Orca.
                    val vt = o.volumes.getOrNull(volume)?.type
                    if (vt != null) {
                        // Orca's part manipulation: position in world coordinates.
                        val pos = remember(i, volume, scene.revision) { Native.getVolumePosition(i, volume) }
                        val set = { k: Int, v: Float ->
                            val p = pos.copyOf().also { it[k] = v }
                            error = runCatching { Native.setVolumePosition(i, volume, p[0], p[1], p[2]); scene.reload(select = i) }
                                .exceptionOrNull()?.message
                        }
                        Row(Modifier.padding(top = 4.dp), horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(8.dp)) {
                            NumField("X mm", pos[0], Modifier.weight(1f)) { set(0, it) }
                            NumField("Y mm", pos[1], Modifier.weight(1f)) { set(1, it) }
                            NumField("Z mm", pos[2], Modifier.weight(1f)) { set(2, it) }
                        }
                    }
                    if (volume < 0 || vt == 0 || vt == 2)
                        androidx.compose.runtime.key(volume) { ObjectSettings(context, i, volume, scene.revision, enabled) { scene.changed() } }
                }
            }
        }
    }
    if (renaming in objects.indices) SavePresetDialog(objects[renaming].name, { renaming = -1 }, title = "Rename object", confirm = "Rename") {
        runCatching { scene.rename(renaming, it) }.exceptionOrNull()?.message
    }
}

/** Orca's object menu entries that add volumes: type (ModelVolumeType), then the shape. */
@Composable
private fun AddVolumeMenu(enabled: Boolean, onAdd: (type: Int, shape: String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var type by remember { mutableIntStateOf(-1) }
    Box {
        TextButton(enabled = enabled, onClick = { type = -1; open = true }) { Text("Add ▾") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            if (type < 0) listOf("Add Part", "Add Negative Part", "Add Modifier", "Add Support Blocker", "Add Support Enforcer")
                .forEachIndexed { t, label -> DropdownMenuItem(text = { Text("$label ▸") }, onClick = { type = t }) }
            else listOf("Cube", "Cylinder", "Sphere", "Cone", "Disc", "Torus").forEach { shape ->
                DropdownMenuItem(text = { Text(shape) }, onClick = { open = false; onAdd(type, shape) })
            }
        }
    }
}
