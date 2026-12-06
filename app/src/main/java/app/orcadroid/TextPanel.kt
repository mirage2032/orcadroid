package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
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
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.util.Locale

/**
 * Orca's text tool (Emboss): the options for new text, or for the text part being edited (tap existing text, or its
 * row in the object list). Edits rebuild the open text after a short pause, like Orca's live update.
 */
@Composable
fun TextPanel(scene: Scene) {
    val fonts = remember { systemFonts() }
    var fontMenu by remember { mutableStateOf(false) }
    var advanced by remember { mutableStateOf(false) }
    val editing = scene.textTarget >= 0
    // The panel's own copy, pushed to the scene after a pause so typing doesn't rebuild the mesh per key.
    var spec by remember(scene.textTarget, scene.selected) { mutableStateOf(scene.textSpec) }
    LaunchedEffect(spec) {
        if (spec == scene.textSpec) return@LaunchedEffect
        delay(400)
        scene.updateTextSpec(spec)
    }
    val volumes = remember(scene.selected, scene.revision) { readObjectList().getOrNull(scene.selected)?.volumes.orEmpty() }
    Column(Modifier.fillMaxWidth()) { // inside the floating tool card, which has the frame and title
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (editing) "Edit text: ${volumes.getOrNull(scene.textTarget)?.name.orEmpty()}" else "Text",
                    Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, maxLines = 1)
                if (editing) TextButton(onClick = { scene.newText() }) { Text("New text") }
            }
            Text(if (editing) "Changes apply to this text; tap the object to move it there. New text adds another."
                 else "Tap the object where the text goes; tap existing text to edit it.",
                style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(spec.text, { spec = spec.copy(text = it) }, Modifier.fillMaxWidth(), label = { Text("Text") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Font:", Modifier.weight(1f))
                Box {
                    TextButton(onClick = { fontMenu = true }) { Text(java.io.File(spec.font).nameWithoutExtension + " ▾") }
                    DropdownMenu(fontMenu, onDismissRequest = { fontMenu = false }, Modifier.heightIn(max = 400.dp)) {
                        fonts.forEach { f ->
                            DropdownMenuItem(text = { Text(f.nameWithoutExtension) }, onClick = { fontMenu = false; spec = spec.copy(font = f.path) })
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Height mm", spec.size, Modifier.weight(1f)) { if (it > 0f) spec = spec.copy(size = it) }
                NumField("Depth mm", spec.depth, Modifier.weight(1f)) { if (it > 0f) spec = spec.copy(depth = it) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Part", 1 to "Negative part", 2 to "Modifier").forEach { (t, name) ->
                    FilterChip(spec.type == t, { spec = spec.copy(type = t) }, label = { Text(name) })
                }
            }
            // Orca's Rotation slider: clockwise degrees about the text's normal.
            Text("Rotation: " + String.format(Locale.US, "%.0f°", spec.angle))
            Slider(spec.angle, { spec = spec.copy(angle = Math.round(it).toFloat()) }, valueRange = -180f..180f)
            TextButton(onClick = { advanced = !advanced }) { Text(if (advanced) "Hide advanced" else "Advanced") }
            if (advanced) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Left", 1 to "Center", 2 to "Right").forEach { (a, name) ->
                        FilterChip(spec.align == a, { spec = spec.copy(align = a) }, label = { Text(name) })
                    }
                }
                // Orca's units: gaps and boldness in font points, skew as a ratio.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Char gap pt", spec.charGap.toFloat(), Modifier.weight(1f)) { spec = spec.copy(charGap = Math.round(it)) }
                    NumField("Line gap pt", spec.lineGap.toFloat(), Modifier.weight(1f)) { spec = spec.copy(lineGap = Math.round(it)) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Boldness pt", spec.boldness, Modifier.weight(1f)) { spec = spec.copy(boldness = it) }
                    NumField("Skew ratio", spec.skew, Modifier.weight(1f)) { spec = spec.copy(skew = it.coerceIn(-1f, 1f)) }
                }
            }
            scene.textError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
