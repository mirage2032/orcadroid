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

/** Orca's text tool (Emboss): what to write and how; a tap on the selected object adds it there. */
@Composable
fun TextPanel(scene: Scene) {
    val spec = scene.textSpec
    val fonts = remember { systemFonts() }
    var fontMenu by remember { mutableStateOf(false) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Text", style = MaterialTheme.typography.titleSmall)
            Text("Tap the object where the text goes.", style = MaterialTheme.typography.bodySmall)
            OutlinedTextField(spec.text, { scene.textSpec = spec.copy(text = it) }, Modifier.fillMaxWidth(), label = { Text("Text") })
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Font:", Modifier.weight(1f))
                Box {
                    TextButton(onClick = { fontMenu = true }) { Text(java.io.File(spec.font).nameWithoutExtension + " ▾") }
                    DropdownMenu(fontMenu, onDismissRequest = { fontMenu = false }, Modifier.heightIn(max = 400.dp)) {
                        fonts.forEach { f ->
                            DropdownMenuItem(text = { Text(f.nameWithoutExtension) }, onClick = { fontMenu = false; scene.textSpec = spec.copy(font = f.path) })
                        }
                    }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Height mm", spec.size, Modifier.weight(1f)) { if (it > 0f) scene.textSpec = spec.copy(size = it) }
                NumField("Depth mm", spec.depth, Modifier.weight(1f)) { if (it > 0f) scene.textSpec = spec.copy(depth = it) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Part", 1 to "Negative part", 2 to "Modifier").forEach { (t, name) ->
                    FilterChip(spec.type == t, { scene.textSpec = spec.copy(type = t) }, label = { Text(name) })
                }
            }
            scene.textError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
