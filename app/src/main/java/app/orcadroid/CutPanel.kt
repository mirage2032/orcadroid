package app.orcadroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material3.Card
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlin.math.PI

/** Orca's cut gizmo panel (GLGizmoCut3D): plane or tongue and groove, connectors, what to do with each part. */
@Composable
fun CutPanel(scene: Scene) {
    val deg = (180 / PI).toFloat()
    val c = scene.cutCenter ?: return
    // Orca's defaults: keep both, the upper part is placed on its cut face.
    var keepUpper by rememberSaveable { mutableStateOf(true) }
    var keepLower by rememberSaveable { mutableStateOf(true) }
    var upper by rememberSaveable { mutableIntStateOf(1) } // 0 as is, 1 place on cut, 2 flip
    var lower by rememberSaveable { mutableIntStateOf(0) }
    var toParts by rememberSaveable { mutableStateOf(false) }
    // Groove: depth, width, flap angle°, groove angle°, count, gap; Orca's initial values.
    val gDepth = remember(scene.selected) { scene.defaultGrooveDepth() }
    var groove by remember(scene.selected) { mutableStateOf(floatArrayOf(gDepth, 4 * gDepth, 60f, 0f, 1f, 10f)) }
    val hasConnectors = scene.cutConnectors.isNotEmpty()
    var error by remember { mutableStateOf<String?>(null) }
    // Live preview on the model: dropped halves turn grey ("to parts" keeps both).
    androidx.compose.runtime.LaunchedEffect(keepUpper, keepLower, toParts) { scene.setCutKeep(toParts || keepUpper, toParts || keepLower) }
    // Dovetail: the real tongue and groove on the model (Orca's cut of a copy), once the plane and fields settle.
    val mode = scene.cutMode
    androidx.compose.runtime.LaunchedEffect(mode, groove[3]) { scene.setCutMode(mode, groove[3]) }
    androidx.compose.runtime.LaunchedEffect(mode, groove.toList(), c.toList(), scene.cutRx, scene.cutRy, scene.cutRz, scene.selected) {
        if (mode != 1) { scene.setCutShape(null); return@LaunchedEffect }
        kotlinx.coroutines.delay(250)
        val obj = scene.selected
        val data = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            runCatching { Native.groovePreview(obj, c[0], c[1], c[2], scene.cutRx, scene.cutRy, scene.cutRz, groove) }.getOrNull()
        }
        scene.setCutShape(data)
    }
    androidx.compose.runtime.DisposableEffect(Unit) { onDispose { scene.setCutShape(null) } }
    Column(Modifier.fillMaxWidth()) { // inside the floating tool card, which has the frame and title
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (scene.editingConnectors) { ConnectorsEditor(scene); return@Column }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Planar", "Dovetail").forEachIndexed { i, label ->
                    // Orca: the mode is fixed while connectors exist.
                    FilterChip(selected = mode == i, enabled = !hasConnectors, onClick = { scene.setCutMode(i, groove[3]) }, label = { Text(label) })
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Height mm", c[2], Modifier.weight(1f)) { scene.setCut(floatArrayOf(c[0], c[1], it), scene.cutRx, scene.cutRy) }
                NumField("Tilt X°", scene.cutRx * deg, Modifier.weight(1f)) { scene.setCut(c, it / deg, scene.cutRy) }
                NumField("Tilt Y°", scene.cutRy * deg, Modifier.weight(1f)) { scene.setCut(c, scene.cutRx, it / deg) }
            }
            if (mode == 0) {
                // Orca allows connectors only when both halves are kept as objects.
                OutlinedButton(enabled = keepUpper && keepLower && !toParts, onClick = { scene.editingConnectors = true }) {
                    Text(if (hasConnectors) "Edit connectors (${scene.cutConnectors.size})" else "Add connectors")
                }
            } else {
                fun set(i: Int, v: Float) { groove = groove.copyOf().also { it[i] = v } }
                // The groove runs along the plane's X: turning the plane about its normal aims it (the blue sphere does too).
                NumField("Turn Z°", scene.cutRz * deg, Modifier.fillMaxWidth()) { scene.setCut(c, scene.cutRx, scene.cutRy, it / deg) }
                Text("Groove", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Depth mm", groove[0], Modifier.weight(1f)) { if (it > 0f) set(0, it) }
                    NumField("Width mm", groove[1], Modifier.weight(1f)) { if (it > 0f) set(1, it) }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Flap angle °", groove[2], Modifier.weight(1f)) { set(2, it.coerceIn(30f, 120f)) }
                    NumField("Groove angle °", groove[3], Modifier.weight(1f)) { set(3, it.coerceIn(0f, 15f)) }
                }
                Text("Multiple", style = MaterialTheme.typography.labelLarge)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Count", groove[4], Modifier.weight(1f)) { set(4, it.toInt().coerceIn(1, 100).toFloat()) }
                    NumField("Gap mm", groove[5], Modifier.weight(1f)) { if (it >= 0f) set(5, it) }
                }
            }
            @Composable
            fun part(name: String, keep: Boolean, onKeep: (Boolean) -> Unit, mode: Int, onMode: (Int) -> Unit) {
                Row(Modifier.clickable(enabled = !toParts && !hasConnectors) { onKeep(!keep) }, verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, onKeep, enabled = !toParts && !hasConnectors)
                    Text(name, Modifier.weight(1f))
                }
                if (keep && !toParts) Row(Modifier.padding(start = 40.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf("As is", "Place on cut", "Flip").forEachIndexed { i, label ->
                        FilterChip(selected = mode == i, onClick = { onMode(i) }, label = { Text(label) })
                    }
                }
            }
            part("Keep upper part", keepUpper, { keepUpper = it }, upper, { upper = it })
            part("Keep lower part", keepLower, { keepLower = it }, lower, { lower = it })
            Row(Modifier.clickable(enabled = !hasConnectors) { toParts = !toParts }, verticalAlignment = Alignment.CenterVertically) {
                Checkbox(toParts, { toParts = it }, enabled = !hasConnectors)
                Text("Cut to parts (one object, two parts)")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = toParts || keepUpper || keepLower, onClick = {
                    val flags = if (toParts) Native.CUT_KEEP_UPPER or Native.CUT_KEEP_LOWER or Native.CUT_TO_PARTS else
                        (if (keepUpper) Native.CUT_KEEP_UPPER else 0) or (if (keepLower) Native.CUT_KEEP_LOWER else 0) or
                            (if (upper == 1) Native.CUT_PLACE_UPPER else 0) or (if (upper == 2) Native.CUT_FLIP_UPPER else 0) or
                            (if (lower == 1) Native.CUT_PLACE_LOWER else 0) or (if (lower == 2) Native.CUT_FLIP_LOWER else 0)
                    error = runCatching { scene.cut(flags, if (mode == 1) groove else FloatArray(0)) }.exceptionOrNull()?.message
                }) { Text("Perform cut") }
                androidx.compose.material3.TextButton(onClick = { scene.resetCut() }) { Text("Reset plane") }
            }
        }
    }
}

/** Orca's connectors editing: tap the cut face to add, tap a connector to remove; settings apply to all of them. */
@Composable
private fun ConnectorsEditor(scene: Scene) {
    val k = scene.connector
    Text("Tap the cut face to add a connector, tap a connector to remove it. ${scene.cutConnectors.size} connector(s).",
        style = MaterialTheme.typography.bodySmall)
    @Composable
    fun choice(label: String, names: List<String>, value: Int, enabled: Boolean = true, on: (Int) -> Unit) {
        Text(label, style = MaterialTheme.typography.labelLarge)
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            names.forEachIndexed { i, n -> FilterChip(selected = value == i, enabled = enabled, onClick = { on(i) }, label = { Text(n) }) }
        }
    }
    choice("Type", listOf("Plug", "Dowel", "Snap"), k.type) { scene.updateConnector(k.copy(type = it)) }
    // Orca: a snap has its own shape, so style and shape do not apply.
    choice("Style", listOf("Prism", "Frustum"), k.style, k.type != 2) { scene.updateConnector(k.copy(style = it)) }
    choice("Shape", listOf("Triangle", "Square", "Hexagon", "Circle"), k.shape, k.type != 2) { scene.updateConnector(k.copy(shape = it)) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumField("Size mm", k.size, Modifier.weight(1f)) { if (it > 0f) scene.updateConnector(k.copy(size = it)) }
        NumField("Depth mm", k.depth, Modifier.weight(1f)) { if (it > 0f) scene.updateConnector(k.copy(depth = it)) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumField("Size tolerance mm", k.sizeTolerance, Modifier.weight(1f)) { if (it >= 0f) scene.updateConnector(k.copy(sizeTolerance = it)) }
        NumField("Depth tolerance mm", k.depthTolerance, Modifier.weight(1f)) { if (it >= 0f) scene.updateConnector(k.copy(depthTolerance = it)) }
    }
    NumField("Rotation °", k.angle, Modifier.fillMaxWidth()) { scene.updateConnector(k.copy(angle = it)) }
    scene.cutError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = { scene.editingConnectors = false }) { Text("Confirm connectors") }
        androidx.compose.material3.TextButton(enabled = scene.cutConnectors.isNotEmpty(), onClick = { scene.cutConnectors.clear(); scene.updateConnector(k) }) {
            Text("Remove all")
        }
    }
}
