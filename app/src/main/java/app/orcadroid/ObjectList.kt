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
data class ListedObject(val name: String, val instances: Int, val overrides: Int, val volumes: List<ListedVolume>, val printable: Boolean = true,
                        val extruder: Int = 1)
data class ListedVolume(val type: Int, val name: String, val overrides: Int, val emboss: Boolean = false, val extruder: Int = 0)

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
    val objects = org.json.JSONArray(Native.objectList())
    return List(objects.length()) { i ->
        val o = objects.getJSONObject(i)
        val v = o.getJSONArray("volumes")
        ListedObject(o.getString("name"), o.getInt("instances"), o.getInt("overrides"), List(v.length()) { j ->
            val p = v.getJSONObject(j)
            ListedVolume(p.getInt("type"), p.getString("name"), p.getInt("overrides"), p.getBoolean("emboss"), p.getInt("extruder"))
        }, o.getBoolean("printable"), o.getInt("extruder"))
    }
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
    val filaments = remember(scene.revision) { readFilaments() }
    var renaming by remember { mutableIntStateOf(-1) }
    // Selected part/modifier of the selected object (Orca selects volumes in its list), -1 for the object itself.
    var volume by remember(scene.selected) { mutableIntStateOf(-1) }
    var error by remember { mutableStateOf<String?>(null) }
    // Orca's multi-selection (Ctrl+click there): check boxes that add to the selection, the same one as a long
    // press in the 3D view; shown while picking or whenever several objects are selected.
    var picking by remember { mutableStateOf(false) }
    val checks = picking || scene.group.isNotEmpty()
    if (objects.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Row(Modifier.padding(start = 12.dp, end = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                Text("Objects", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (checks) TextButton(enabled = enabled, onClick = { scene.selectGroup(objects.indices.toSet()) }) { Text("Select all") }
                if (scene.group.isNotEmpty()) TextButton(enabled = enabled, onClick = { picking = false; error = scene.assembleGroup() }) { Text("Assemble") }
                if (objects.size > 1) TextButton(enabled = enabled, onClick = {
                    if (checks) { picking = false; scene.select(-1) } else picking = true
                }) { Text(if (checks) "Done" else "Select") }
            }
            error?.let { Text(it, Modifier.padding(horizontal = 12.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            objects.forEachIndexed { i, o ->
                val selected = scene.selected == i && !checks
                val member = i in scene.members
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (selected || member) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
                            RoundedCornerShape(6.dp))
                        .clickable(enabled = enabled) {
                            if (checks) scene.toggleInGroup(i)
                            else scene.select(if (selected) -1 else i)
                        }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (checks) androidx.compose.material3.Checkbox(member, null)
                    Text(o.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (o.instances > 1) Text("×${o.instances}", style = MaterialTheme.typography.labelMedium)
                    if (o.overrides > 0) Text("  ${o.overrides} setting(s)", style = MaterialTheme.typography.labelMedium)
                    if (!o.printable) Text("  not printable", style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.outline)
                    if (filaments.size > 1) FilamentChoice(filaments, o.extruder, false, enabled) {
                        error = runCatching { Native.setExtruder(i, -1, it); scene.changed() }.exceptionOrNull()?.message
                    }
                    if (selected) {
                        TextButton(enabled = enabled, onClick = { renaming = i }) { Text("Rename") }
                        AddVolumeMenu(enabled, onRanges = {
                            error = runCatching { Native.addLayerRange(i, -1); scene.changed() }.exceptionOrNull()?.message
                        }) { type, shape ->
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
                        // Parts and modifiers print with a filament; negative and support volumes have none (Orca).
                        if (filaments.size > 1 && (v.type == 0 || v.type == 2)) FilamentChoice(filaments, v.extruder, true, enabled) {
                            error = runCatching { Native.setExtruder(i, vi, it); scene.changed() }.exceptionOrNull()?.message
                        }
                        // Orca's "Change type": Part, Negative Part, Modifier, and the support volumes except for text / SVG.
                        if (on) Box {
                            var open by remember { mutableStateOf(false) }
                            TextButton(enabled = enabled, onClick = { open = true }) { Text("Type ▾") }
                            DropdownMenu(open, onDismissRequest = { open = false }) {
                                listOf("Part", "Negative Part", "Modifier", "Support Blocker", "Support Enforcer").forEachIndexed { t, label ->
                                    if (t < 3 || !v.emboss) DropdownMenuItem(text = { Text(label) }, enabled = t != v.type, onClick = {
                                        open = false
                                        error = runCatching { volume = Native.setVolumeType(i, vi, t); scene.reload(select = i) }.exceptionOrNull()?.message
                                    })
                                }
                            }
                        }
                        if (on && v.type == 0 && !v.emboss) (androidx.compose.ui.platform.LocalContext.current as? MainActivity)?.let { activity ->
                            TextButton(enabled = enabled, onClick = { activity.replaceFile(i, vi) }) { Text("Replace…") }
                        }
                        if (on) TextButton(enabled = enabled, onClick = {
                            error = runCatching { Native.deleteVolume(i, vi); volume = -1; scene.reload(select = i) }.exceptionOrNull()?.message
                        }) { Text("Delete") }
                    }
                }
                // Orca's Assemble for one object's parts: they merge into a single part.
                if (selected && o.volumes.count { it.type == 0 } > 1)
                    TextButton(enabled = enabled, modifier = Modifier.padding(start = 24.dp), onClick = {
                        error = runCatching { Native.mergeParts(i); volume = -1; scene.reload(select = i) }.exceptionOrNull()?.message
                    }) { Text("Assemble into a single part") }
                if (selected) LayerRanges(scene, i, enabled) { error = it }
                if (selected) Column(Modifier.padding(start = 24.dp, end = 4.dp)) {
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
/** Orca's object list filament column: the swatch, tapped for the list of filaments ("Default" follows the object). */
@Composable
private fun FilamentChoice(filaments: List<Filament>, extruder: Int, part: Boolean, enabled: Boolean, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.padding(horizontal = 4.dp)) {
        if (extruder == 0) TextButton(enabled = enabled, onClick = { open = true }) { Text("Default", style = MaterialTheme.typography.labelSmall) }
        else FilamentSwatch(extruder - 1, filaments.getOrNull(extruder - 1)?.colour.orEmpty(), 24) { if (enabled) open = true }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            if (part) DropdownMenuItem(text = { Text("Default (the object's)") }, onClick = { open = false; onPick(0) })
            filaments.forEachIndexed { k, f ->
                DropdownMenuItem(leadingIcon = { FilamentSwatch(k, f.colour, 24) }, text = { Text(Native.presetLabel(Native.FILAMENT, f.preset), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    onClick = { open = false; onPick(k + 1) })
            }
        }
    }
}

@Composable
private fun AddVolumeMenu(enabled: Boolean, onRanges: () -> Unit, onAdd: (type: Int, shape: String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var type by remember { mutableIntStateOf(-1) }
    Box {
        TextButton(enabled = enabled, onClick = { type = -1; open = true }) { Text("Add ▾") }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            if (type < 0) listOf("Add Part", "Add Negative Part", "Add Modifier", "Add Support Blocker", "Add Support Enforcer")
                .forEachIndexed { t, label -> DropdownMenuItem(text = { Text("$label ▸") }, onClick = { type = t }) }
            if (type < 0) DropdownMenuItem(text = { Text("Height Range Modifier") }, onClick = { open = false; onRanges() })
            else listOf("Cube", "Cylinder", "Sphere", "Cone", "Disc", "Torus").forEach { shape ->
                DropdownMenuItem(text = { Text(shape) }, onClick = { open = false; onAdd(type, shape) })
            }
        }
    }
}

/**
 * Orca's Height Range Modifier under an object: each range's bottom and top Z (from the object's bottom), its own
 * settings (layer height first, as Orca seeds it), a + to add the next range and a ✕ to remove it.
 */
@Composable
private fun LayerRanges(scene: Scene, obj: Int, enabled: Boolean, onError: (String?) -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val r = remember(obj, scene.revision) { Native.layerRanges(obj) }
    if (r.isEmpty()) return
    Column(Modifier.padding(start = 24.dp, end = 4.dp, top = 4.dp)) {
        Text("Height ranges", style = MaterialTheme.typography.labelLarge)
        for (k in 0 until r.size / 2) androidx.compose.runtime.key(k, r[2 * k], r[2 * k + 1]) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = androidx.compose.foundation.layout.Arrangement.spacedBy(6.dp)) {
                NumField("From mm", r[2 * k], Modifier.weight(1f)) { lo ->
                    onError(runCatching { Native.setLayerRange(obj, k, lo, r[2 * k + 1]); scene.changed() }.exceptionOrNull()?.message)
                }
                NumField("To mm", r[2 * k + 1], Modifier.weight(1f)) { hi ->
                    onError(runCatching { Native.setLayerRange(obj, k, r[2 * k], hi); scene.changed() }.exceptionOrNull()?.message)
                }
                TextButton(enabled = enabled, onClick = {
                    onError(if (Native.addLayerRange(obj, k)) { scene.changed(); null } else "No room for another range there")
                }) { Text("+") }
                TextButton(enabled = enabled, onClick = { Native.deleteLayerRange(obj, k); scene.changed() }) { Text("✕") }
            }
            Column(Modifier.padding(start = 8.dp)) { ObjectSettings(context, obj, -2 - k, scene.revision, enabled) { scene.changed() } }
        }
    }
}
