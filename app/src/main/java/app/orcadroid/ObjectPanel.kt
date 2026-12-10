package app.orcadroid

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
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

/**
 * The active transform tool's exact values (Orca's Move/Rotate/Scale gizmo panels). What acts on the object itself
 * (copy, delete, mirror…) is in the object list, as Orca's sidebar and right-click menu: [ObjectActions].
 */
@Composable
fun TransformPanel(scene: Scene, pose: Pose, gizmo: Int, modifier: Modifier = Modifier) {
    val deg = (180 / PI).toFloat()
    Row(modifier.fillMaxWidth().padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when (gizmo) {
            GIZMO_ROTATE -> {
                val quarter = (PI / 2).toFloat()
                NumField("Rot Z°", pose.rz * deg, Modifier.weight(1f)) { scene.applyPose(pose.copy(rz = it / deg)) }
                SmallButton("X+90°", Modifier.weight(1f).align(androidx.compose.ui.Alignment.CenterVertically)) { scene.applyPose(pose.copy(rx = pose.rx + quarter)) }
                SmallButton("Y+90°", Modifier.weight(1f).align(androidx.compose.ui.Alignment.CenterVertically)) { scene.applyPose(pose.copy(ry = pose.ry + quarter)) }
            }
            GIZMO_SCALE -> Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("Scale %", pose.scale * 100, Modifier.weight(1f)) {
                        if (it > 0f) scene.applyPose(pose.scaledBy(it / 100 / pose.scale))
                    }
                    // Orca's right-click "Scale to fit": fills the build volume, centred on the plate.
                    SmallButton("Scale to fit", Modifier.weight(1f).align(androidx.compose.ui.Alignment.CenterVertically)) { scene.scaleToFit() }
                }
                // Orca's per-axis scale fields, along the object's own axes.
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumField("X %", pose.sx * 100, Modifier.weight(1f)) { if (it > 0f) scene.applyPose(pose.copy(sx = it / 100)) }
                    NumField("Y %", pose.sy * 100, Modifier.weight(1f)) { if (it > 0f) scene.applyPose(pose.copy(sy = it / 100)) }
                    NumField("Z %", pose.sz * 100, Modifier.weight(1f)) { if (it > 0f) scene.applyPose(pose.copy(sz = it / 100)) }
                }
            }
            else -> {
                NumField("X mm", pose.x, Modifier.weight(1f)) { scene.applyPose(pose.copy(x = it)) }
                NumField("Y mm", pose.y, Modifier.weight(1f)) { scene.applyPose(pose.copy(y = it)) }
                // Below 0 sinks the object into the bed (Orca's sinking); above 0 it drops back onto the bed.
                NumField("Z mm", pose.z, Modifier.weight(1f)) { scene.applyPose(pose.copy(z = it), allowSink = true) }
            }
        }
    }
}

/**
 * Orca's right-click object menu: copy, delete, mirror (with its icons), center, unit conversion, clone, number of
 * instances, drop to bed (shown sunk only, as Orca), export as STL.
 */
@Composable
fun ObjectActions(scene: Scene, enabled: Boolean, onArrange: () -> Unit, onFillBed: (asInstances: Boolean) -> Unit, onExport: (drc: Boolean) -> Unit) {
    var dialog by remember { mutableStateOf("") }
    val activityPrefs = (androidx.compose.ui.platform.LocalContext.current as? MainActivity)?.appPrefs
    val pose = scene.pose
    Column(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("Clone…", Modifier.weight(1f), enabled) { dialog = "clone" }
            SmallButton("Instances…", Modifier.weight(1f), enabled) { dialog = "instances" }
            // Orca's object menu: Export as one STL / Export as one DRC.
            Box(Modifier.weight(1f)) {
                var menu by remember { mutableStateOf(false) }
                SmallButton("Export…", Modifier.fillMaxWidth(), enabled) { menu = true }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Export as STL…") }, onClick = { menu = false; onExport(false) })
                    DropdownMenuItem(text = { Text("Export as DRC…") }, onClick = { menu = false; onExport(true) })
                }
            }
        }
        // Orca's "Fill bed with copies" (new objects) and "Fill bed with instances".
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("Fill bed: copies", Modifier.weight(1f), enabled) { onFillBed(false) }
            SmallButton("Fill bed: instances", Modifier.weight(1f), enabled) { onFillBed(true) }
        }
        // Orca's "Set as Individual Objects", for an object with several instances.
        val instances = remember(scene.selected, scene.revision) { readObjectList().getOrNull(scene.selected)?.instances ?: 1 }
        if (instances > 1) SmallButton("Set as Individual Objects", Modifier.fillMaxWidth(), enabled) {
            Native.instancesToObjects(scene.selected); scene.reload(select = scene.selected)
        }
        // Orca's Replace with 3D file, for an object of one part (a part of a bigger object: from the object list).
        val parts = remember(scene.selected, scene.revision) { readObjectList().getOrNull(scene.selected)?.volumes?.size ?: 0 }
        val activity = androidx.compose.ui.platform.LocalContext.current as? MainActivity
        if (parts == 1 && activity != null) SmallButton("Replace with 3D file…", Modifier.fillMaxWidth(), enabled) { activity.replaceFile(scene.selected, 0) }
        if (pose != null && pose.z < -0.001f) SmallButton("Drop to bed", Modifier.fillMaxWidth(), enabled) { scene.applyPose(pose.copy(z = 0f)) }
        // Orca's Printable check item: unticked, the object stays on the plate but is not sliced.
        val printable = remember(scene.selected, scene.revision) { readObjectList().getOrNull(scene.selected)?.printable ?: true }
        Row(Modifier.fillMaxWidth().clickable(enabled = enabled) { scene.setPrintable(!printable) },
            verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
            androidx.compose.material3.Checkbox(printable, { scene.setPrintable(it) }, enabled = enabled)
            Text("Printable")
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("Copy", Modifier.weight(1f), enabled) { scene.duplicateSelected() }
            SmallButton("Delete", Modifier.weight(1f), enabled) { scene.deleteSelected() }
            SmallButton("Center", Modifier.weight(1f), enabled) { scene.centerSelected() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((axis, name) in listOf("X", "Y", "Z").withIndex())
                IconButtonText("menu_mirror_${name.lowercase()}", "Mirror $name", Modifier.weight(1f), enabled) { scene.mirrorSelected(axis) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("From inch", Modifier.weight(1f), enabled) { scene.convertSelected(fromMeter = false) }
            SmallButton("From meter", Modifier.weight(1f), enabled) { scene.convertSelected(fromMeter = true) }
        }
    }
    when (dialog) {
        // Orca's CloneDialog: number of copies, then optionally arrange the plate.
        "clone" -> CountDialog("Clone", "Number of copies:", 1, "Auto arrange plate after cloning", { dialog = "" },
            checkedAtStart = remember { activityPrefs?.autoArrange ?: true }) { n, arrange ->
            dialog = ""; scene.cloneSelected(n); if (arrange) onArrange()
        }
        // Plater::set_number_of_copies: "Copies of the selected object", 1 to 1000.
        "instances" -> CountDialog("Copies of the selected object", "Number of copies:", readObjectList().getOrNull(scene.selected)?.instances ?: 1, null,
            { dialog = "" }) { n, _ -> dialog = ""; scene.setInstances(n) }
    }
}

/** A whole number from 1 to 1000, with an optional checkbox ([check] is its label). */
@Composable
internal fun CountDialog(title: String, label: String, initial: Int, check: String?, onDismiss: () -> Unit, checkedAtStart: Boolean = false,
                        onOk: (Int, Boolean) -> Unit) {
    // Selected, so typing replaces it.
    var text by remember { mutableStateOf(androidx.compose.ui.text.input.TextFieldValue(initial.toString(),
        androidx.compose.ui.text.TextRange(0, initial.toString().length))) }
    var checked by remember { mutableStateOf(checkedAtStart) }
    val n = text.text.trim().toIntOrNull()?.takeIf { it in 1..1000 }
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss, title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(text, { text = it }, label = { Text(label) }, singleLine = true, isError = n == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number, imeAction = ImeAction.Done))
                if (check != null) Row(Modifier.fillMaxWidth().clickable { checked = !checked },
                    verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                    androidx.compose.material3.Checkbox(checked, { checked = it })
                    Text(check)
                }
            }
        },
        confirmButton = { androidx.compose.material3.TextButton(enabled = n != null, onClick = { onOk(n!!, checked) }) { Text("OK") } },
        dismissButton = { androidx.compose.material3.TextButton(onClick = onDismiss) { Text("Cancel") } })
}

/** An outlined button with one of Orca's icons before its label. */
@Composable
private fun IconButtonText(icon: String, label: String, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val ink = androidx.compose.material3.MaterialTheme.colorScheme.onSurface
    val vector = remember(icon, ink) { SvgIcons.get(context, icon, ink) }
    TonalButton(modifier, enabled, onClick) {
        androidx.compose.material3.Icon(vector, null, Modifier.padding(end = 4.dp).size(18.dp), tint = androidx.compose.ui.graphics.Color.Unspecified)
        Text(label, maxLines = 1, overflow = TextOverflow.Clip)
    }
}

@Composable
internal fun SmallButton(label: String, modifier: Modifier, enabled: Boolean = true, onClick: () -> Unit) {
    TonalButton(modifier, enabled, onClick) {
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

/** Orca's right-click menu on a multi-selection: what acts on all the selected objects at once. */
@Composable
fun GroupActions(scene: Scene, enabled: Boolean, onStatus: (String) -> Unit) {
    val n = scene.group.size
    Column(Modifier.fillMaxWidth().padding(4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("$n objects selected · hold an object to add or remove it", style = MaterialTheme.typography.bodySmall)
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("Assemble", Modifier.weight(1f), enabled) { scene.assembleGroup()?.let(onStatus) }
            SmallButton("Arrange selection", Modifier.weight(1f), enabled) { onStatus(scene.arrangeGroup()) }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SmallButton("Orient", Modifier.weight(1f), enabled) { scene.orientGroup() }
            SmallButton("Clone", Modifier.weight(1f), enabled) { scene.cloneGroup() }
            SmallButton("Delete", Modifier.weight(1f), enabled) { scene.deleteGroup() }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("X", "Y", "Z").forEachIndexed { axis, name ->
                SmallButton("Mirror $name", Modifier.weight(1f), enabled) { scene.mirrorGroup(axis) }
            }
        }
    }
}

/** Orca's Move / Rotate / Scale panels on a multi-selection: values of the group as one, about its centre. */
@Composable
fun GroupTransformPanel(scene: Scene, gizmo: Int) {
    val c = remember(scene.revision, scene.group) { scene.renderer.gizmoCenter() } ?: return
    val deg = (180 / PI).toFloat()
    val apply = { world: FloatArray -> scene.applyGroup(scene.groupMatrices(), world) }
    // Rotation and scale are relative to now, so their fields read 0 / 100 again after each change.
    androidx.compose.runtime.key(scene.revision) {
        Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            when (gizmo) {
                GIZMO_ROTATE -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("Turn X°", "Turn Y°", "Turn Z°").forEachIndexed { axis, label ->
                        NumField(label, 0f, Modifier.weight(1f)) { a -> apply(GroupXf.rotate(c, axis, a / deg)) }
                    }
                }
                GIZMO_SCALE -> {
                    NumField("Scale %", 100f, Modifier.fillMaxWidth()) { pct -> if (pct > 0f) (pct / 100).let { apply(GroupXf.scale(c, it, it, it)) } }
                    // Orca's per-axis scale: along the world axes for a group (rotated members skew, as there).
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf("X %", "Y %", "Z %").forEachIndexed { axis, label ->
                            NumField(label, 100f, Modifier.weight(1f)) { pct ->
                                if (pct > 0f) { val k = FloatArray(3) { if (it == axis) pct / 100 else 1f }; apply(GroupXf.scale(c, k[0], k[1], k[2])) }
                            }
                        }
                    }
                }
                else -> Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    // The group's centre, as Orca's World coordinates for a multi-selection.
                    NumField("X mm", c[0], Modifier.weight(1f)) { v -> apply(GroupXf.move(v - c[0], 0f, 0f)) }
                    NumField("Y mm", c[1], Modifier.weight(1f)) { v -> apply(GroupXf.move(0f, v - c[1], 0f)) }
                }
            }
        }
    }
}
