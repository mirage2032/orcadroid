package app.orcadroid

import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

/**
 * The preferences of Orca's Preferences dialog that apply on Android, under Orca's app_config keys and with its
 * defaults (AppConfig::set_defaults). shortcut: units, dark mode and the camera/mouse options are not offered.
 */
class AppPreferences(private val prefs: SharedPreferences) {
    /** "default_page": 0 Home, 1 Prepare. */
    var defaultPage: Int
        get() = prefs.getInt("default_page", 0)
        set(v) = prefs.edit().putInt("default_page", v).apply()
    var backup: Boolean
        get() = prefs.getBoolean("backup_switch", true)
        set(v) = prefs.edit().putBoolean("backup_switch", v).apply()
    /** "backup_interval", in seconds. */
    var backupInterval: Int
        get() = prefs.getInt("backup_interval", 10)
        set(v) = prefs.edit().putInt("backup_interval", v).apply()
    var maxRecent: Int
        get() = prefs.getInt("max_recent_count", 18)
        set(v) = prefs.edit().putInt("max_recent_count", v).apply()
    var autoArrange: Boolean
        get() = prefs.getBoolean("auto_arrange", true)
        set(v) = prefs.edit().putBoolean("auto_arrange", v).apply()
    var keepPainting: Boolean
        get() = prefs.getBoolean("keep_painting", false)
        set(v) { prefs.edit().putBoolean("keep_painting", v).apply(); Native.setKeepPainting(v) }
    /** "drc_bits": 0 lossless, else 8 to 30. */
    var drcBits: Int
        get() = prefs.getInt("drc_bits", 0)
        set(v) = prefs.edit().putInt("drc_bits", v).apply()
    /** "save_project_choise": "", "yes" or "no", Orca's remembered answer to the unsaved project question. */
    var saveProjectChoice: String
        get() = prefs.getString("save_project_choise", "").orEmpty()
        set(v) = prefs.edit().putString("save_project_choise", v).apply()
}

/** Orca's Preferences dialog, with its labels and tooltips. */
@Composable
fun PreferencesDialog(p: AppPreferences, onDismiss: () -> Unit) {
    var page by remember { mutableIntStateOf(p.defaultPage) }
    var backup by remember { mutableStateOf(p.backup) }
    var interval by remember { mutableStateOf(p.backupInterval.toString()) }
    var recent by remember { mutableStateOf(p.maxRecent.toString()) }
    var arrange by remember { mutableStateOf(p.autoArrange) }
    var painting by remember { mutableStateOf(p.keepPainting) }
    var bits by remember { mutableStateOf(p.drcBits.toString()) }
    var choice by remember { mutableStateOf(p.saveProjectChoice) }
    val intervalOk = interval.toIntOrNull()?.let { it > 0 } == true
    val recentOk = recent.toIntOrNull()?.let { it in 0..1000 } == true
    val bitsOk = bits.toIntOrNull()?.let { it == 0 || it in 8..30 } == true
    androidx.compose.material3.AlertDialog(onDismissRequest = onDismiss, title = { Text("Preferences") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("Default page", style = MaterialTheme.typography.titleSmall)
                Row {
                    listOf("Home", "Prepare").forEachIndexed { i, label ->
                        androidx.compose.material3.FilterChip(page == i, { page = i }, { Text(label) }, Modifier.padding(end = 8.dp))
                    }
                }
                Note("Set the page opened on startup.")
                Check("Auto backup", backup) { backup = it }
                Note("Backup your project periodically to help with restoring from an occasional crash.")
                if (backup) Number("The period of backup in seconds.", interval, intervalOk) { interval = it }
                Number("Maximum recent files", recent, recentOk) { recent = it }
                Check("Auto arrange plate after cloning", arrange) { arrange = it }
                Check("Keep painted feature after mesh change", painting) { painting = it }
                Note("Attempt to keep painted features (color/seam/support/fuzzy etc.) after changing the object mesh. " +
                    "Highly experimental! Slow and may create artifact.")
                Number("Quality level for Draco export (bits)", bits, bitsOk) { bits = it }
                Note("0 = lossless compression. Valid lossy values range from 8 to 30. Lower values produce smaller files but lose more geometric detail.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Unsaved projects")
                        Note("Clear my choice on the unsaved projects.")
                    }
                    TextButton(enabled = choice.isNotEmpty(), onClick = { choice = "" }) { Text("Clear") }
                }
            }
        },
        confirmButton = {
            TextButton(enabled = intervalOk && recentOk && bitsOk, onClick = {
                p.defaultPage = page; p.backup = backup; p.backupInterval = interval.toInt(); p.maxRecent = recent.toInt()
                p.autoArrange = arrange; p.keepPainting = painting; p.drcBits = bits.toInt(); p.saveProjectChoice = choice
                onDismiss()
            }) { Text("OK") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } })
}

@Composable
private fun Note(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

@Composable
private fun Check(label: String, checked: Boolean, onChange: (Boolean) -> Unit) =
    Row(Modifier.fillMaxWidth().clickable { onChange(!checked) }, verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onChange)
        Text(label)
    }

@Composable
private fun Number(label: String, value: String, ok: Boolean, onChange: (String) -> Unit) =
    OutlinedTextField(value, onChange, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true, isError = !ok,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number))
