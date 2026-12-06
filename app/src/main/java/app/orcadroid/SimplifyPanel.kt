package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.util.Locale

// Orca's detail levels (GLGizmoSimplify): label and maximal quadric error.
private val LEVELS = listOf("Extra high" to 1e-3f, "High" to 1e-2f, "Medium" to 0.1f, "Low" to 0.5f, "Extra low" to 1f)

/** Orca's Simplify panel: detail level or decimate ratio, a live preview on the object, Apply. */
@Composable
fun SimplifyPanel(scene: Scene) {
    val obj = scene.selected
    var useCount by remember(obj) { mutableStateOf(false) }
    var level by remember(obj) { mutableIntStateOf(2) } // Orca opens on "Medium"
    var ratio by remember(obj) { mutableFloatStateOf(50f) } // percent of triangles removed
    var counts by remember(obj) { mutableStateOf<Pair<Int, Int>?>(null) }
    var working by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    // Recompute the preview when the settings change (after a short pause, like Orca's worker thread restarts).
    LaunchedEffect(obj, useCount, level, ratio, scene.revision) {
        delay(250)
        working = true
        val result = withContext(Dispatchers.Default) {
            runCatching {
                val before = counts?.first ?: 0
                val wanted = if (useCount) Math.round(before * (100f - ratio) / 100f) else 0
                // The ratio needs the original count: the first run of a session asks by error to learn it.
                Native.simplify(obj, if (useCount && before > 0) -1f else LEVELS[level].second, wanted)
            }
        }
        working = false
        result.onSuccess { r ->
            if (r.size >= 2) {
                counts = r[0].toInt() to r[1].toInt()
                if (!useCount || (counts?.first ?: 0) > 0) scene.showSimplifyPreview(obj, r.copyOfRange(2, r.size))
            }
            error = null
        }.onFailure { error = it.message }
    }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Simplify", style = MaterialTheme.typography.titleSmall)
            counts?.let { (before, after) -> Text("Original: $before triangles. Simplified: $after triangles.") }
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(!useCount, { useCount = false })
                Text("Detail level: ${LEVELS[level].first}")
            }
            Slider(level.toFloat(), { level = it.toInt() }, enabled = !useCount, valueRange = 0f..4f, steps = 3)
            Row(verticalAlignment = Alignment.CenterVertically) {
                RadioButton(useCount, { useCount = true })
                Text("Decimate ratio: " + String.format(Locale.US, if (ratio > 10) "%.0f %%" else "%.1f %%", ratio))
            }
            Slider(ratio, { ratio = it }, enabled = useCount, valueRange = 0f..100f)
            if (working) Text("Simplifying…", style = MaterialTheme.typography.bodySmall)
            error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = !working && counts != null, onClick = {
                    error = runCatching { scene.applySimplify() }.exceptionOrNull()?.message
                }) { Text("Apply") }
                TextButton(onClick = { scene.showGizmo(GIZMO_MOVE) }) { Text("Cancel") }
            }
        }
    }
}
