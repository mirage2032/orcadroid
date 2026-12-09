package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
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
        title = { Text("Calibration") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Calibration.entries.forEach { t -> FilterChip(selected = test == t, onClick = { test = t }, label = { Text(t.title) }) }
                }
                if (test == Calibration.FLOW_RATE) {
                    Chips(listOf("Pass 1 (Coarse)", "Pass 2 (Fine)", "YOLO (Recommended)", "YOLO (Perfectionist)"), flowType) { flowType = it }
                    Text("Top surface pattern", style = MaterialTheme.typography.labelLarge)
                    Chips(listOf("Archimedean Chords", "Monotonic"), flowPattern) { flowPattern = it }
                }
                if (test == Calibration.PRESSURE_ADVANCE) {
                    Chips(listOf("PA Tower", "PA Line", "PA Pattern"), paMethod) { paMethod = it; resetPa() }
                    Chips(listOf("DDE", "Bowden"), if (bowden) 1 else 0) { bowden = it == 1; resetPa() }
                }
                // Wrapped like the tests above: scrolling sideways hid the later materials (PCTG, TPU, PA-CF…).
                @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
                if (test == Calibration.TEMPERATURE) androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tempPresets.forEach { (name, range) ->
                        FilterChip(selected = start == range.first.toDouble().toString() && end == range.second.toDouble().toString(),
                            onClick = { start = range.first.toDouble().toString(); end = range.second.toDouble().toString() }, label = { Text(name) })
                    }
                }
                if (test.motion) {
                    Text("Test model", style = MaterialTheme.typography.labelLarge)
                    Chips(listOf("Ringing Tower", "Fast Tower") + if (test == Calibration.CORNERING) listOf("SCV-V2") else emptyList(), model) { model = it }
                    if (test != Calibration.CORNERING && shapers.isNotEmpty()) {
                        Text("Input shaper type", style = MaterialTheme.typography.labelLarge)
                        Chips(shapers, shaper.coerceIn(0, shapers.size - 1)) { shaper = it }
                    }
                    when (test) {
                        Calibration.INPUT_SHAPING_FREQ -> {
                            Text(if (rrf) "Frequency (Start / End), Hz" else "X Start / End, Hz", style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumText("Start", fx0, Modifier.weight(1f)) { fx0 = it }; NumText("End", fx1, Modifier.weight(1f)) { fx1 = it }
                            }
                            if (!rrf) {
                                Text("Y Start / End, Hz", style = MaterialTheme.typography.labelMedium)
                                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    NumText("Start", fy0, Modifier.weight(1f)) { fy0 = it }; NumText("End", fy1, Modifier.weight(1f)) { fy1 = it }
                                }
                            }
                            NumText("Damp", mStart, Modifier.fillMaxWidth()) { mStart = it }
                            Text("Recommended: Set Damp to 0.\nThis will use the printer's default or saved value.", style = MaterialTheme.typography.bodySmall)
                        }
                        Calibration.INPUT_SHAPING_DAMP -> {
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumText(if (rrf) "Frequency, Hz" else "Freq X, Hz", fx0, Modifier.weight(1f)) { fx0 = it }
                                if (!rrf) NumText("Freq Y, Hz", fy0, Modifier.weight(1f)) { fy0 = it }
                            }
                            Text("Damping factor (Start / End)", style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumText("Start", mStart, Modifier.weight(1f)) { mStart = it }; NumText("End", mEnd, Modifier.weight(1f)) { mEnd = it }
                            }
                        }
                        else -> {
                            Text(if (jd) "Junction deviation, mm" else "Jerk, mm/s", style = MaterialTheme.typography.labelMedium)
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                NumText("Start", mStart, Modifier.weight(1f)) { mStart = it }; NumText("End", mEnd, Modifier.weight(1f)) { mEnd = it }
                            }
                            Text("Note: Lower values = sharper corners but slower speeds." + if (jd)
                                "\nMarlin 2 Junction Deviation detected:\nTo test Classic Jerk, set 'Maximum Junction Deviation' in Motion ability to 0." else "",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (test.unit.isNotEmpty()) Text("Values in ${test.unit}", style = MaterialTheme.typography.labelMedium)
                if (test != Calibration.FLOW_RATE && !test.motion) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumText("Start", start, Modifier.weight(1f)) { start = it }
                    NumText("End", end, Modifier.weight(1f)) { end = it }
                    if (test.step != null) NumText("Step", step, Modifier.weight(1f)) { step = it }
                }
                if (test == Calibration.PRESSURE_ADVANCE && paMethod == 2) {
                    // m_tiBMAccels / m_tiBMSpeeds: optional lists; one test per pair (batch mode).
                    OutlinedTextField(accels, { accels = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Accelerations, mm/s²") }, placeholder = { Text("optional, e.g. 1000,3000") })
                    OutlinedTextField(speeds, { speeds = it }, Modifier.fillMaxWidth(), singleLine = true,
                        label = { Text("Speeds, mm/s") }, placeholder = { Text("optional, e.g. 50,100") })
                }
                if (test.resize || (test == Calibration.PRESSURE_ADVANCE && paLine)) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(resize, { resize = it })
                    Text(if (test.resize) "Auto-scale for nozzle" else "Print numbers")
                }
                Text("This starts a new project with the test model and changes the selected presets for it, as Orca does.",
                    style = MaterialTheme.typography.bodySmall)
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

@Composable
private fun Chips(labels: List<String>, selected: Int, onSelect: (Int) -> Unit) {
    @OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)
    androidx.compose.foundation.layout.FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        labels.forEachIndexed { i, l -> FilterChip(selected = selected == i, onClick = { onSelect(i) }, label = { Text(l) }) }
    }
}

@Composable
private fun NumText(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(value, onChange, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
}

private fun parseValues(text: String): DoubleArray =
    text.split(',', ' ').mapNotNull { it.trim().toIntOrNull() }.filter { it > 0 }.map { it.toDouble() }.toDoubleArray()
