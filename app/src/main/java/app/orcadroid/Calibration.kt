package app.orcadroid

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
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
    TEMPERATURE(6, "Temperature tower", "°C", 230.0, 190.0, null, true), // fixed 5 °C steps
    MAX_VOLUMETRIC_SPEED(7, "Max volumetric speed", "mm³/s", 5.0, 20.0, 0.5, false),
    VFA(8, "VFA", "mm/s", 40.0, 200.0, 10.0, true),
    RETRACTION(9, "Retraction test", "mm", 0.0, 2.0, 0.1, false),
}

/** Temp_Calibration_Dlg's filament types and their start/end temperatures. */
private val tempPresets = listOf("PLA" to (230 to 190), "ABS/ASA" to (270 to 230), "PETG" to (250 to 230), "PCTG" to (280 to 240),
    "TPU" to (240 to 210), "PA-CF" to (320 to 280), "PET-CF" to (320 to 280))

/** Orca's calibration dialogs in one: pick the test, its range, then it replaces the plate with the test model. */
@Composable
fun CalibrationDialog(onDismiss: () -> Unit, onStart: (Calibration, Double, Double, Double, Boolean) -> Unit) {
    var test by remember { mutableStateOf(Calibration.TEMPERATURE) }
    var start by remember(test) { mutableStateOf(test.start.toString()) }
    var end by remember(test) { mutableStateOf(test.end.toString()) }
    var step by remember(test) { mutableStateOf((test.step ?: 5.0).toString()) }
    var resize by remember(test) { mutableStateOf(true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Calibration") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Calibration.entries.forEach { t -> FilterChip(selected = test == t, onClick = { test = t }, label = { Text(t.title) }) }
                }
                if (test == Calibration.TEMPERATURE) Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    tempPresets.forEach { (name, range) ->
                        FilterChip(selected = start == range.first.toDouble().toString() && end == range.second.toDouble().toString(),
                            onClick = { start = range.first.toDouble().toString(); end = range.second.toDouble().toString() }, label = { Text(name) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumText("Start ${test.unit}", start, Modifier.weight(1f)) { start = it }
                    NumText("End ${test.unit}", end, Modifier.weight(1f)) { end = it }
                    if (test.step != null) NumText("Step ${test.unit}", step, Modifier.weight(1f)) { step = it }
                }
                if (test.resize) Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(resize, { resize = it })
                    Text("Auto-scale for nozzle")
                }
                Text("This replaces the plate with the test model and changes the selected presets for it, as Orca does.",
                    style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val s = start.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                val e = end.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                val st = step.replace(',', '.').toDoubleOrNull() ?: Double.NaN
                onStart(test, s, e, st, test.resize && resize)
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun NumText(label: String, value: String, modifier: Modifier, onChange: (String) -> Unit) {
    androidx.compose.material3.OutlinedTextField(value, onChange, modifier, label = { Text(label) }, singleLine = true,
        keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal))
}
