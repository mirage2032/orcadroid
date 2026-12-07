package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.runtime.remember
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.border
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
        if (scene.gizmo == GIZMO_COLOR) ColorChoice(scene)
        else PillTabs(actions, states.indexOf(scene.paintState).coerceAtLeast(0), small = true, fill = true) { scene.paintState = states[it] }
        // Orca's tools: Circle, Sphere and (support, fuzzy skin) Fill; the seam gizmo has the brushes only.
        // Gap fill is the support gizmo's fourth tool (GLGizmoFdmSupports), not the fuzzy skin one's.
        val fills = scene.gizmo != GIZMO_SEAM
        val gaps = scene.gizmo == GIZMO_SUPPORT || scene.gizmo == GIZMO_COLOR // and GLGizmoMmuSegmentation's
        val tool = if (gaps && scene.paintGap) 3 else if (fills && scene.paintFill) 2 else if (scene.paintSphere) 1 else 0
        PillTabs(listOf("Circle", "Sphere") + (if (fills) listOf("Fill") else emptyList()) + (if (gaps) listOf("Gap fill") else emptyList()),
            tool, small = true) {
            scene.paintGap = it == 3
            scene.paintFill = it == 2
            if (it < 2) scene.paintSphere = it == 1
        }
        if (tool == 3) {
            Text("Gap area: ${"%.2f".format(scene.paintGapArea)} mm²", style = MaterialTheme.typography.labelLarge)
            // TriangleSelectorPatch: GapAreaMin 0 .. GapAreaMax 5; patches smaller than this merge into their neighbour.
            Slider(scene.paintGapArea, { scene.paintGapArea = (it * 20).roundToInt() / 20f }, valueRange = 0f..5f)
        } else if (tool == 2) {
            Text("Smart fill angle: ${scene.paintFillAngle.roundToInt()}°", style = MaterialTheme.typography.labelLarge)
            Slider(scene.paintFillAngle, { scene.paintFillAngle = it.roundToInt().toFloat() }, valueRange = 0f..90f)
        } else {
            Text("Brush size: ${"%.1f".format(scene.paintRadius * 2)} mm", style = MaterialTheme.typography.labelLarge)
            // GLGizmoPainterBase: cursor radius 0.05 mm up to 8 mm (Orca's CursorRadiusMax), set by Alt+wheel there.
            Slider(scene.paintRadius, { scene.paintRadius = (it * 20).roundToInt() / 20f }, valueRange = 0.25f..8f)
        }
        if (scene.gizmo == GIZMO_SUPPORT && tool != 3) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(scene.paintOverhang > 0f, { scene.paintOverhang = if (it) 30f else 0f })
                Text("Only on overhangs" + if (scene.paintOverhang > 0f) " (≤ ${scene.paintOverhang.roundToInt()}°)" else "")
            }
            if (scene.paintOverhang > 0f) Slider(scene.paintOverhang, { scene.paintOverhang = it.roundToInt().toFloat() }, valueRange = 1f..90f)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (tool == 3) SmallButton("Perform", Modifier, true) { scene.paintGapFill() }
            Text(if (tool == 3) "Painted or unpainted patches smaller than the gap area take the state around them." else if (tool == 2) "Tap a surface to fill it and the faces joined to it within the angle." else
                "Paint with one finger on the object; drag off it or use two fingers to turn the view.",
                Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
            SmallButton("Erase all", Modifier, true) { scene.paintClear() }
        }
        if (scene.gizmo == GIZMO_SUPPORT) Text("Painted supports print when support is on (or set to enforced only), as in Orca.",
            style = MaterialTheme.typography.bodySmall)
    }
}

/** GLGizmoMmuSegmentation's filament buttons: the brush paints with the chosen filament; Erase returns to the object's. */
@Composable
private fun ColorChoice(scene: Scene) {
    val filaments = remember(scene.revision) { readFilaments() }
    if (filaments.size < 2) {
        Text("Add a second filament (Printer > Filament > + Add) to paint colours.", style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.error)
    }
    if (scene.paintState > filaments.size) scene.paintState = 1
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        filaments.forEachIndexed { k, f ->
            Box(Modifier.border(if (scene.paintState == k + 1) 3.dp else 0.dp, MaterialTheme.colorScheme.primary, RoundedCornerShape(8.dp)).padding(3.dp)) {
                FilamentSwatch(k, f.colour, 34) { scene.paintState = k + 1 }
            }
        }
        PillTabs(listOf("Erase"), if (scene.paintState == 0) 0 else -1, small = true) { scene.paintState = 0 }
    }
}
