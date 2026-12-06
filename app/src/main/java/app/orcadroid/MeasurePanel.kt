package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.PI

private fun featureName(f: FloatArray?) = when (f?.get(0)?.toInt()) {
    1 -> "Point"; 2 -> "Edge"; 4 -> "Circle"; 8 -> "Plane"; else -> "—"
}

/** Orca's measure tool panel: the two selected features and what lies between them. */
@Composable
fun MeasurePanel(scene: Scene) {
    val f = scene.measureFeatures
    val r = scene.measureResult
    fun mm(v: Float) = String.format(Locale.US, "%.3f mm", v)
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Measure", style = MaterialTheme.typography.titleSmall)
            Text("Tap a point, edge, circle or plane on the object, then a second one.", style = MaterialTheme.typography.bodySmall)
            Text("Feature 1: ${featureName(f.getOrNull(0))}")
            Text("Feature 2: ${featureName(f.getOrNull(1))}")
            // A single circle also tells its size, as in Orca.
            f.singleOrNull()?.takeIf { it[0].toInt() == 4 }?.let { Text("Diameter: ${mm(2 * it[7])}") }
            if (r != null) {
                if (r[0] != 0f) Text("Angle: " + String.format(Locale.US, "%.2f°", r[1] * 180 / PI))
                if (r[2] != 0f) Text("Distance: ${mm(r[3])}")
                if (r[10] != 0f) Text("Distance XYZ: " + String.format(Locale.US, "%.3f, %.3f, %.3f mm", r[11], r[12], r[13]))
                if (r[0] == 0f && r[2] == 0f && r[10] == 0f) Text("Nothing to measure between these two.")
            }
            if (f.isNotEmpty()) TextButton(onClick = { scene.clearMeasure() }) { Text("Restart selection") }
        }
    }
}
