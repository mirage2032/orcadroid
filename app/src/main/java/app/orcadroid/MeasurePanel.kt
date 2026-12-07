package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.layout
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import java.util.Locale
import kotlin.math.PI
import kotlin.math.roundToInt

private fun featureName(f: FloatArray?) = when (f?.get(0)?.toInt()) {
    1 -> "Point"; 2 -> "Edge"; 4 -> "Circle"; 8 -> "Plane"; else -> "—"
}

/**
 * Where a feature sits, for its label: a plane's face centroid (Plane floats hold normal and origin, then the face's
 * triangles after index 12), an edge's middle, a point or circle's centre.
 */
private fun featureCenter(f: FloatArray): FloatArray = when (f[0].toInt()) {
    8 -> if (f.size > 13) FloatArray(3) { k -> (13 + k until f.size step 3).map { f[it] }.average().toFloat() } else f.copyOfRange(4, 7)
    2 -> FloatArray(3) { (f[1 + it] + f[4 + it]) / 2 }
    else -> f.copyOfRange(1, 4)
}

private fun mm(v: Float) = String.format(Locale.US, "%.2f mm", v)

/** Orca's measure tool controls: what to tap and what is picked. The numbers are drawn on the model ([MeasureLabels]). */
@Composable
fun MeasurePanel(scene: Scene) {
    val f = scene.measureFeatures
    Column(Modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(when (f.size) {
            0 -> "Tap a face, or near a corner or edge (the touched face's corners get rings). Or hold, slide onto it and lift."
            1 -> "Now tap a second feature."
            else -> "Tap again to start a new measurement."
        }, style = MaterialTheme.typography.bodySmall)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("1: ${featureName(f.getOrNull(0))}   2: ${featureName(f.getOrNull(1))}", Modifier.weight(1f))
            if (f.isNotEmpty()) TextButton(onClick = { scene.clearMeasure() }) { Text("Restart") }
        }
    }
}

/** A small dark label on the 3D view at world point [at], re-projected as the camera moves. */
@Composable
fun ModelLabel(scene: Scene, at: FloatArray, lines: List<String>, dy: Float = 0f) {
    scene.frame
    val (x, y) = scene.renderer.project(at).let { it[0] to it[1] + dy }
    if (!x.isFinite() || !y.isFinite() || lines.isEmpty()) return
    Box(Modifier.fillMaxSize()) {
        Surface(Modifier.centerAt(x, y), shape = MaterialTheme.shapes.small, color = Color(0xE6202424), contentColor = Color.White,
            shadowElevation = 3.dp) {
            Column(Modifier.padding(horizontal = 10.dp, vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                Text(lines.first(), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                lines.drop(1).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
            }
        }
    }
}

/** Orca's cut gizmo shows where the plane is: its height (and tilt) at the plane's centre. */
@Composable
fun CutLabel(scene: Scene) {
    val c = scene.cutCenter ?: return
    val tilt = if (scene.cutRx != 0f || scene.cutRy != 0f)
        listOf(String.format(Locale.US, "tilt X %.1f°  Y %.1f°", scene.cutRx * 180 / PI, scene.cutRy * 180 / PI)) else emptyList()
    ModelLabel(scene, c, listOf(String.format(Locale.US, "Z %.2f mm", c[2])) + tilt, dy = 60f)
}

/** Places a child centred on screen point ([x], [y]) inside a full-size box. */
private fun Modifier.centerAt(x: Float, y: Float) = layout { m, c ->
    val p = m.measure(c.copy(minWidth = 0, minHeight = 0))
    layout(c.maxWidth, c.maxHeight) { p.place((x - p.width / 2).roundToInt(), (y - p.height / 2).roundToInt()) }
}

/**
 * The measurement drawn on the 3D view, next to what it measures, following the camera: the distance at the middle of
 * its line (with the XYZ split and angle under it), or a lone circle's diameter at its centre.
 */
@Composable
fun MeasureLabels(scene: Scene) {
    scene.frame // re-project when the camera moves
    val f = scene.measureFeatures
    val r = scene.measureResult
    val lines = mutableListOf<String>()
    var anchor: FloatArray? = null
    if (r != null) {
        if (r[2] != 0f) { lines += mm(r[3]); anchor = FloatArray(3) { (r[4 + it] + r[7 + it]) / 2 } }
        if (r[10] != 0f) lines += String.format(Locale.US, "X %.2f  Y %.2f  Z %.2f", r[11], r[12], r[13])
        if (r[0] != 0f) lines += String.format(Locale.US, "%.2f°", r[1] * 180 / PI)
        // An angle alone (two planes or edges that meet): between the two features.
        val between = { val a = featureCenter(f[0]); val b = featureCenter(f[1]); FloatArray(3) { (a[it] + b[it]) / 2 } }
        if (anchor == null && f.size == 2) anchor = between()
        if (lines.isEmpty() && f.size == 2) { lines += "Nothing to measure"; anchor = between() }
    } else f.singleOrNull()?.takeIf { it[0].toInt() == 4 }?.let { c ->
        lines += "⌀ " + mm(2 * c[7]); anchor = c.copyOfRange(1, 4) // a circle also tells its size, as in Orca
    }
    ModelLabel(scene, anchor ?: return, lines)
}
