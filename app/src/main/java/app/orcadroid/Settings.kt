package app.orcadroid

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Card
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.PrimaryScrollableTabRow
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Switch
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
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.json.JSONObject

/** Orca's settings layout (tools/extract_tabs.py output): tab -> pages -> groups -> lines of option keys. */
data class SettingsLine(val label: String, val keys: List<String>)
data class SettingsGroup(val title: String, val lines: List<SettingsLine>, val icon: String = "")
data class SettingsPage(val title: String, val groups: List<SettingsGroup>, val icon: String = "")

/** Definition of one setting, from libslic3r's print_config_def. */
class OptionDef(f: List<String>) {
    val key = f[0]
    val type = f[1].toInt()
    val label = f[2]
    val sidetext = f[3]
    val tooltip = f[4]
    val mode = f[5].toInt()
    val min = f[6].toDouble()
    val max = f[7].toDouble()
    val enumValues = f[8].split('\u001f').filter { it.isNotEmpty() }
    val enumLabels = f[9].split('\u001f').filter { it.isNotEmpty() }
    val guiType = f[10].toInt()
    val multiline = f[11] == "1"

    companion object {
        // ConfigOptionType (scalar part) and ConfigOptionDef::GUIType values from libslic3r/Config.hpp
        const val FLOAT = 1; const val INT = 2; const val STRING = 3; const val PERCENT = 4; const val FLOAT_OR_PERCENT = 5
        const val BOOL = 8; const val ENUM = 9
        const val GUI_I_ENUM_OPEN = 1; const val GUI_F_ENUM_OPEN = 2; const val GUI_COLOR = 3; const val GUI_SELECT_OPEN = 4
        const val GUI_PLUGIN_PICKER = 8; const val GUI_PLUGIN_CONFIG = 9; const val GUI_PRINTER_AGENT = 10
    }
}

/** Orca's modes; Develop-only settings stay hidden, as in Orca without developer mode. */
val MODES = listOf("Simple", "Advanced", "Expert")

object SettingsLayout {
    private var tabs: Map<Int, List<SettingsPage>>? = null
    private val defs = HashMap<String, OptionDef?>()
    /** Orca's "Add settings" menu: for "object" or "part", category -> (key, label override or ""). */
    private var objectSettings: Map<String, Map<String, List<Pair<String, String>>>> = emptyMap()

    fun objectCategories(context: Context, part: Boolean): Map<String, List<Pair<String, String>>> {
        if (tabs == null) tabs = load(context)
        return objectSettings[if (part) "part" else "object"].orEmpty()
    }

    fun pages(context: Context, type: Int): List<SettingsPage> {
        val all = tabs ?: load(context).also { tabs = it }
        return all[type].orEmpty()
    }

    private fun load(context: Context): Map<Int, List<SettingsPage>> {
        val json = JSONObject(context.assets.open("tabs.json").bufferedReader().use { it.readText() })
        val byName = mapOf("printer" to Native.PRINTER, "filament" to Native.FILAMENT, "print" to Native.PROCESS)
        val result = byName.mapValues { (name, _) ->
            val pages = json.getJSONArray(name)
            List(pages.length()) { pi ->
                val p = pages.getJSONObject(pi)
                val groups = p.getJSONArray("groups")
                SettingsPage(p.getString("title"), List(groups.length()) { gi ->
                    val g = groups.getJSONObject(gi)
                    val lines = g.getJSONArray("lines")
                    SettingsGroup(g.getString("title"), List(lines.length()) { li ->
                        val l = lines.getJSONObject(li)
                        val keys = l.getJSONArray("keys")
                        SettingsLine(l.getString("label"), List(keys.length()) { keys.getString(it) })
                    }, g.optString("icon"))
                }, p.optString("icon"))
            }
        }.entries.associate { (name, pages) -> byName.getValue(name) to pages }
        val os = json.getJSONObject("object_settings")
        objectSettings = os.keys().asSequence().associateWith { kind ->
            val cats = os.getJSONObject(kind)
            // Orca keeps the categories in a std::map: alphabetical.
            cats.keys().asSequence().sorted().associateWith { c ->
                val a = cats.getJSONArray(c)
                List(a.length()) { a.getJSONArray(it).let { e -> e.getString(0) to e.getString(1) } }
            }
        }
        // Look up every definition once; keys libslic3r does not know (GUI-only ones) are dropped.
        val keys = (result.values.flatten().flatMap { p -> p.groups.flatMap { g -> g.lines.flatMap { it.keys } } } +
            objectSettings.values.flatMap { it.values.flatten().map { e -> e.first } }).distinct()
        Native.optionDefs(keys.toTypedArray()).forEachIndexed { i, d ->
            defs[keys[i]] = d.takeIf { it.isNotEmpty() }?.let { OptionDef(it.split('\u001e')) }
                ?.takeIf { it.guiType !in listOf(OptionDef.GUI_PLUGIN_PICKER, OptionDef.GUI_PLUGIN_CONFIG, OptionDef.GUI_PRINTER_AGENT) }
        }
        return result
    }

    /** Looked up on its own when the tabs are not loaded yet: the plate dialog's choices were empty until Settings opened. */
    fun def(key: String) = if (key in defs) defs[key]
        else Native.optionDefs(arrayOf(key)).firstOrNull()?.takeIf { it.isNotEmpty() }?.let { OptionDef(it.split('\u001e')) }.also { defs[key] = it }
}

/**
 * One preset type's settings as Orca's tab shows them: page tabs, then groups of option lines.
 * [revision] reloads values (preset switched); [onChanged] runs after every applied change.
 */
@Composable
fun SettingsPanel(context: Context, type: Int, mode: Int, revision: Int, onChanged: () -> Unit) {
    val allPages = remember { SettingsLayout.pages(context, type) }
    // Hide what the mode hides; drop lines, groups and pages left empty.
    val pages = remember(mode) {
        allPages.map { p ->
            p.copy(groups = p.groups.map { g ->
                g.copy(lines = g.lines.map { l -> l.copy(keys = l.keys.filter { k -> SettingsLayout.def(k)?.let { it.mode <= mode } == true }) }
                    .filter { it.keys.isNotEmpty() })
            }.filter { it.lines.isNotEmpty() })
        }.filter { it.groups.isNotEmpty() }
    }
    var pageIndex by remember { mutableIntStateOf(0) }
    // Orca's settings search (OptionsSearcher, within the mode's options): while there is a query, every page's matching
    // options, under "page › group", replace the page tabs. Matched on the option's label, its line's label or its key.
    var query by remember { mutableStateOf("") }
    val q = query.trim()
    val page = if (q.isEmpty()) pages.getOrNull(pageIndex.coerceAtMost(pages.lastIndex)) ?: return
    else SettingsPage("Search", pages.flatMap { p ->
        p.groups.mapNotNull { g ->
            val lines = g.lines.mapNotNull { l ->
                l.copy(keys = l.keys.filter { k ->
                    l.label.contains(q, true) || SettingsLayout.def(k)?.label?.contains(q, true) == true || k.contains(q.replace(' ', '_'), true)
                }).takeIf { it.keys.isNotEmpty() }
            }
            if (lines.isEmpty()) null else g.copy(title = "${p.title} › ${g.title}", lines = lines)
        }
    })
    var localRevision by remember { mutableIntStateOf(0) }
    val keys = page.groups.flatMap { g -> g.lines.flatMap { it.keys } }
    // Rules first: like Orca, they may fix dependent values before the page shows them.
    val (toggles, values) = remember(page, revision, localRevision) {
        val t = Native.settingToggles(type).map { it.split('\u001e') }.associate { it[0] to Toggle(it[1] == "1", it[2] == "1", it[3]) }
        val raw = Native.optionValues(type, keys.toTypedArray())
        t to keys.indices.associate { i -> keys[i] to raw[i].takeIf { it.isNotEmpty() }?.split('\u001e')?.let { it[0] to (it[1] == "1") } }
    }
    val apply: (String, String) -> String? = { key, value ->
        runCatching { Native.setOption(type, key, value) }.exceptionOrNull()?.let { it.message ?: "Invalid value" }
            .also { localRevision++; if (it == null) onChanged() }
    }
    val revert: (String) -> Unit = { key -> Native.revertOption(type, key); localRevision++; onChanged() }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        androidx.compose.material3.OutlinedTextField(query, { query = it }, Modifier.fillMaxWidth(), singleLine = true,
            placeholder = { Text("Search settings") },
            trailingIcon = { if (query.isNotEmpty()) androidx.compose.material3.TextButton(onClick = { query = "" }) { Text("✕") } })
        if (q.isEmpty()) PrimaryScrollableTabRow(selectedTabIndex = pages.indexOf(page), edgePadding = 0.dp) {
            pages.forEachIndexed { i, p -> Tab(selected = p == page, onClick = { pageIndex = i }, text = { Text(p.title) }) }
        } else if (page.groups.isEmpty()) Text("No settings match \"$q\".", style = MaterialTheme.typography.bodyMedium)
        for (group in page.groups) {
            // Orca's toggle_line hides the whole line holding a key.
            val lines = group.lines.filter { l -> l.keys.none { toggles[it]?.line == false } && l.keys.any { values[it] != null } }
            if (lines.isEmpty()) continue
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    // Orca's group header: its icon, then the title.
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        val context = androidx.compose.ui.platform.LocalContext.current
                        val ink = MaterialTheme.colorScheme.onSurface
                        remember(group.icon, ink) { if (group.icon.isEmpty()) null else SvgIcons.find(context, group.icon, ink) }?.let {
                            androidx.compose.material3.Icon(it, null, Modifier.size(20.dp), tint = androidx.compose.ui.graphics.Color.Unspecified)
                        }
                        Text(group.title, style = MaterialTheme.typography.titleSmall)
                    }
                    for (line in lines) {
                        if (line.keys.size > 1 && line.label.isNotEmpty()) Text(line.label, style = MaterialTheme.typography.labelLarge)
                        for (key in line.keys) {
                            val def = SettingsLayout.def(key) ?: continue
                            val v = values[key] ?: continue // not in this preset (other printer technology)
                            val t = toggles[key]
                            androidx.compose.runtime.key(key, v.first) { OptionRow(def, v.first, v.second, t?.field != false, t?.reason.orEmpty(), apply, revert) }
                        }
                    }
                }
            }
        }
    }
}

/** Result of Orca's rules for one key: field editable, line shown, and why not. */
private data class Toggle(val field: Boolean, val line: Boolean, val reason: String)

/** Simple / Advanced / Expert, like Orca's mode switch. */
@Composable
fun ModeSwitch(mode: Int, onMode: (Int) -> Unit) {
    SingleChoiceSegmentedButtonRow(Modifier.fillMaxWidth()) {
        MODES.forEachIndexed { i, m ->
            SegmentedButton(selected = mode == i, onClick = { onMode(i) }, shape = SegmentedButtonDefaults.itemShape(i, MODES.size)) {
                Text(m, maxLines = 1)
            }
        }
    }
}

/** The mode switch as a small menu ("Expert ▾"), for one-row headers. */
@Composable
fun ModeMenu(mode: Int, onMode: (Int) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        androidx.compose.material3.TextButton(onClick = { open = true }) { Text(MODES[mode] + " ▾", maxLines = 1) }
        androidx.compose.material3.DropdownMenu(open, onDismissRequest = { open = false }) {
            MODES.forEachIndexed { i, m ->
                androidx.compose.material3.DropdownMenuItem(text = { Text(m) }, onClick = { open = false; onMode(i) },
                    trailingIcon = { if (i == mode) Text("✓") })
            }
        }
    }
}

/** Label (tap for Orca's tooltip), the editor for the option's type, and the orange revert mark when changed. */
@Composable
internal fun OptionRow(def: OptionDef, value: String, dirty: Boolean, enabled: Boolean, reason: String,
                      apply: (String, String) -> String?, revert: (String) -> Unit, label: String = def.label) {
    var showTip by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val commit: (String) -> Unit = { text -> if (text != value) error = validate(def, text) ?: apply(def.key, text) }
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (dirty) {
                // Orca marks values changed from the saved preset; tapping the mark reverts it.
                Box(Modifier.size(28.dp).clickable { revert(def.key) }, contentAlignment = Alignment.Center) {
                    Box(Modifier.size(10.dp).background(Color(0xFFF08C00), CircleShape))
                }
            }
            Text(label, Modifier.weight(1f).clickable { showTip = !showTip }, style = MaterialTheme.typography.bodyMedium,
                maxLines = if (showTip) 3 else 1, overflow = TextOverflow.Ellipsis,
                color = if (enabled) Color.Unspecified else MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f))
            Spacer(Modifier.width(8.dp))
            when {
                def.type == OptionDef.BOOL -> Switch(checked = value == "1", enabled = enabled, onCheckedChange = { commit(if (it) "1" else "0") })
                def.type == OptionDef.ENUM -> EnumField(def, value, enabled, commit)
                !def.multiline -> TextOptionField(def, value, enabled, Modifier.width(150.dp), commit)
            }
        }
        if (def.multiline && def.type != OptionDef.BOOL && def.type != OptionDef.ENUM) TextOptionField(def, value, enabled, Modifier.fillMaxWidth(), commit)
        // Orca shows why a setting is greyed out in its tooltip.
        if (showTip && !enabled && reason.isNotEmpty()) Text(reason, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        if (showTip && def.tooltip.isNotEmpty()) Text(def.tooltip, style = MaterialTheme.typography.bodySmall)
        error?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
    }
}

/** Orca's range checks for numbers (Field.cpp); text values are checked by libslic3r when applied. */
private fun validate(def: OptionDef, text: String): String? {
    val numeric = def.type in listOf(OptionDef.FLOAT, OptionDef.INT, OptionDef.PERCENT, OptionDef.FLOAT_OR_PERCENT)
    if (!numeric || text.equals("nil", true)) return null
    val percent = text.trim().endsWith("%")
    if (percent && def.type !in listOf(OptionDef.PERCENT, OptionDef.FLOAT_OR_PERCENT)) return "Enter a number"
    val n = text.trim().removeSuffix("%").replace(',', '.').toDoubleOrNull() ?: return "Enter a number"
    if (def.type == OptionDef.INT && n != Math.floor(n)) return "Enter a whole number"
    if (!percent && (n < def.min || n > def.max)) return "Allowed range: ${fmt(def.min)} – ${fmt(def.max)}"
    return null
}

private fun fmt(d: Double) = if (d == Math.floor(d) && Math.abs(d) < 1e9) d.toLong().toString() else d.toString()

@Composable
private fun EnumField(def: OptionDef, value: String, enabled: Boolean, commit: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    val label = def.enumLabels.getOrNull(def.enumValues.indexOf(value)) ?: value
    // Orca's choice icons (param_<value>.svg), beside the value and each option.
    val context = androidx.compose.ui.platform.LocalContext.current
    val ink = androidx.compose.material3.MaterialTheme.colorScheme.onSurface
    val icon = { v: String -> SvgIcons.find(context, "param_$v", ink) }
    Box {
        TextButton(enabled = enabled, onClick = { open = true }) {
            icon(value)?.let { androidx.compose.material3.Icon(it, null, Modifier.padding(end = 6.dp).size(22.dp), tint = androidx.compose.ui.graphics.Color.Unspecified) }
            Text("$label ▾", maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.width(150.dp))
        }
        DropdownMenu(open, onDismissRequest = { open = false }) {
            def.enumValues.forEachIndexed { i, v ->
                val vector = icon(v)
                DropdownMenuItem(text = { Text(def.enumLabels.getOrNull(i) ?: v) }, onClick = { open = false; commit(v) },
                    leadingIcon = vector?.let { { androidx.compose.material3.Icon(it, null, Modifier.size(24.dp), tint = androidx.compose.ui.graphics.Color.Unspecified) } })
            }
        }
    }
}

/** Text/number field that applies on Done or when it loses focus; open enums offer their presets in a menu. */
@Composable
private fun TextOptionField(def: OptionDef, value: String, enabled: Boolean, modifier: Modifier, commit: (String) -> Unit) {
    var text by remember(value) { mutableStateOf(value) }
    var open by remember { mutableStateOf(false) }
    var focused by remember { mutableStateOf(false) }
    val numeric = def.type in listOf(OptionDef.FLOAT, OptionDef.INT, OptionDef.PERCENT) && def.guiType == 0
    val hasMenu = def.enumValues.isNotEmpty()
    Box(modifier) {
        OutlinedTextField(
            value = text,
            onValueChange = { text = it },
            enabled = enabled,
            singleLine = !def.multiline,
            minLines = if (def.multiline) 3 else 1,
            maxLines = if (def.multiline) 12 else 1,
            textStyle = if (def.multiline) MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace) else MaterialTheme.typography.bodyMedium,
            suffix = if (def.sidetext.isNotEmpty() && !def.multiline) ({ Text(def.sidetext, maxLines = 1) }) else null,
            trailingIcon = if (hasMenu) ({ TextButton(enabled = enabled, onClick = { open = true }) { Text("▾") } }) else null,
            keyboardOptions = KeyboardOptions(
                keyboardType = if (numeric) KeyboardType.Decimal else KeyboardType.Text,
                imeAction = if (def.multiline) ImeAction.Default else ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { commit(text) }),
            modifier = Modifier.fillMaxWidth().onFocusChanged {
                if (focused && !it.isFocused) commit(text) // leaving the field applies it, like Orca's kill-focus
                focused = it.isFocused
            },
        )
        if (hasMenu) DropdownMenu(open, onDismissRequest = { open = false }) {
            def.enumValues.forEachIndexed { i, v ->
                DropdownMenuItem(text = { Text(def.enumLabels.getOrNull(i) ?: v) }, onClick = { open = false; text = v; commit(v) })
            }
        }
    }
}
