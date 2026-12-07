package app.orcadroid

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.unit.dp
import java.util.Locale

/** Orca's Variable layer height panel: Adaptive (Quality / Speed), Smooth (Radius, Keep min) and Reset. */
@Composable
fun LayersPanel(scene: Scene) {
    val obj = scene.selected
    var quality by rememberSaveable { mutableFloatStateOf(0.5f) } // Orca's m_adaptive_quality
    var radius by rememberSaveable { mutableIntStateOf(5) }        // HeightProfileSmoothingParams defaults
    var keepMin by rememberSaveable { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var profile by remember(obj, scene.revision) { mutableStateOf(runCatching { Native.layerProfile(obj, -1, 0f, 0, false) }.getOrNull()) }
    fun run(action: Int) {
        runCatching { Native.layerProfile(obj, action, quality, radius, keepMin) }
            .onSuccess { profile = it; error = null; scene.reload(select = obj) }
            .onFailure { error = it.message }
    }
    Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TonalButton(Modifier.width(104.dp), true, { run(1) }) { Text("Adaptive") }
            Text("Quality / Speed", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
            Slider(quality, { quality = it }, Modifier.weight(1f))
            Text(String.format(Locale.US, "%.2f", quality), Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            TonalButton(Modifier.width(104.dp), true, { run(2) }) { Text("Smooth") }
            Text("Radius", Modifier.padding(horizontal = 8.dp), style = MaterialTheme.typography.bodySmall)
            Slider(radius.toFloat(), { radius = it.toInt() }, Modifier.weight(1f), valueRange = 1f..10f, steps = 8)
            Text("$radius", Modifier.width(36.dp), style = MaterialTheme.typography.bodySmall)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Checkbox(keepMin, { keepMin = it })
            Text("Keep min", Modifier.weight(1f))
            TonalButton(Modifier.width(104.dp), true, { run(0) }) { Text("Reset") }
        }
        profile?.let { ProfileChart(it) }
        error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    }
}

/** The layer height (across) at each height of the object (up), as Orca's bar beside the object. */
@Composable
private fun ProfileChart(p: FloatArray) {
    if (p.size < 4) return
    val zMax = p[p.size - 2].coerceAtLeast(0.01f)
    val hMin = (0 until p.size / 2).minOf { p[2 * it + 1] }
    val hMax = (0 until p.size / 2).maxOf { p[2 * it + 1] }
    val line = MaterialTheme.colorScheme.primary
    val grid = MaterialTheme.colorScheme.outlineVariant
    Text(String.format(Locale.US, "Layer height %.2f–%.2f mm over %.1f mm", hMin, hMax, zMax), style = MaterialTheme.typography.bodySmall)
    Canvas(Modifier.fillMaxWidth().height(90.dp)) {
        val span = (hMax - hMin).coerceAtLeast(0.01f)
        // Height runs left to right here (a phone card is wide, not tall); layer height goes up.
        fun at(z: Float, h: Float) = Offset(z / zMax * size.width, size.height - (h - hMin) / span * size.height * 0.9f - size.height * 0.05f)
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
        val path = Path()
        for (i in 0 until p.size / 2) {
            val o = at(p[2 * i], p[2 * i + 1])
            if (i == 0) path.moveTo(o.x, o.y) else path.lineTo(o.x, o.y)
        }
        drawPath(path, line, style = Stroke(width = 2.dp.toPx()))
    }
}
