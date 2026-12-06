package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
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

/** Orca's cut gizmo panel (GLGizmoCut3D, plane mode): plane height and tilt, what to do with each part. */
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
    var error by remember { mutableStateOf<String?>(null) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("Cut", style = MaterialTheme.typography.titleSmall)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Height mm", c[2], Modifier.weight(1f)) { scene.setCut(floatArrayOf(c[0], c[1], it), scene.cutRx, scene.cutRy) }
                NumField("Tilt X°", scene.cutRx * deg, Modifier.weight(1f)) { scene.setCut(c, it / deg, scene.cutRy) }
                NumField("Tilt Y°", scene.cutRy * deg, Modifier.weight(1f)) { scene.setCut(c, scene.cutRx, it / deg) }
            }
            @Composable
            fun part(name: String, keep: Boolean, onKeep: (Boolean) -> Unit, mode: Int, onMode: (Int) -> Unit) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(keep, onKeep, enabled = !toParts)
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(toParts, { toParts = it })
                Text("Cut to parts (one object, two parts)")
            }
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = toParts || keepUpper || keepLower, onClick = {
                    val flags = if (toParts) Native.CUT_KEEP_UPPER or Native.CUT_KEEP_LOWER or Native.CUT_TO_PARTS else
                        (if (keepUpper) Native.CUT_KEEP_UPPER else 0) or (if (keepLower) Native.CUT_KEEP_LOWER else 0) or
                            (if (upper == 1) Native.CUT_PLACE_UPPER else 0) or (if (upper == 2) Native.CUT_FLIP_UPPER else 0) or
                            (if (lower == 1) Native.CUT_PLACE_LOWER else 0) or (if (lower == 2) Native.CUT_FLIP_LOWER else 0)
                    error = runCatching { scene.cut(flags) }.exceptionOrNull()?.message
                }) { Text("Perform cut") }
                androidx.compose.material3.TextButton(onClick = { scene.resetCut() }) { Text("Reset plane") }
            }
        }
    }
}
