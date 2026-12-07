package app.orcadroid

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
 * Orca's UnsavedChangesDialog: the selected preset has edits the switch would drop. Save them as a preset, transfer them
 * to the new one (not for printers, nor across filament types), or discard them.
 */
@Composable
fun UnsavedChangesDialog(u: PendingSwitch, current: String, onDismiss: () -> Unit, onSave: () -> Unit, onTransfer: () -> Unit,
                         onDiscard: () -> Unit) {
    val what = if (u.type == Native.PRINTER) "The current printer, process and filament presets have"
        else "Preset \"$current\" has"
    androidx.compose.material3.AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Unsaved changes") },
        text = {
            Text("$what ${u.changes} unsaved change(s). Switching to ${if (u.type == Native.PRINTER) u.name else "\"${u.name}\""} would lose them." +
                if (u.canTransfer) "\n\nTransfer keeps the changed values on the new preset." else "")
        },
        confirmButton = {
            Column(horizontalAlignment = androidx.compose.ui.Alignment.End) {
                TextButton(onClick = onSave) { Text("Save…") }
                if (u.canTransfer) TextButton(onClick = onTransfer) { Text("Transfer") }
                TextButton(onClick = onDiscard) { Text("Discard") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}
