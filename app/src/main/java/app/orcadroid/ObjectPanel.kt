package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.layout.size
import java.util.Locale
import kotlin.math.PI

/** Exact values and actions for the selected object (Orca's gizmo fields + right-click menu). */
@Composable
fun ObjectPanel(scene: Scene, pose: Pose, modifier: Modifier = Modifier) {
    val deg = (180 / PI).toFloat()
    Column(modifier.fillMaxWidth()) { // inside the floating tool card, which has the frame and title
        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("X mm", pose.x, Modifier.weight(1f)) { scene.applyPose(pose.copy(x = it)) }
                NumField("Y mm", pose.y, Modifier.weight(1f)) { scene.applyPose(pose.copy(y = it)) }
                // Below 0 sinks the object into the bed (Orca's sinking); above 0 it drops back onto the bed.
                NumField("Z mm", pose.z, Modifier.weight(1f)) { scene.applyPose(pose.copy(z = it), allowSink = true) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumField("Rot Z°", pose.rz * deg, Modifier.weight(1f)) { scene.applyPose(pose.copy(rz = it / deg)) }
                NumField("Scale %", pose.scale * 100, Modifier.weight(1f)) {
                    if (it > 0f) scene.applyPose(pose.scaledBy(it / 100 / pose.scale))
                }
                // Orca's right-click "Scale to fit": fills the build volume, centred on the plate.
                SmallButton("Scale to fit", Modifier.weight(1f).align(androidx.compose.ui.Alignment.CenterVertically)) { scene.scaleToFit() }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                val quarter = (PI / 2).toFloat()
                SmallButton("X+90°", Modifier.weight(1f)) { scene.applyPose(pose.copy(rx = pose.rx + quarter)) }
                SmallButton("Y+90°", Modifier.weight(1f)) { scene.applyPose(pose.copy(ry = pose.ry + quarter)) }
                SmallButton("Copy", Modifier.weight(1f)) { scene.duplicateSelected() }
                SmallButton("Delete", Modifier.weight(1f)) { scene.deleteSelected() }
            }
            // Orca's right-click Mirror menu, with its icons; Split and instances are on the tool rail, as on Orca's toolbar.
            var note by remember { mutableStateOf<String?>(null) }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                for ((axis, name) in listOf("X", "Y", "Z").withIndex())
                    IconButtonText("menu_mirror_${name.lowercase()}", "Mirror $name", Modifier.weight(1f)) { note = null; scene.mirrorSelected(axis) }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                SmallButton("Center", Modifier.weight(1f)) { scene.centerSelected() }
                SmallButton("From inch", Modifier.weight(1f)) { scene.convertSelected(fromMeter = false) }
                SmallButton("From meter", Modifier.weight(1f)) { scene.convertSelected(fromMeter = true) }
            }
            note?.let { Text(it, style = androidx.compose.material3.MaterialTheme.typography.bodySmall) }
        }
    }
}

/** An outlined button with one of Orca's icons before its label. */
@Composable
private fun IconButtonText(icon: String, label: String, modifier: Modifier, onClick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val ink = androidx.compose.material3.MaterialTheme.colorScheme.onSurface
    val vector = remember(icon, ink) { SvgIcons.get(context, icon, ink) }
    OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = PaddingValues(horizontal = 4.dp)) {
        androidx.compose.material3.Icon(vector, null, Modifier.padding(end = 4.dp).size(18.dp), tint = androidx.compose.ui.graphics.Color.Unspecified)
        Text(label, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

@Composable
private fun SmallButton(label: String, modifier: Modifier, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = modifier, contentPadding = PaddingValues(horizontal = 4.dp)) {
        Text(label, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

/** Number field that commits on the keyboard's Done action; shows the live value otherwise. */
@Composable
fun NumField(label: String, value: Float, modifier: Modifier, onCommit: (Float) -> Unit) {
    val shown = String.format(Locale.US, "%.1f", value)
    var text by remember(shown) { mutableStateOf(shown) }
    val focus = androidx.compose.ui.platform.LocalFocusManager.current
    OutlinedTextField(
        value = text,
        onValueChange = { text = it },
        label = { Text(label) },
        singleLine = true,
        modifier = modifier,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
        keyboardActions = KeyboardActions(onDone = { text.replace(',', '.').toFloatOrNull()?.let(onCommit); focus.clearFocus() }),
    )
}
