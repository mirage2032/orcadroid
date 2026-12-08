package app.orcadroid

import androidx.compose.foundation.shape.CircleShape

import androidx.compose.foundation.layout.size

import androidx.compose.foundation.background

import androidx.compose.runtime.DisposableEffect

import androidx.compose.runtime.LaunchedEffect

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.unit.dp

// The two chosen parts as drawn over the model: the one cut from (teal), the one cut with (red).
private val SRC_COLOR = floatArrayOf(0f, 0.59f, 0.53f, 0.6f)
private val TOOL_COLOR = floatArrayOf(0.9f, 0.25f, 0.2f, 0.6f)

/** Orca's Mesh Boolean panel: union, difference or intersection of two parts of the selected object. */
@Composable
fun BooleanPanel(scene: Scene) {
    val obj = scene.selected
    val volumes = remember(obj, scene.revision) { readObjectList().getOrNull(obj)?.volumes.orEmpty() }
    var op by remember { mutableIntStateOf(0) }
    var src by remember(obj, scene.revision) { mutableIntStateOf(0) }
    var tool by remember(obj, scene.revision) { mutableIntStateOf(1) }
    var deleteInput by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    // Show the two picked parts on the model while choosing; cleared when the tool closes.
    LaunchedEffect(obj, src, tool, volumes.size) {
        // Cleared once a boolean leaves one part: the highlight is a copy of the old meshes and kept the deleted tool drawn.
        if (volumes.size >= 2) scene.highlightVolumes(obj, intArrayOf(src, tool), SRC_COLOR + TOOL_COLOR)
        else scene.highlightVolumes(-1, IntArray(0), FloatArray(0))
    }
    DisposableEffect(Unit) { onDispose { scene.highlightVolumes(-1, IntArray(0), FloatArray(0)) } }
    Column(Modifier.fillMaxWidth()) { // inside the floating tool card, which has the frame and title
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            if (volumes.size < 2) {
                // Orca offers the tool only for an object with more than one part.
                Text("The object needs two or more parts: add one from the object list (Add ▾).")
                return@Column
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Union", "Difference", "Intersection").forEachIndexed { i, name ->
                    FilterChip(op == i, { op = i }, label = { Text(name) })
                }
            }
            VolumePicker(if (op == 0) "Part 1" else "Part to cut from", SRC_COLOR, volumes, src) { src = it }
            VolumePicker(if (op == 0) "Part 2" else "Part to cut with", TOOL_COLOR, volumes, tool) { tool = it }
            if (op != 0) Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(deleteInput, { deleteInput = it })
                Text("Delete input")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Button(enabled = src != tool, onClick = {
                error = runCatching { Native.meshBoolean(obj, src, tool, op, deleteInput); scene.reload(select = obj) }.exceptionOrNull()?.message
            }) { Text(listOf("Union", "Difference", "Intersection")[op]) }
        }
    }
}

@Composable
private fun VolumePicker(label: String, color: FloatArray, volumes: List<ListedVolume>, value: Int, onPick: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Row(verticalAlignment = Alignment.CenterVertically) {
        // Its colour on the model.
        Box(Modifier.padding(end = 8.dp).size(14.dp).background(androidx.compose.ui.graphics.Color(color[0], color[1], color[2]), CircleShape))
        Text("$label:", Modifier.weight(1f))
        Box {
            TextButton(onClick = { open = true }) { Text((volumes.getOrNull(value)?.name ?: "—") + " ▾") }
            DropdownMenu(open, onDismissRequest = { open = false }) {
                volumes.forEachIndexed { i, v -> DropdownMenuItem(text = { Text(v.name) }, onClick = { open = false; onPick(i) }) }
            }
        }
    }
}
