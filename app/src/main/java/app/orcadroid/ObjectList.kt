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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp

/** One row of Orca's object list. */
data class ListedObject(val name: String, val instances: Int, val overrides: Int, val volumes: List<ListedVolume>)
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
            out += ListedObject(f[1], f[2].toInt(), f[3].toInt(), volumes)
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
    if (objects.isEmpty()) return
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = 8.dp)) {
            Text("Objects", Modifier.padding(horizontal = 12.dp, vertical = 4.dp), style = MaterialTheme.typography.titleSmall)
            objects.forEachIndexed { i, o ->
                val selected = scene.selected == i
                Row(
                    Modifier.fillMaxWidth()
                        .background(if (selected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
                            RoundedCornerShape(6.dp))
                        .clickable(enabled = enabled) { scene.select(if (selected) -1 else i) }
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(o.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    if (o.instances > 1) Text("×${o.instances}", style = MaterialTheme.typography.labelMedium)
                    if (o.overrides > 0) Text("  ${o.overrides} setting(s)", style = MaterialTheme.typography.labelMedium)
                    if (selected) TextButton(enabled = enabled, onClick = { renaming = i }) { Text("Rename") }
                }
                if (selected) Column(Modifier.padding(start = 24.dp, end = 4.dp)) {
                    ObjectSettings(context, i, -1, scene.revision, enabled) { scene.changed() }
                }
                if (o.volumes.size > 1 || o.volumes.any { it.type != 0 }) for (v in o.volumes) {
                    Row(Modifier.fillMaxWidth().padding(start = 32.dp, end = 12.dp, top = 2.dp, bottom = 2.dp)) {
                        Text("${volumeKind(v.type)}: ${v.name}", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (v.overrides > 0) Text("${v.overrides} setting(s)", style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
    }
    if (renaming in objects.indices) SavePresetDialog(objects[renaming].name, { renaming = -1 }, title = "Rename object", confirm = "Rename") {
        runCatching { scene.rename(renaming, it) }.exceptionOrNull()?.message
    }
}
