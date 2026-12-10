package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Confirms what goes where: starting a print moves a real machine. */
@Composable
fun SendDialog(fileName: String, target: String, onDismiss: () -> Unit, onUpload: (print: Boolean) -> Unit, onConnection: () -> Unit,
               allPlates: Int? = null, onUploadAll: () -> Unit = {}) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Send to Klipper") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("$fileName → $target")
                // Klipper runs one file at a time, so all plates are uploaded for printing one after another.
                if (allPlates != null) TextButton(onClick = { onDismiss(); onUploadAll() }) { Text("Upload all $allPlates sliced plates") }
            }
        },
        confirmButton = { TextButton(onClick = { onDismiss(); onUpload(true) }) { Text("Upload and print") } },
        dismissButton = {
            Row {
                TextButton(onClick = { onDismiss(); onConnection() }) { Text("Connection") }
                TextButton(onClick = { onDismiss(); onUpload(false) }) { Text("Upload only") }
            }
        },
    )
}

/** Moonraker address and optional API key, with a reachability test. */
@Composable
fun ConnectionDialog(initialUrl: String, initialKey: String, onDismiss: () -> Unit, onSave: (url: String, key: String) -> Unit) {
    var url by remember { mutableStateOf(initialUrl) }
    var key by remember { mutableStateOf(initialKey) }
    var result by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Klipper (Moonraker)") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(url, { url = it }, label = { Text("Address, e.g. 192.168.1.50:7125") }, singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri))
                // shortcut: key kept in app-private prefs (sandboxed, not encrypted); move to Keystore with physical printers (phase G).
                OutlinedTextField(key, { key = it }, label = { Text("API key (optional)") }, singleLine = true)
                TextButton(onClick = {
                    result = "Testing…"
                    scope.launch {
                        result = withContext(Dispatchers.IO) {
                            runCatching { "Klipper ${Moonraker(url, key).info()}" }.getOrElse { "Failed: ${it.message}" }
                        }
                    }
                }) { Text("Test") }
                if (result.isNotEmpty()) Text(result)
            }
        },
        confirmButton = {
            TextButton(enabled = url.isNotBlank(), onClick = { onDismiss(); onSave(url.trim(), key.trim()) }) { Text("Save") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** Orca's "Save preset" dialog: a name for the user's own copy; [onSave] returns an error to show, or null when saved. */
@Composable
fun SavePresetDialog(initialName: String, onDismiss: () -> Unit, title: String = "Save preset", confirm: String = "Save",
                     onSave: (String) -> String?) {
    // Starts with the whole name selected, so typing replaces it (as Orca's name dialogs).
    var field by remember { mutableStateOf(TextFieldValue(initialName, TextRange(0, initialName.length))) }
    val name = field.text
    var error by remember { mutableStateOf<String?>(null) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(field, { field = it; error = null }, Modifier.focusRequester(focus), label = { Text("Name") }, singleLine = true)
                error?.let { Text(it, color = androidx.compose.material3.MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            TextButton(enabled = name.isNotBlank(), onClick = { error = onSave(name.trim()); if (error == null) onDismiss() }) { Text(confirm) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}

/** A preset switch waiting on the unsaved-changes question. */
class PendingSwitch(val type: Int, val name: String, val changes: Int, val canTransfer: Boolean, val select: (transfer: Boolean) -> Unit)

/**
 * Orca's UnsavedChangesDialog: the edits the switch would drop, listed with their saved and edited values. Save them as a
 * preset, transfer the ticked ones to the new preset, or discard them. A printer switch lists the printer, process and
 * filament edits; only the process and filament ones transfer (Tab::select_preset's no_transfer for printers).
 * [onTransfer] gets the ticked keys by preset type.
 */
@Composable
fun UnsavedChangesDialog(u: PendingSwitch, current: String, onDismiss: () -> Unit, onSave: () -> Unit,
                         onTransfer: (Map<Int, List<String>>) -> Unit, onDiscard: () -> Unit) {
    val printerSwitch = u.type == Native.PRINTER
    val changes = remember(u) {
        (if (printerSwitch) listOf(Native.PRINTER, Native.PROCESS, Native.FILAMENT) else listOf(u.type))
            .associateWith { t -> Native.dirtyOptions(t).map { it.split('\u001e') }.filter { it.size == 4 } }
            .filterValues { it.isNotEmpty() }
    }
    fun transfers(t: Int) = u.canTransfer && (!printerSwitch || t != Native.PRINTER)
    val ticked = remember(u) { androidx.compose.runtime.mutableStateMapOf<String, Boolean>() }
    fun isTicked(t: Int, key: String) = ticked["$t:$key"] ?: true
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unsaved changes") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("Switching to ${if (printerSwitch) u.name else "\"${u.name}\""} would lose these changes." +
                    if (changes.keys.any(::transfers)) " Transfer keeps the ticked values on the new preset." else "")
                for ((t, list) in changes) {
                    Text((if (printerSwitch) listOf("Printer", "Filament", "Process")[t] + " settings" else "\"$current\"") +
                        if (printerSwitch && t == Native.PRINTER && u.canTransfer) " (printer changes do not transfer)" else "",
                        style = androidx.compose.material3.MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(top = 8.dp))
                    for ((key, label, saved, edited) in list) Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                        if (transfers(t)) androidx.compose.material3.Checkbox(isTicked(t, key), onCheckedChange = { ticked["$t:$key"] = it })
                        Column(Modifier.weight(1f)) {
                            Text(label.ifEmpty { key }, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                            Text("$saved → $edited", maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                style = androidx.compose.material3.MaterialTheme.typography.bodySmall)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                TextButton(onClick = onSave) { Text("Save…") }
                if (changes.keys.any(::transfers)) TextButton(onClick = {
                    onTransfer(changes.filterKeys(::transfers).mapValues { (t, list) -> list.map { it[0] }.filter { isTicked(t, it) } })
                }) { Text("Transfer") }
                TextButton(onClick = onDiscard) { Text("Discard") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
