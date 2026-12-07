package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * Orca's support, seam and fuzzy skin painting gizmos: the brush's action, size and shape, painting on overhangs only
 * (support), and "Erase all painting". A finger on the object paints; off it, or with two fingers, the view turns.
 */
@Composable
fun PaintPanel(scene: Scene) {
    // Redrawn after undo and other changes to the object.
    LaunchedEffect(scene.selected, scene.revision, scene.gizmo) { scene.showPaint() }
    DisposableEffect(Unit) { onDispose { scene.hidePaint() } }
    val actions = when (scene.gizmo) {
        GIZMO_SUPPORT, GIZMO_SEAM -> listOf("Enforce", "Block", "Erase")
        else -> listOf("Fuzzy skin", "Erase")
    }
    // Index in the list -> brush state: last entry erases (0), the others 1 and 2.
    val states = if (actions.size == 3) listOf(1, 2, 0) else listOf(1, 0)
    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        PillTabs(actions, states.indexOf(scene.paintState).coerceAtLeast(0), small = true, fill = true) { scene.paintState = states[it] }
        Text("Brush size: ${"%.1f".format(scene.paintRadius * 2)} mm", style = MaterialTheme.typography.labelLarge)
        // GLGizmoPainterBase: cursor radius 0.05 mm up to 8 mm (Orca's CursorRadiusMax), set by Alt+wheel there.
        Slider(scene.paintRadius, { scene.paintRadius = (it * 20).roundToInt() / 20f }, valueRange = 0.25f..8f)
        PillTabs(listOf("Circle", "Sphere"), if (scene.paintSphere) 1 else 0, small = true) { scene.paintSphere = it == 1 }
        if (scene.gizmo == GIZMO_SUPPORT) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(scene.paintOverhang > 0f, { scene.paintOverhang = if (it) 30f else 0f })
                Text("Only on overhangs" + if (scene.paintOverhang > 0f) " (≤ ${scene.paintOverhang.roundToInt()}°)" else "")
            }
            if (scene.paintOverhang > 0f) Slider(scene.paintOverhang, { scene.paintOverhang = it.roundToInt().toFloat() }, valueRange = 1f..90f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("Paint with one finger on the object; drag off it or use two fingers to turn the view.",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            SmallButton("Erase all", Modifier, true) { scene.paintClear() }
        }
        if (scene.gizmo == GIZMO_SUPPORT) Text("Painted supports print when support is on (or set to enforced only), as in Orca.",
            style = MaterialTheme.typography.bodySmall)
    }
}
