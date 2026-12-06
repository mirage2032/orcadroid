package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/** The object's brim type, its own override first (Orca's object settings), else the process preset's. */
private fun brimType(obj: Int): String {
    val own = if ("brim_type" in Native.objectOptionKeys(obj, -1)) Native.objectOptionValues(obj, -1, arrayOf("brim_type"))[0] else ""
    return own.ifEmpty { Native.optionValues(2, arrayOf("brim_type"))[0].substringBefore('\u001e') }
}

/** Orca's brim ears tool: tap the object near the bed to add an ear, tap an ear to remove it, or auto-generate them. */
@Composable
fun BrimEarsPanel(scene: Scene) {
    val obj = scene.selected
    LaunchedEffect(Unit) { if (scene.brimRadius <= 0f) scene.brimRadius = Native.brimEarDefaultRadius() }
    // Orca's Auto-generate defaults (GLGizmoBrimEars): 125° max angle, 1 mm detection radius.
    var maxAngle by remember { mutableFloatStateOf(125f) }
    var detection by remember { mutableFloatStateOf(1f) }
    val painted = remember(obj, scene.revision) { brimType(obj).contains("paint", ignoreCase = true) }
    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Brim ears", style = MaterialTheme.typography.titleSmall)
            Text("Tap the object near the bed to add an ear; tap an ear to remove it. ${scene.brimEarCount} ear(s).",
                style = MaterialTheme.typography.bodySmall)
            NumField("Brim ear radius mm", scene.brimRadius, Modifier.fillMaxWidth()) { if (it > 0f) scene.brimRadius = it.coerceIn(0.1f, 100f) }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Max angle °", maxAngle, Modifier.weight(1f)) { maxAngle = it.coerceIn(0f, 180f) }
                NumField("Detection radius mm", detection, Modifier.weight(1f)) { detection = it.coerceIn(0f, 100f) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = {
                    scene.brimError = runCatching { Native.autoBrimEars(obj, scene.brimRadius, maxAngle, detection); scene.changed(); scene.refreshEars() }
                        .exceptionOrNull()?.message
                }) { Text("Auto-generate") }
                OutlinedButton(enabled = scene.brimEarCount > 0, onClick = { Native.clearBrimEars(obj); scene.changed(); scene.refreshEars() }) {
                    Text("Remove all")
                }
            }
            if (!painted) {
                // Orca's warning and its one-click fix.
                Text("Warning: The brim type is not set to \"painted\", the brim ears will not take effect!",
                    color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = {
                    scene.brimError = runCatching { Native.setObjectOption(obj, -1, "brim_type", "painted"); scene.changed() }.exceptionOrNull()?.message
                }) { Text("Set the brim type of this object to \"painted\"") }
            }
            scene.brimError?.let { Text(it, color = MaterialTheme.colorScheme.error) }
        }
    }
}
