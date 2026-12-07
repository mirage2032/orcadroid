package app.orcadroid

import android.content.SharedPreferences

/**
 * What the app remembers about presets between runs, as Orca's app config does: the chosen maker and presets, each
 * printer's filament list and the starred presets. Plain rules over the native selection, no UI.
 */
class Presets(private val prefs: SharedPreferences) {
    private val presetKeys = listOf("printer", "filament", "process")
    private val favouriteKeys = listOf("fav_printers", "fav_filaments", "fav_processes")

    val vendor: String? get() = prefs.getString("vendor", null)

    fun rememberPrinter(vendor: String, printer: String) = prefs.edit().putString("vendor", vendor).putString("printer", printer).apply()

    /** Re-selects the saved maker and presets (worker thread). */
    fun restore() {
        val vendor = vendor ?: return
        val printer = prefs.getString("printer", null) ?: return
        Native.loadVendor(vendor)
        // A project preset saved by an older build ("name(file.3mf)") is gone: its system parent, else the maker's first
        // printer, never Orca's empty default.
        fun select(type: Int, name: String) =
            Native.selectPreset(type, name) || Native.selectPreset(type, withoutProjectSuffix(name))
        if (!select(Native.PRINTER, printer) || Native.restorableName(Native.PRINTER).isEmpty())
            presetRows(Native.PRINTER).firstOrNull()?.let { Native.selectPreset(Native.PRINTER, it.value) }
        for (t in listOf(Native.PROCESS, Native.FILAMENT)) prefs.getString(presetKeys[t], null)?.let { select(t, it) }
        restoreFilamentList()
    }

    /** Remembers the selection and the filament list. Project presets do not outlive the app: what they are based on. */
    fun remember() {
        if (vendor == null) return
        prefs.edit().apply { for (t in 0..2) Native.restorableName(t).takeIf { it.isNotEmpty() }?.let { putString(presetKeys[t], it) } }.apply()
        saveFilamentList()
    }

    /**
     * Orca keeps each printer's filament list (filament_01..., filament_colors in its app config) and puts it back at
     * start and when that printer is picked again. Saved here as "preset\t#colour" lines, filament 1 first.
     */
    private fun filamentListKey() = Native.restorableName(Native.PRINTER).takeIf { it.isNotEmpty() }?.let { "filaments@$it" }

    fun saveFilamentList() {
        val key = filamentListKey() ?: return
        // A project's own preset ("name(file.3mf)") is gone after a restart: its name without the file stays readable.
        val lines = readFilaments().map { withoutProjectSuffix(it.preset) + "\t" + it.colour }
        prefs.edit().putString(key, lines.joinToString("\n")).apply()
    }

    fun restoreFilamentList() {
        val key = filamentListKey() ?: return
        // None saved for this printer: one filament, as Orca's update_selections with no filament_01.
        val rows = prefs.getString(key, null)?.lines()?.map { it.split('\t') } ?: listOf(listOf(""))
        Native.setFilaments(rows.drop(1).map { it[0] }.toTypedArray(), rows.map { it.getOrElse(1) { "" } }.toTypedArray())
    }

    // ---- favourites: starred presets, listed first in their picker ("maker\tprinter" for printers, any maker) ----
    fun favourites(type: Int): Set<String> = prefs.getStringSet(favouriteKeys[type], null) ?: emptySet()

    fun toggleFavourite(type: Int, value: String) {
        val set = favourites(type).toMutableSet()
        if (!set.remove(value)) set.add(value)
        prefs.edit().putStringSet(favouriteKeys[type], set).apply()
    }

    /** How the favourites store [name] of [type]: printers as "vendor\tname" (the maker list selects them in one tap). */
    fun favouriteValue(type: Int, name: String) = if (type == Native.PRINTER) printerFavourite(vendor.orEmpty(), name) else name

    fun printerFavourite(vendor: String, name: String) = "$vendor\t$name"

    /** Orca's suggestion for a copy of [name]: user presets keep their name, system ones lose the "@Vendor" tail. */
    fun suggestedName(type: Int, name: String) =
        if (Native.isUserPreset(type)) name else name.substringBefore(" @").trim() + " - Copy"

    /** [base], or "[base] (2)", "(3)"... when a preset of that name exists. */
    fun freeName(type: Int, base: String) = if (!Native.presetExists(type, base)) base
        else generateSequence(2) { it + 1 }.map { "$base ($it)" }.first { !Native.presetExists(type, it) }

    /** A project preset's name without its file ("name(file.3mf)" -> "name", PresetCollection::load_external_preset). */
    private fun withoutProjectSuffix(name: String) = name.replace(Regex("\\([^()]*\\.3mf\\)$"), "")
}
