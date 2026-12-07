package app.orcadroid

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * The settings object [obj] (or its volume [vol]) overrides, edited in place, with Orca's "Add settings" dialog.
 * [onChanged] runs after every change (the G-code is stale).
 */
@Composable
fun ObjectSettings(context: Context, obj: Int, vol: Int, revision: Int, enabled: Boolean, onChanged: () -> Unit) {
    var local by remember { mutableIntStateOf(0) }
    var adding by remember { mutableStateOf(false) }
    val categories = remember { SettingsLayout.objectCategories(context, part = vol != -1) } // parts and height ranges take region settings
    val keys = remember(obj, vol, revision, local) { Native.objectOptionKeys(obj, vol).toList() }
    val values = remember(keys, revision, local) { Native.objectOptionValues(obj, vol, keys.toTypedArray()) }
    val changed = { local++; onChanged() }
    // Orca's label overrides from the menu table ("Top solid layers"), else the option's own label.
    val labels = remember(categories) { categories.values.flatten().filter { it.second.isNotEmpty() }.toMap() }

    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (keys.isEmpty()) "Uses the process settings" else when { vol <= -2 -> "Settings for this range"; vol >= 0 -> "Settings for this part"; else -> "Settings for this object" },
                Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
            TextButton(enabled = enabled, onClick = { adding = true }) { Text("Add settings") }
        }
        keys.forEachIndexed { i, key ->
            val def = SettingsLayout.def(key) ?: return@forEachIndexed
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    androidx.compose.runtime.key(key, values[i]) {
                        OptionRow(def, values[i], false, enabled, "", label = labels[key] ?: def.label, apply = { k, v ->
                            runCatching { Native.setObjectOption(obj, vol, k, v) }.exceptionOrNull()?.let { it.message ?: "Invalid value" }
                                .also { changed() }
                        }, revert = {})
                    }
                }
                // Orca's delete icon next to each object setting.
                TextButton(enabled = enabled, onClick = { Native.removeObjectOption(obj, vol, key); changed() }) { Text("✕") }
            }
        }
    }
    if (adding) AddSettingsDialog(categories, keys.toSet(), onDismiss = { adding = false }) { add, remove ->
        add.forEach { Native.setObjectOption(obj, vol, it, null) }
        remove.forEach { Native.removeObjectOption(obj, vol, it) }
        adding = false
        changed()
    }
}

/** Orca's settings picker for an object: a category per tab, a checkbox per setting; checked = overridden. */
@Composable
private fun AddSettingsDialog(categories: Map<String, List<Pair<String, String>>>, current: Set<String>, onDismiss: () -> Unit,
                              onApply: (add: List<String>, remove: List<String>) -> Unit) {
    var checked by remember { mutableStateOf(current) }
    var tab by remember { mutableIntStateOf(0) }
    val names = categories.keys.toList()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add settings") },
        text = {
            Column {
                PrimaryScrollableTabRow(selectedTabIndex = tab, edgePadding = 0.dp) {
                    names.forEachIndexed { i, n -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(n) }) }
                }
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    for ((key, label) in categories[names.getOrNull(tab)].orEmpty()) {
                        val def = SettingsLayout.def(key) ?: continue
                        val on = key in checked
                        Row(Modifier.fillMaxWidth().clickable { checked = if (on) checked - key else checked + key }.padding(vertical = 2.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(on, { checked = if (on) checked - key else checked + key })
                            Text(label.ifEmpty { def.label }, style = MaterialTheme.typography.bodyMedium)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onApply((checked - current).toList(), (current - checked).toList()) }) { Text("OK") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } },
    )
}
