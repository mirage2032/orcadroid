package app.orcadroid

import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** One entry of Orca's filament list: its preset and "#RRGGBB" colour. */
data class Filament(val preset: String, val colour: String)

fun readFilaments(): List<Filament> = runCatching { Native.filaments() }.getOrDefault(emptyArray()).map {
    val (p, c) = (it.split('\t') + "").take(2); Filament(p, c)
}

/** "#RRGGBB" as a Compose colour (Orca's orange when it does not parse). */
fun hexColour(hex: String): Color =
    Regex("#?([0-9A-Fa-f]{6})").matchEntire(hex.trim())?.groupValues?.get(1)?.toLong(16)?.let { Color(0xFF000000 or it) } ?: Color(0xFFF2A33A)

/** The filament's colour swatch with its number, as Orca's filament combo shows it. */
@Composable
fun FilamentSwatch(index: Int, colour: String, size: Int = 28, onClick: (() -> Unit)? = null) {
    val c = hexColour(colour)
    val light = 0.299f * c.red + 0.587f * c.green + 0.114f * c.blue > 0.6f
    Box(Modifier.size(size.dp).background(c, RoundedCornerShape(6.dp)).border(1.dp, Color(0x55000000), RoundedCornerShape(6.dp))
        .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier), contentAlignment = Alignment.Center) {
        Text("${index + 1}", color = if (light) Color.Black else Color.White, style = MaterialTheme.typography.labelMedium)
    }
}

// Plater::get_next_color_for_filament's palette, offered as quick picks.
private val ORCA_PALETTE = listOf("#00C1AE", "#F4E2C1", "#ED1C24", "#00FF7F", "#F26722", "#FFEB31", "#7841CE", "#115877",
    "#ED1E79", "#2EBDEF", "#345B2F", "#800080", "#FA8173", "#800000", "#F7B763", "#A4C41E", "#000000", "#FFFFFF", "#808080")

/** Orca's filament colour picker, simplified: palette swatches and a hex field. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ColourDialog(initial: String, onDismiss: () -> Unit, onPick: (String) -> Unit) {
    var hex by remember { mutableStateOf(initial.ifBlank { "#F2A33A" }) }
    val valid = Regex("#[0-9A-Fa-f]{6}").matches(hex.trim())
    AlertDialog(onDismissRequest = onDismiss, title = { Text("Filament colour") },
        text = {
            // Scrolls: in landscape the palette alone can fill the dialog's height and squash the hex field to nothing.
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    for (p in ORCA_PALETTE) Box(Modifier.size(28.dp).background(hexColour(p), CircleShape)
                        .border(if (p.equals(hex.trim(), true)) 3.dp else 1.dp, if (p.equals(hex.trim(), true)) MaterialTheme.colorScheme.primary else Color(0x55000000), CircleShape)
                        .clickable { hex = p })
                }
                OutlinedTextField(hex, { hex = it }, label = { Text("Hex (#RRGGBB)") }, singleLine = true, isError = !valid)
            }
        },
        confirmButton = { TextButton(enabled = valid, onClick = { onPick(hex.trim().uppercase()); onDismiss() }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}
