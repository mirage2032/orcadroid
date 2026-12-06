package app.orcadroid

import android.net.Uri
import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import java.io.File
import java.util.Locale

/** Copies a picked SVG into app storage (Orca keeps the file's path to reload it) and returns its path. */
private fun importSvg(context: android.content.Context, uri: Uri): String {
    val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst()) c.getString(0) else null
    }?.replace('/', '_') ?: "image.svg"
    val dir = File(context.filesDir, "svg").apply { mkdirs() }
    val out = File(dir, if (name.endsWith(".svg", true)) name else "$name.svg")
    context.contentResolver.openInputStream(uri)!!.use { input -> out.outputStream().use { input.copyTo(it) } }
    return out.path
}

/** Orca's SVG tool: choose a file, its size, depth and rotation; a tap on the selected object places it there. */
@Composable
fun SvgPanel(scene: Scene) {
    val context = LocalContext.current
    val editing = scene.svgTarget >= 0
    var spec by remember(scene.svgTarget, scene.selected) { mutableStateOf(scene.svgSpec) }
    LaunchedEffect(spec) {
        if (spec == scene.svgSpec) return@LaunchedEffect
        delay(400)
        scene.updateSvgSpec(spec)
    }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) runCatching { importSvg(context, uri) }
            .onSuccess { spec = spec.copy(path = it, width = 0f) } // a new file starts at its own size
            .onFailure { scene.svgError = it.message }
    }
    Column(Modifier.fillMaxWidth()) { // inside the floating tool card, which has the frame and title
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (editing) "Edit SVG" else "SVG", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                if (editing) TextButton(onClick = { scene.newSvg() }) { Text("New SVG") }
            }
            Text(when {
                spec.path.isEmpty() -> "Choose an SVG file, then tap the object where it goes."
                editing -> "Changes apply to this SVG; tap the object to move it there."
                else -> "Tap the object where the SVG goes; tap an SVG part to edit it."
            }, style = MaterialTheme.typography.bodySmall)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (spec.path.isEmpty()) "No file" else File(spec.path).name, Modifier.weight(1f), maxLines = 1)
                OutlinedButton(onClick = { pick.launch(arrayOf("image/svg+xml", "*/*")) }) { Text(if (spec.path.isEmpty()) "Choose SVG…" else "Change…") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                // Width keeps the aspect ratio; 0 is the file's own size.
                NumField("Width mm", spec.width, Modifier.weight(1f)) { if (it >= 0f) spec = spec.copy(width = it) }
                NumField("Depth mm", spec.depth, Modifier.weight(1f)) { if (it > 0f) spec = spec.copy(depth = it) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(0 to "Part", 1 to "Negative part", 2 to "Modifier").forEach { (t, name) ->
                    FilterChip(spec.type == t, { spec = spec.copy(type = t) }, label = { Text(name) })
                }
            }
            Text("Rotation: " + String.format(Locale.US, "%.0f°", spec.angle))
            Slider(spec.angle, { spec = spec.copy(angle = Math.round(it).toFloat()) }, valueRange = -180f..180f)
            scene.svgError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
