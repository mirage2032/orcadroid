package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Switch
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * Orca's calibration tests that take a start/end/step range (calib_dlg.cpp): CalibMode value, title, unit, the dialog's
 * defaults, and whether it has "Auto-scale for nozzle".
 */
enum class Calibration(val mode: Int, val title: String, val unit: String, val start: Double, val end: Double, val step: Double?, val resize: Boolean) {
    FLOW_RATE(5, "Flow rate", "", 0.0, 0.0, null, false), // type and pattern instead of a range
    PRESSURE_ADVANCE(3, "Pressure advance", "", 0.0, 0.1, 0.002, false), // tower (3), line (1) or pattern (2)
    TEMPERATURE(6, "Temperature tower", "°C", 230.0, 190.0, null, true), // fixed 5 °C steps
    MAX_VOLUMETRIC_SPEED(7, "Max volumetric speed", "mm³/s", 5.0, 20.0, 0.5, false),
    VFA(8, "VFA", "mm/s", 40.0, 200.0, 10.0, true),
    RETRACTION(9, "Retraction test", "mm", 0.0, 2.0, 0.1, false),
    // Their own dialogs (Input_Shaping_Freq_Test_Dlg, Input_Shaping_Damp_Test_Dlg, Cornering_Test_Dlg): see MotionFields.
    INPUT_SHAPING_FREQ(10, "Input shaping frequency", "", 0.0, 0.0, null, false),
    INPUT_SHAPING_DAMP(11, "Input shaping damping", "", 0.0, 0.4, null, false),
    CORNERING(12, "Cornering", "", 0.0, 0.0, null, false);

    val motion get() = mode >= 10
}

/** Temp_Calibration_Dlg's filament types and their start/end temperatures. */
private val tempPresets = listOf("PLA" to (230 to 190), "ABS/ASA" to (270 to 230), "PETG" to (250 to 230), "PCTG" to (280 to 240),
    "TPU" to (240 to 210), "PA-CF" to (320 to 280), "PET-CF" to (320 to 280))

/** Orca's calibration dialogs in one: pick the test, its range, then it replaces the plate with the test model. */
@Composable
fun CalibrationDialog(onDismiss: () -> Unit, onFlow: (type: Int, pattern: Int) -> Unit,
                      onMotion: (Calibration, model: Int, start: Double, end: Double, fx0: Double, fx1: Double, fy0: Double, fy1: Double, shaper: String?) -> Unit,
                      onStart: (Calibration, Int, Double, Double, Double, Boolean, DoubleArray?, DoubleArray?) -> Unit) {
    var test by remember { mutableStateOf(Calibration.FLOW_RATE) }
    var flowType by remember { mutableStateOf(2) } // FlowRateCalibrationDialog: YOLO (Recommended)
    var flowPattern by remember { mutableStateOf(0) }
    var paMethod by remember { mutableStateOf(0) } // PA_Calibration_Dlg's m_rbMethod: 0 tower, 1 line, 2 pattern
    val paLine = paMethod == 1
    var accels by remember { mutableStateOf("") }
    var speeds by remember { mutableStateOf("") }
    var bowden by remember { mutableStateOf(false) }
    var start by remember(test) { mutableStateOf(test.start.toString()) }
    var end by remember(test) { mutableStateOf(test.end.toString()) }
    var step by remember(test) { mutableStateOf((test.step ?: 5.0).toString()) }
    var resize by remember(test) { mutableStateOf(true) }
    // The motion tests' fields, with their dialogs' defaults; cornering's depend on jerk vs junction deviation.
    val info = remember { runCatching { Native.motionCalibInfo().toList() }.getOrDefault(listOf("jerk", "")) }
    val jd = info[0] == "jd"
    val rrf = info[1] == "rrf"
    val shapers = info.drop(2)
    var model by remember(test) { mutableStateOf(0) }
    var shaper by remember { mutableStateOf(0) }
    var fx0 by remember(test) { mutableStateOf(if (test == Calibration.INPUT_SHAPING_DAMP) "30" else "15") }
    var fx1 by remember(test) { mutableStateOf("110") }
    var fy0 by remember(test) { mutableStateOf(if (test == Calibration.INPUT_SHAPING_DAMP) "30" else "15") }
    var fy1 by remember(test) { mutableStateOf("110") }
    var mStart by remember(test) { mutableStateOf(when (test) { Calibration.INPUT_SHAPING_FREQ -> "0.15"; Calibration.CORNERING -> if (jd) "0.0" else "1.0"; else -> "0.0" }) }
    var mEnd by remember(test) { mutableStateOf(when (test) { Calibration.CORNERING -> if (jd) "0.25" else "15.0"; else -> "0.4" }) }
    // PA_Calibration_Dlg::reset_params: the method and extruder type set end and step; print numbers for the line method.
    fun resetPa() {
        start = "0.0"
        end = if (bowden) "1.0" else if (paMethod == 2) "0.08" else "0.1"
        step = if (paMethod == 2) (if (bowden) "0.05" else "0.005") else if (bowden) "0.02" else "0.002"
        resize = paLine
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        // Wider than the platform's dialog, so the values beside their labels are not cut short.
        modifier = Modifier.fillMaxWidth(0.94f).widthIn(max = 560.dp),
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        // The title is the test picker (Orca's Calibration menu), under a small "Calibration" label.
        title = {
            var open by remember { mutableStateOf(false) }
            Column {
                Text("Calibration", style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Box {
                    Row(Modifier.clickable { open = true }, verticalAlignment = Alignment.CenterVertically) {
                        Text(test.title)
                        Text(" ▾", color = MaterialTheme.colorScheme.primary)
                    }
                    DropdownMenu(open, onDismissRequest = { open = false }) {
                        Calibration.entries.forEach { t -> DropdownMenuItem(text = { Text(t.title) }, onClick = { open = false; test = t }) }
                    }
                }
            }
        },
        text = {
            // Laid out like the settings lists: a label on the left, its value on the right, one test at a time.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                if (test == Calibration.FLOW_RATE) {
                    Choice("Type", listOf("Pass 1 (Coarse)", "Pass 2 (Fine)", "YOLO (Recommended)", "YOLO (Perfectionist)"), flowType) { flowType = it }
                    Choice("Top surface pattern", listOf("Archimedean Chords", "Monotonic"), flowPattern) { flowPattern = it }
                }
                if (test == Calibration.PRESSURE_ADVANCE) {
                    Choice("Method", listOf("PA Tower", "PA Line", "PA Pattern"), paMethod) { paMethod = it; resetPa() }
                    Choice("Extruder type", listOf("DDE", "Bowden"), if (bowden) 1 else 0) { bowden = it == 1; resetPa() }
                }
                if (test == Calibration.TEMPERATURE) {
                    val preset = tempPresets.indexOfFirst { (_, r) -> start == r.first.toDouble().toString() && end == r.second.toDouble().toString() }
                    Choice("Filament type", tempPresets.map { it.first }, preset) { i ->
                        start = tempPresets[i].second.first.toDouble().toString(); end = tempPresets[i].second.second.toDouble().toString()
                    }
                }
                if (test.motion) {
                    Choice("Test model", listOf("Ringing Tower", "Fast Tower") + if (test == Calibration.CORNERING) listOf("SCV-V2") else emptyList(), model) { model = it }
                    if (test != Calibration.CORNERING && shapers.isNotEmpty())
                        Choice("Input shaper type", shapers, shaper.coerceIn(0, shapers.size - 1)) { shaper = it }
                    when (test) {
                        Calibration.INPUT_SHAPING_FREQ -> {
                            Num(if (rrf) "Frequency start" else "X start", fx0, "Hz") { fx0 = it }
                            Num(if (rrf) "Frequency end" else "X end", fx1, "Hz") { fx1 = it }
                            if (!rrf) {
                                Num("Y start", fy0, "Hz") { fy0 = it }
                                Num("Y end", fy1, "Hz") { fy1 = it }
                            }
                            Num("Damp", mStart) { mStart = it }
                            Note("Recommended: Set Damp to 0.\nThis will use the printer's default or saved value.")
                        }
                        Calibration.INPUT_SHAPING_DAMP -> {
                            Num(if (rrf) "Frequency" else "Freq X", fx0, "Hz") { fx0 = it }
                            if (!rrf) Num("Freq Y", fy0, "Hz") { fy0 = it }
                            Num("Damping start", mStart) { mStart = it }
                            Num("Damping end", mEnd) { mEnd = it }
                        }
                        else -> {
                            val unit = if (jd) "mm" else "mm/s"
                            Num(if (jd) "Junction deviation start" else "Jerk start", mStart, unit) { mStart = it }
                            Num(if (jd) "Junction deviation end" else "Jerk end", mEnd, unit) { mEnd = it }
                            Note("Note: Lower values = sharper corners but slower speeds." + if (jd)
                                "\nMarlin 2 Junction Deviation detected:\nTo test Classic Jerk, set 'Maximum Junction Deviation' in Motion ability to 0." else "")
                        }
                    }
                }
                if (test != Calibration.FLOW_RATE && !test.motion) {
                    Num("Start", start, test.unit) { start = it }
                    Num("End", end, test.unit) { end = it }
                    if (test.step != null) Num("Step", step, test.unit) { step = it }
                }
                if (test == Calibration.PRESSURE_ADVANCE && paMethod == 2) {
                    // m_tiBMAccels / m_tiBMSpeeds: optional lists; one test per pair (batch mode).
                    Num("Accelerations", accels, "mm/s²", "optional", numeric = false) { accels = it }
                    Num("Speeds", speeds, "mm/s", "optional", numeric = false) { speeds = it }
                    Note("Optional lists, e.g. 1000,3000: one test per pair.")
                }
                if (test.resize || (test == Calibration.PRESSURE_ADVANCE && paLine))
                    Toggle(if (test.resize) "Auto-scale for nozzle" else "Print numbers", resize) { resize = it }
                Note("This starts a new project with the test model and changes the selected presets for it, as Orca does.")
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val s = start.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                val e = end.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                val st = step.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                fun num(t: String) = t.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                when {
                    test.motion -> onMotion(test, model, num(mStart), num(mEnd), num(fx0), num(fx1), num(fy0), num(fy1),
                        shapers.getOrNull(shaper))
                }
                when (test) {
                    Calibration.INPUT_SHAPING_FREQ, Calibration.INPUT_SHAPING_DAMP, Calibration.CORNERING -> {}
                    Calibration.FLOW_RATE -> onFlow(flowType, flowPattern)
                    // ParseStringValues: whole numbers above 0, split on commas or spaces.
                    Calibration.PRESSURE_ADVANCE -> onStart(test, listOf(3, 1, 2)[paMethod], s, e, st, paLine && resize,
                        if (paMethod == 2) parseValues(accels) else null, if (paMethod == 2) parseValues(speeds) else null)
                    else -> onStart(test, test.mode, s, e, st, test.resize && resize, null, null)
                }
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A settings-list row: the label on the left, its control on the right. */
@Composable
private fun LabelRow(label: String, control: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
        Spacer(Modifier.width(8.dp))
        control()
    }
}

/** A choice as a drop-down, like the settings' option menus; [selected] -1 shows "Custom". */
@Composable
private fun Choice(label: String, options: List<String>, selected: Int, onSelect: (Int) -> Unit) = LabelRow(label) {
    var open by remember { mutableStateOf(false) }
    Box(Modifier.width(CONTROL)) { // starts where the number fields' values start
        TextButton(onClick = { open = true }) {
            Text(options.getOrNull(selected) ?: "Custom", Modifier.weight(1f, fill = false), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(" ▾")
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            options.forEachIndexed { i, o -> DropdownMenuItem(text = { Text(o) }, onClick = { open = false; onSelect(i) }) }
        }
    }
}

@Composable
private fun Num(label: String, value: String, unit: String = "", placeholder: String = "", numeric: Boolean = true, onChange: (String) -> Unit) =
    LabelRow(label) {
        OutlinedTextField(value, onChange, Modifier.width(CONTROL), singleLine = true, textStyle = MaterialTheme.typography.bodyMedium,
            suffix = if (unit.isNotEmpty()) ({ Text(unit, maxLines = 1) }) else null,
            placeholder = if (placeholder.isNotEmpty()) ({ Text(placeholder) }) else null,
            keyboardOptions = KeyboardOptions(keyboardType = if (numeric) KeyboardType.Decimal else KeyboardType.Text))
    }

@Composable
private fun Toggle(label: String, on: Boolean, onChange: (Boolean) -> Unit) = LabelRow(label) { Switch(on, onChange) }

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall)

private val CONTROL = 190.dp

private fun parseValues(text: String): DoubleArray =
    text.split(',', ' ').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.map { it.toDouble() }.toDoubleArray()
