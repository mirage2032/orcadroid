// Orca's rules for which process settings are greyed out or hidden (ConfigManipulation::toggle_print_fff_options),
// compiled from the pinned Orca source against a small stand-in for the wx GUI it was written for.
#pragma once

#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/PrintConfig.hpp"

#include <functional>
#include <string>

namespace Slic3r::GUI {

using wxString = std::string;

class ConfigManipulation
{
public:
    // (key, on, extruder index or -1, reason shown when off)
    using ToggleCallback = std::function<void(const std::string &, bool, int, const wxString &)>;

    ConfigManipulation(ToggleCallback field, ToggleCallback line) : cb_toggle_field(std::move(field)), cb_toggle_line(std::move(line)) {}

    // Upstream code below this point; same names and behaviour as slic3r/GUI/ConfigManipulation.cpp.
    void toggle_print_fff_options(DynamicPrintConfig *config, int variant_index, const bool is_global_config = false);

private:
    void toggle_field(const std::string &key, bool on, int idx = -1, const wxString &reason = {}) { cb_toggle_field(key, on, idx, reason); }
    void toggle_line(const std::string &key, bool on, int idx = -1, const wxString &reason = {}) { cb_toggle_line(key, on, idx, reason); }
    // shortcut: Orca relabels brim_width as "Brim ear radius" with auto brim ears; the label stays, upgrade with option labels from native.
    void set_option_label(const std::string &, const std::string &, int = -1) {}
    // Same as upstream: copy changed keys into the config (Orca then reloads the page; the app reloads values after toggles).
    void apply(DynamicPrintConfig *config, DynamicPrintConfig *new_config)
    {
        for (const std::string &key : config->diff(*new_config))
            config->set_key_value(key, new_config->option(key)->clone());
    }

    ToggleCallback cb_toggle_field, cb_toggle_line;
    bool is_BBL_Printer = false; // no Bambu networking in OrcaDroid
};

// Orca's filament (type 1) and printer (type 0) tab rules, TabFilament/TabPrinter::toggle_options, on the edited presets
// of bundle; field/line as for ConfigManipulation. Like Orca, they may also fix a few dependent values.
void toggle_tab_options(int type, PresetBundle *bundle, const ConfigManipulation::ToggleCallback &field,
                        const ConfigManipulation::ToggleCallback &line);

} // namespace Slic3r::GUI
