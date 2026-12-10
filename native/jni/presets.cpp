// Presets: makers and user presets, the selected printer, filaments and process, import/export, the settings editor
// (PresetBundle, Tab.cpp, PresetComboBoxes.cpp).
#include "orcajni.hpp"
#include <cmath>
#include <limits>

extern "C" {

// ---- Makers of user presets. Orca loads every vendor's profiles; here only the picked one (and the shared filament
// library) is loaded, to keep start-up and memory small. A user preset (imported from Orca on a PC) based on another
// maker's system preset would then miss its parent and be skipped, so the makers user presets depend on are loaded too.
static std::string g_vendor;                 // the maker picked in the printer picker
static std::set<std::string> g_extra_vendors; // makers loaded only because user presets inherit from them
// The process before a maker was loaded (loadVendor replaces the profiles), for the next printer's process choice
// as Orca's update_compatible makes it from the process still selected.
static std::string g_prev_print_alias;
static double g_prev_layer_height = 0;
static DynamicPrintConfig g_transfer[3]; // cacheTransfer: edits for the presets the next printer selection picks

// System preset name -> its maker, from every maker's index (resources/profiles/<maker>.json), read once.
static const std::map<std::string, std::string> &preset_vendors()
{
    static std::map<std::string, std::string> index;
    static bool read = false;
    if (read)
        return index;
    read = true;
    namespace fs = boost::filesystem;
    for (const fs::directory_entry &e : fs::directory_iterator(fs::path(resources_dir()) / PRESET_PROFILES_DIR)) {
        if (e.path().extension() != ".json")
            continue;
        const std::string vendor = e.path().stem().string();
        try {
            boost::nowide::ifstream f(e.path().string());
            const nlohmann::json j = nlohmann::json::parse(f);
            for (const char *list : {"machine_list", "process_list", "filament_list"})
                if (j.contains(list))
                    for (const auto &item : j[list])
                        if (item.contains("name") && item["name"].is_string()) {
                            // A name the always-loaded library has stays the library's.
                            auto [it, added] = index.emplace(item["name"].get<std::string>(), vendor);
                            if (!added && vendor == PresetBundle::ORCA_FILAMENT_LIBRARY)
                                it->second = vendor;
                        }
        } catch (const std::exception &ex) {
            BOOST_LOG_TRIVIAL(warning) << "Vendor index " << vendor << ": " << ex.what();
        }
    }
    return index;
}

// A preset file's name, the system preset it inherits ("" if none) and its type (0 printer, 1 filament, 2 process, -1).
struct PresetFileInfo { std::string name, inherits; int type = -1; };

static void read_preset_json(const std::string &text, std::vector<PresetFileInfo> &out)
{
    try {
        const nlohmann::json j = nlohmann::json::parse(text);
        if (!j.is_object() || !j.contains("name") || !j["name"].is_string())
            return; // bundle_structure.json and other non-presets
        PresetFileInfo info;
        info.name = j["name"].get<std::string>();
        if (j.contains("inherits") && j["inherits"].is_string())
            info.inherits = j["inherits"].get<std::string>();
        info.type = j.contains("printer_settings_id") ? 0 : j.contains("filament_settings_id") ? 1 : j.contains("print_settings_id") ? 2 : -1;
        if (info.type >= 0)
            out.push_back(std::move(info));
    } catch (const std::exception &) {} // not JSON: import_presets reports nothing either
}

// The presets in a .json file, or in the .json entries of a .zip / .orca_printer / .orca_filament / .orca_bundle.
static void read_preset_file(const std::string &path, std::vector<PresetFileInfo> &out)
{
    if (boost::iends_with(path, ".json")) {
        boost::nowide::ifstream f(path);
        std::stringstream ss;
        ss << f.rdbuf();
        read_preset_json(ss.str(), out);
        return;
    }
    mz_zip_archive zip;
    mz_zip_zero_struct(&zip);
    if (!open_zip_reader(&zip, path))
        return;
    for (mz_uint i = 0; i < mz_zip_reader_get_num_files(&zip); ++i) {
        mz_zip_archive_file_stat st;
        if (!mz_zip_reader_file_stat(&zip, i, &st) || st.m_is_directory || !boost::iends_with(st.m_filename, ".json"))
            continue;
        size_t size = 0;
        if (void *data = mz_zip_reader_extract_to_heap(&zip, i, &size, 0)) {
            read_preset_json(std::string(static_cast<const char *>(data), size), out);
            mz_free(data);
        }
    }
    close_zip_reader(&zip);
}

// The makers (other than [vendor] and the library) whose system presets [presets] inherit from.
static std::set<std::string> parent_vendors(const std::vector<PresetFileInfo> &presets, const std::string &vendor)
{
    std::set<std::string> out;
    const auto &index = preset_vendors();
    for (const PresetFileInfo &p : presets)
        if (auto it = index.find(p.inherits); !p.inherits.empty() && it != index.end() &&
            it->second != vendor && it->second != PresetBundle::ORCA_FILAMENT_LIBRARY)
            out.insert(it->second);
    return out;
}

// The maker whose bundled profiles define the system preset [name] ("" if none): a project for another maker's printer
// loads that maker first, as Orca has its system presets installed.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_presetVendor(JNIEnv *env, jclass, jstring name)
{
    const auto &index = preset_vendors();
    const auto it = index.find(to_string(env, name));
    return env->NewStringUTF(it == index.end() || it->second == PresetBundle::ORCA_FILAMENT_LIBRARY ? "" : it->second.c_str());
}

// The presets saved in Orca's user folder, imported bundles included.
static std::vector<PresetFileInfo> user_preset_files()
{
    namespace fs = boost::filesystem;
    std::vector<PresetFileInfo> out;
    const fs::path dir = fs::path(data_dir()) / PRESET_USER_DIR;
    boost::system::error_code ec;
    if (fs::exists(dir, ec))
        for (fs::recursive_directory_iterator it(dir, ec), end; it != end; it.increment(ec))
            if (!ec && it->path().extension() == ".json")
                read_preset_file(it->path().string(), out);
    return out;
}

// The user's own printers of any maker, as "name\tmaker" (the maker of the system printer they are based on), so
// the maker list can offer them before that maker's profiles are loaded. Unknown makers are left out.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_userPrinters(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::vector<PresetFileInfo> files = user_preset_files();
    std::map<std::string, std::string> parent; // user printer -> what it inherits
    for (const PresetFileInfo &f : files)
        if (f.type == 0)
            parent[f.name] = f.inherits;
    const auto &index = preset_vendors();
    std::vector<std::string> out;
    for (const auto &[name, inherits] : parent) {
        std::string up = inherits;
        for (int hops = 0; hops < 8 && parent.count(up); ++hops) // a user printer based on another user printer
            up = parent.at(up);
        if (auto it = index.find(up); it != index.end())
            out.push_back(name + "\t" + it->second);
    }
    return to_java(env, out);
}

// A bundle with [vendor]'s profiles, the library, [extra] makers and the user's presets.
static std::unique_ptr<PresetBundle> make_bundle(const std::string &vendor, const std::set<std::string> &extra)
{
    const boost::filesystem::path dir = boost::filesystem::path(resources_dir()) / PRESET_PROFILES_DIR;
    std::vector<PresetBundle::VendorSource> sources{{PresetBundle::ORCA_FILAMENT_LIBRARY, dir}, {vendor, dir}};
    for (const std::string &v : extra)
        sources.push_back({v, dir});
    auto bundle = std::make_unique<PresetBundle>();
    std::string errors = bundle->load_vendors(sources, ForwardCompatibilitySubstitutionRule::EnableSilent, false).second;
    if (bundle->printers.size() <= bundle->printers.num_default_presets())
        throw std::runtime_error("No printers loaded: " + errors);
    try {
        bundle->load_user_presets(DEFAULT_USER_FOLDER_NAME, ForwardCompatibilitySubstitutionRule::EnableSilent);
    } catch (const std::exception &e) {
        BOOST_LOG_TRIVIAL(warning) << "User presets: " << e.what();
    }
    return bundle;
}

// Loads one maker's profiles (with the shared filament library, and the makers the user's presets inherit from) in
// place of the previous ones. Returns that maker's printer names.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_loadVendor(JNIEnv *env, jclass, jstring jvendor)
{
    try {
        const std::string vendor = to_string(env, jvendor);
        std::set<std::string> extra = parent_vendors(user_preset_files(), vendor);
        auto bundle = make_bundle(vendor, extra);
        std::vector<std::string> names;
        for (const Preset &p : bundle->printers)
            if (p.is_system && p.vendor != nullptr && p.vendor->id == vendor)
                names.push_back(p.name);
        std::lock_guard<std::mutex> lock(g_mutex);
        if (g_bundle) {
            const Preset &old = g_bundle->prints.get_edited_preset();
            g_prev_print_alias = old.alias;
            g_prev_layer_height = old.config.opt_float("layer_height");
        }
        g_bundle = std::move(bundle);
        g_vendor = vendor;
        g_extra_vendors = std::move(extra);
        return to_java(env, names);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

// Selects a preset; type 0 = printer, 1 = filament, 2 = process. A printer change re-picks compatible
// filament and process presets. Returns false if the name is unknown.
// Tab::select_preset's no_transfer: printer edits never move to another printer, and filament edits only to a filament
// of the same filament_type.
static bool can_transfer(int type, PresetCollection *c, const Preset *to)
{
    if (type == 0)
        return false;
    if (type == 1) {
        auto first = [](const DynamicPrintConfig &cfg) {
            const auto *o = cfg.option<ConfigOptionStrings>("filament_type");
            return o && !o->values.empty() ? o->values.front() : std::string();
        };
        return first(c->get_edited_preset().config) == first(to->config);
    }
    return true;
}

// Whether the edits of the selected preset of [type] may be carried over to [name] (Orca's "Transfer").
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_canTransfer(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const Preset *to = c == nullptr ? nullptr : c->find_preset(to_string(env, name), false);
    return to != nullptr && can_transfer(type, c, to);
}

// The filament whose settings the filament tab shows (Orca's edit button next to each filament combo). The filament
// collection's selection is that filament's preset; Orca's full_fff_config gives every filament on that preset its edits.
size_t g_edit_filament = 0;

// The edited filament's preset; the list keeps the others.
static void set_first_filament(const std::string &name)
{
    if (g_bundle->filament_presets.empty())
        g_bundle->filament_presets.push_back(name);
    if (g_edit_filament >= g_bundle->filament_presets.size())
        g_edit_filament = 0;
    g_bundle->filament_presets[g_edit_filament] = name;
}

/*
 * Selects a preset. Unsaved edits of the current one are dropped, or with [transfer] carried over to the new one as
 * Orca's UnsavedChangesDialog "Transfer" does (Tab::transfer_options), where can_transfer allows it.
 */
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_selectPreset(JNIEnv *env, jclass, jint type, jstring name, jboolean transfer)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string n = to_string(env, name);
    const Preset *found = c == nullptr ? nullptr : c->find_preset(n, false);
    if (found == nullptr || found->is_default) // Orca's bare built-in defaults are not printer profiles
        return JNI_FALSE;
    std::vector<std::string> moved;
    DynamicPrintConfig edits;
    if (transfer && can_transfer(type, c, found)) {
        moved = c->current_dirty_options();
        edits = c->get_edited_preset().config;
    }
    c->select_preset_by_name(n, true);
    if (!moved.empty())
        c->get_edited_preset().config.apply_only(edits, moved);
    if (type == 1) // the collection's selection is filament 1 (Orca's first combo); the others keep theirs
        set_first_filament(n);
    g_bundle->update_compatible(PresetSelectCompatibleType::Always);
    if (type == 0) {
        reset_wipe_towers(); // PartPlateList::set_default_wipe_tower_pos_for_plate on a printer change
        g_edit_filament = 0; // the recommended filament goes to filament 1
        // Orca's plate type on a printer change (PresetBundle::load_selections, Sidebar::on_select_preset): the printer's
        // default_bed_type, else High Temp Plate for all but a few Bambu models. Left at the option's default (Cool Plate),
        // PLA sliced with 45 C instead of 60 C on most printers.
        // shortcut: no global Plate type picker or per-printer memory for support_multi_bed_types printers; the plate's
        // own Bed type setting overrides it.
        g_bundle->project_config.set_key_value("curr_bed_type",
            new ConfigOptionEnum<BedType>(g_bundle->printers.get_edited_preset().get_default_bed_type(g_bundle.get())));
        // Like Orca's setup wizard: a new printer gets the process and filament its profile recommends.
        const DynamicPrintConfig &pc = g_bundle->printers.get_selected_preset().config;
        auto pick = [](PresetCollection &col, const std::string &want) {
            const Preset *p = want.empty() ? nullptr : col.find_preset(want, false);
            if (p != nullptr && p->is_compatible)
                col.select_preset_by_name(want, true);
            else if (col.get_selected_preset().is_default) // else the first compatible system preset
                for (const Preset &q : col)
                    if (q.is_system && q.is_compatible) {
                        col.select_preset_by_name(q.name, true);
                        break;
                    }
        };
        const std::string want_print = pc.opt_string("default_print_profile");
        const Preset *def_print = g_bundle->prints.find_preset(want_print, false);
        if (g_prev_layer_height > 0 && (def_print == nullptr || !def_print->is_compatible)) {
            // 71 printer profiles name a process that does not exist: Orca's PreferedPrintProfileMatch on the process
            // the previous maker had (same alias first, then the same layer height), not the first one listed.
            const std::string alias = g_prev_print_alias;
            const double lh = g_prev_layer_height;
            const Preset &best = g_bundle->prints.first_compatible([&](const Preset &p) {
                if (p.is_default || p.is_external)
                    return 0;
                if (!alias.empty() && p.alias == alias)
                    return std::numeric_limits<int>::max();
                int q = (p.name == want_print) + 1 + (p.is_visible ? 1 : 0);
                return std::abs(p.config.opt_float("layer_height") - lh) < 0.0005 ? q * 10 : q;
            });
            if (!best.is_default)
                g_bundle->prints.select_preset_by_name(best.name, true);
        } else
            pick(g_bundle->prints, want_print);
        g_prev_print_alias.clear();
        g_prev_layer_height = 0;
        const auto *fil = pc.option<ConfigOptionStrings>("default_filament_profile");
        pick(g_bundle->filaments, fil != nullptr && !fil->values.empty() ? fil->values.front() : std::string());
        g_bundle->update_compatible(PresetSelectCompatibleType::Always); // filaments can depend on the process
        for (int t : {2, 1}) // Transfer: the edits kept on the new process and filament 1
            if (!g_transfer[t].empty()) {
                collection(t)->get_edited_preset().config.apply(g_transfer[t]);
                g_transfer[t].clear();
            }
    }
    if (type != 1) {
        set_first_filament(g_bundle->filaments.get_selected_preset_name());
        // Filaments the new printer or process cannot use take the first one's preset, as Orca's update_compatible.
        for (std::string &f : g_bundle->filament_presets) {
            const Preset *p = g_bundle->filaments.find_preset(f, false);
            if (p == nullptr || !p->is_compatible)
                f = g_bundle->filaments.get_selected_preset_name();
        }
    }
    return JNI_TRUE;
}

// Orca's filament edit button: the filament tab now shows filament [idx]. Unsaved edits are dropped, or with
// [transfer] carried to its preset (the caller asks first, as Orca's UnsavedChangesDialog).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_editFilament(JNIEnv *, jclass, jint idx, jboolean transfer)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle || idx < 0 || size_t(idx) >= g_bundle->filament_presets.size())
        return;
    PresetCollection &c = g_bundle->filaments;
    const std::string name = g_bundle->filament_presets[idx];
    g_edit_filament = size_t(idx);
    if (name == c.get_selected_preset_name())
        return; // the same preset: its edits stay
    const Preset *to = c.find_preset(name, false);
    if (to == nullptr)
        return;
    std::vector<std::string> moved;
    DynamicPrintConfig edits;
    if (transfer && can_transfer(1, &c, to)) {
        moved = c.current_dirty_options();
        edits = c.get_edited_preset().config;
    }
    c.select_preset_by_name(name, true);
    if (!moved.empty())
        c.get_edited_preset().config.apply_only(edits, moved);
}

// The filament the filament tab shows (0-based).
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_editedFilament(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_bundle && g_edit_filament < g_bundle->filament_presets.size() ? jint(g_edit_filament) : 0;
}

// Orca's sidebar filament list: each filament as "preset\t#colour".
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_filaments(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (!g_bundle) // presets not loaded yet (no printer picked, or still loading)
        return to_java(env, out);
    const auto *colors = g_bundle->project_config.option<ConfigOptionStrings>("filament_colour");
    for (size_t i = 0; i < g_bundle->filament_presets.size(); ++i)
        out.push_back(g_bundle->filament_presets[i] + "\t" + (colors != nullptr && i < colors->values.size() ? colors->values[i] : ""));
    return to_java(env, out);
}

// Sidebar::add_filament: one more filament with the last one's preset and the next colour of Orca's palette.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_addFilament(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    static const char *palette[] = {"#00C1AE", "#F4E2C1", "#ED1C24", "#00FF7F", "#F26722", "#FFEB31", "#7841CE", "#115877",
                                    "#ED1E79", "#2EBDEF", "#345B2F", "#800080", "#FA8173", "#800000", "#F7B763", "#A4C41E"};
    static int next = 0;
    if (!g_bundle)
        return;
    const size_t n = g_bundle->filament_presets.size();
    if (n >= MAXIMUM_EXTRUDER_NUMBER)
        return;
    g_bundle->set_num_filaments(unsigned(n + 1), palette[next++ % 16]);
}

// Sidebar::delete_filament: objects and parts on it go to filament 1, those after it move down one.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteFilament(JNIEnv *, jclass, jint idx)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle || g_bundle->filament_presets.size() <= 1 || idx < 0 || size_t(idx) >= g_bundle->filament_presets.size())
        return;
    push_undo();
    g_bundle->update_num_filaments(unsigned(idx));
    // The tab keeps its filament, one up if one before it went; if that one went, filament 1.
    if (g_edit_filament == size_t(idx)) {
        g_edit_filament = 0;
        g_bundle->filaments.select_preset_by_name(g_bundle->filament_presets.front(), true);
    } else if (g_edit_filament > size_t(idx))
        --g_edit_filament;
    auto remap = [idx](ModelConfigObject &config) {
        if (const ConfigOption *opt = config.option("extruder")) {
            const int e = opt->getInt(); // 1-based, 0 = inherit
            if (e == idx + 1)
                config.set_key_value("extruder", new ConfigOptionInt(1));
            else if (e > idx + 1)
                config.set_key_value("extruder", new ConfigOptionInt(e - 1));
        }
    };
    for (ModelObject *mo : g_model.objects) {
        remap(mo->config);
        for (ModelVolume *mv : mo->volumes)
            remap(mv->config);
    }
}

static std::vector<std::string> from_java(JNIEnv *env, jobjectArray arr)
{
    std::vector<std::string> out;
    for (jsize i = 0, n = arr ? env->GetArrayLength(arr) : 0; i < n; ++i) {
        auto *j = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        out.push_back(to_string(env, j));
        env->DeleteLocalRef(j);
    }
    return out;
}

// PresetBundle::update_selections' filament list for a printer (Orca keeps filament_01... and filament_colors per printer
// in its app config): filaments 2 and up take [names] (an unknown one takes filament 1's), and all take [colours].
// Objects and parts on a filament that is gone go to filament 1, as on delete. Not an undo step (it is a setting).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setFilaments(JNIEnv *env, jclass, jobjectArray jnames, jobjectArray jcolours)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle || g_bundle->filament_presets.empty())
        return;
    const std::vector<std::string> names = from_java(env, jnames), colours = from_java(env, jcolours);
    const size_t n = std::clamp<size_t>(names.size() + 1, 1, MAXIMUM_EXTRUDER_NUMBER);
    std::vector<std::string> presets{g_bundle->filament_presets.front()};
    for (size_t i = 0; i + 1 < n; ++i) {
        const Preset *p = g_bundle->filaments.find_preset(names[i], false);
        presets.push_back(p != nullptr && p->is_compatible && !p->is_default ? p->name : presets.front());
    }
    g_bundle->set_num_filaments(unsigned(n));
    g_bundle->filament_presets = presets;
    if (g_edit_filament >= n) {
        g_edit_filament = 0;
        g_bundle->filaments.select_preset_by_name(presets.front(), true);
    }
    if (auto *col = g_bundle->project_config.option<ConfigOptionStrings>("filament_colour"))
        for (size_t i = 0; i < col->values.size() && i < colours.size(); ++i)
            if (!colours[i].empty()) {
                col->values[i] = colours[i];
                if (auto *multi = g_bundle->project_config.option<ConfigOptionStrings>("filament_multi_colour"); multi && i < multi->values.size())
                    multi->values[i] = colours[i];
            }
    auto clamp = [n](ModelConfigObject &config) {
        if (const ConfigOption *opt = config.option("extruder"); opt != nullptr && opt->getInt() > int(n))
            config.set_key_value("extruder", new ConfigOptionInt(1));
    };
    for (ModelObject *mo : g_model.objects) {
        clamp(mo->config);
        for (ModelVolume *mv : mo->volumes)
            clamp(mv->config);
    }
}

// Sets filament idx's preset, with that preset's colour as Orca's combo does (default_filament_colour).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setFilament(JNIEnv *env, jclass, jint idx, jstring jname)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string name = to_string(env, jname);
    if (!g_bundle)
        return;
    const Preset *p = g_bundle->filaments.find_preset(name, false);
    if (p == nullptr || idx < 0 || size_t(idx) >= g_bundle->filament_presets.size())
        return;
    g_bundle->set_filament_preset(size_t(idx), name);
    if (size_t(idx) == g_edit_filament) // the tab follows its filament (edits dropped: the caller asked)
        g_bundle->filaments.select_preset_by_name(name, true);
    const std::string col = p->config.opt_string("default_filament_colour", 0u);
    auto *colors = g_bundle->project_config.option<ConfigOptionStrings>("filament_colour");
    if (!col.empty() && colors != nullptr && size_t(idx) < colors->values.size())
        colors->values[idx] = col;
}

// A filament's colour, "#RRGGBB" (Orca's colour picker next to the combo).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setFilamentColour(JNIEnv *env, jclass, jint idx, jstring col)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return;
    auto *colors = g_bundle->project_config.option<ConfigOptionStrings>("filament_colour");
    if (colors != nullptr && idx >= 0 && size_t(idx) < colors->values.size())
        colors->values[idx] = to_string(env, col);
    if (auto *multi = g_bundle->project_config.option<ConfigOptionStrings>("filament_multi_colour"); multi != nullptr && size_t(idx) < multi->values.size())
        multi->values[idx] = to_string(env, col);
}

// System presets of a type compatible with the selected printer (and process, for filaments); selected one first.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_presetNames(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    if (c == nullptr)
        return to_java(env, {});
    const std::string selected = c->get_selected_preset_name();
    std::vector<std::string> out{selected};
    for (const Preset &p : *c)
        if ((p.is_system || p.is_user()) && p.is_compatible && p.name != selected)
            out.push_back(p.name);
    return to_java(env, out);
}

// Compatible system presets of a type as "name\tgroup\tsubgroup" rows, for a drill-down picker:
// printers by model and nozzle variant, filaments by brand and material type, processes ungrouped.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_presetRows(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    std::vector<std::string> out;
    if (c == nullptr)
        return to_java(env, out);
    auto first = [](const DynamicPrintConfig &cfg, const char *key) {
        if (const auto *v = cfg.option<ConfigOptionStrings>(key); v != nullptr && !v->values.empty())
            return v->values.front();
        if (const auto *v = cfg.option<ConfigOptionString>(key))
            return v->value;
        return std::string();
    };
    for (const Preset &p : *c) {
        if (!(p.is_system || p.is_user()) || !p.is_compatible)
            continue;
        // Makers loaded only for user presets' parents don't add their printers to the picked maker's list.
        if (type == 0 && p.is_system && p.vendor != nullptr && !g_vendor.empty() && p.vendor->id != g_vendor)
            continue;
        std::string a, b;
        if (p.is_user()) {
            a = "User presets";
            b = type == 0 ? p.name : first(p.config, "filament_type");
        } else if (type == 0) {
            a = first(p.config, "printer_model");
            b = first(p.config, "printer_variant");
            if (!b.empty())
                b += " mm nozzle";
        } else if (type == 1) {
            a = first(p.config, "filament_vendor");
            b = first(p.config, "filament_type");
        }
        out.push_back(p.name + "\t" + (a.empty() ? "Other" : a) + "\t" + (b.empty() ? "Other" : b) + "\t" + (p.is_system ? "1" : "0") +
                      "\t" + p.label(false));
    }
    return to_java(env, out);
}

// What Orca's sidebar combos show for a preset (PlaterPresetComboBox::get_preset_name, Preset::label): its alias, which
// for a maker's filament is the name before " @" ("Generic PLA"); else the name.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_presetLabel(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string n = to_string(env, name);
    const Preset *p = c == nullptr ? nullptr : c->find_preset(n, false);
    return env->NewStringUTF(p != nullptr && !p->alias.empty() ? p->alias.c_str() : n.c_str());
}

// Whether the preset of [type] named [name] is a maker's profile (locked: edits go to a user copy).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_isSystemPreset(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const Preset *p = c == nullptr ? nullptr : c->find_preset(to_string(env, name), false);
    return p != nullptr && p->is_system;
}

// Bed of the current config: printable_area bounding box min x, min y, max x, max y, then printable_height.
// Orca's File > Import > Import Configs (MainFrame::load_config_file): user presets from .json files or Orca's
// .zip / .orca_printer / .orca_filament / .orca_bundle exports, saved to the user folder. Returns how many imported.
// Orca asks before overwriting a same-named user preset (ConfigsOverwriteConfirmDialog); the app asks first, from
// importConflicts, and passes the names answered No as [keep].
// Moves the selection, unsaved edits and filament list of [from] to [to] (a reload with more makers).
static void carry_state(PresetBundle &from, PresetBundle &to)
{
    for (int t : {0, 2, 1}) {
        PresetCollection &a = t == 0 ? static_cast<PresetCollection &>(from.printers) : t == 1 ? from.filaments : from.prints;
        PresetCollection &b = t == 0 ? static_cast<PresetCollection &>(to.printers) : t == 1 ? to.filaments : to.prints;
        const std::string name = a.get_selected_preset_name();
        if (b.find_preset(name, false) == nullptr)
            continue;
        b.select_preset_by_name(name, true);
        if (a.current_is_dirty())
            b.get_edited_preset().config = a.get_edited_preset().config;
    }
    to.filament_presets = from.filament_presets;
    to.project_config = from.project_config;
    to.update_compatible(PresetSelectCompatibleType::Never);
}

/*
 * Orca's Import Configs. Makers whose system presets the files inherit from are loaded first, so those presets are
 * not skipped. Returns one line per preset: "1\tname" imported, or "0\tname\treason" skipped.
 */
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_importConflicts(JNIEnv *env, jclass, jobjectArray paths)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (!g_bundle)
        return to_java(env, out);
    std::vector<PresetFileInfo> presets;
    for (jsize i = 0; i < env->GetArrayLength(paths); ++i) {
        auto s = jstring(env->GetObjectArrayElement(paths, i));
        read_preset_file(to_string(env, s), presets);
        env->DeleteLocalRef(s);
    }
    for (const PresetFileInfo &p : presets) {
        PresetCollection *c = collection(p.type);
        const Preset *same = c ? c->find_preset(p.name, false) : nullptr;
        if (same && !same->is_system && !same->is_default && std::find(out.begin(), out.end(), p.name) == out.end())
            out.push_back(p.name);
    }
    return to_java(env, out);
}

JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_importPresets(JNIEnv *env, jclass, jobjectArray paths, jobjectArray jkeep)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle) {
        throw_java(env, "Pick a printer first");
        return nullptr;
    }
    std::vector<std::string> files;
    std::vector<PresetFileInfo> presets;
    for (jsize i = 0; i < env->GetArrayLength(paths); ++i) {
        auto s = static_cast<jstring>(env->GetObjectArrayElement(paths, i));
        files.push_back(to_string(env, s));
        env->DeleteLocalRef(s);
        read_preset_file(files.back(), presets);
    }
    try {
        std::set<std::string> extra = g_extra_vendors;
        for (const std::string &v : parent_vendors(presets, g_vendor))
            extra.insert(v);
        if (extra != g_extra_vendors) {
            auto bundle = make_bundle(g_vendor, extra);
            carry_state(*g_bundle, *bundle);
            g_bundle = std::move(bundle);
            g_extra_vendors = std::move(extra);
        }
        auto user_names = [](PresetBundle &b) {
            std::set<std::string> out;
            for (PresetCollection *c : {static_cast<PresetCollection *>(&b.printers), static_cast<PresetCollection *>(&b.filaments),
                                        static_cast<PresetCollection *>(&b.prints)})
                for (const Preset &p : *c)
                    if (!p.is_system && !p.is_default) // user presets, imported bundles included
                        out.insert(p.name);
            return out;
        };
        std::set<std::string> keep;
        for (jsize i = 0; i < env->GetArrayLength(jkeep); ++i) {
            auto s = jstring(env->GetObjectArrayElement(jkeep, i));
            keep.insert(to_string(env, s));
            env->DeleteLocalRef(s);
        }
        const std::set<std::string> before = user_names(*g_bundle);
        AppConfig config;
        // The callback's answer indexes Orca's {No, Yes, No to all, Yes to all}.
        PresetsConfigSubstitutions subs = g_bundle->import_presets(files, [&keep](const std::string &name) { return keep.count(name) ? 0 : 1; },
                                                                   ForwardCompatibilitySubstitutionRule::Enable, config);
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);
        const std::set<std::string> after = user_names(*g_bundle);
        std::vector<std::string> out;
        for (const PresetFileInfo &p : presets) {
            if (keep.count(p.name)) {
                out.push_back("0\t" + p.name + "\tkept the existing preset");
                continue;
            }
            // Present afterwards (new, or overwritten: "Yes to all"); bundled presets get a canonical name containing it.
            bool ok = after.count(p.name) > 0;
            if (!ok)
                for (const std::string &n : after)
                    if (before.count(n) == 0 && n.find(p.name) != std::string::npos) { ok = true; break; }
            if (ok) {
                out.push_back("1\t" + p.name);
                continue;
            }
            std::string why = "could not be read";
            PresetCollection *c = collection(p.type);
            if (const Preset *same = c ? c->find_preset(p.name, false) : nullptr; same && (same->is_system || same->is_default))
                why = "a system preset has the same name";
            else if (!p.inherits.empty() && (c == nullptr || c->find_preset2(p.inherits, true) == nullptr))
                why = "its parent \"" + p.inherits + "\" is not in this app's profiles";
            out.push_back("0\t" + p.name + "\t" + why);
        }
        size_t changed = 0;
        for (const auto &s : subs)
            changed += s.substitutions.size();
        if (changed > 0)
            out.push_back("2\t" + std::to_string(changed));
        return to_java(env, out);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

// Orca's Export Configs (PresetBundle::export_current_configs): the selected printer, process and filament presets
// that are not system ones, saved as .json files in [dir] (as edited: unsaved changes included is Orca's "false").
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_exportPresets(JNIEnv *env, jclass, jstring dir)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> files;
    if (g_bundle) {
        try {
            files = g_bundle->export_current_configs(to_string(env, dir), [](const std::string &) { return 3; }, false);
        } catch (const std::exception &e) {
            throw_java(env, e.what());
            return nullptr;
        }
    }
    jobjectArray arr = env->NewObjectArray(jsize(files.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < files.size(); ++i) {
        jstring s = env->NewStringUTF(files[i].c_str());
        env->SetObjectArrayElement(arr, jsize(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

// Orca's Edit > Delete all: every object goes; plates and settings stay.
// ---- settings editor ----

// For each key: fields separated by \x1e (key, type, label, sidetext, tooltip, mode, min, max, enum values, enum labels,
// gui type, multiline/code flag); list fields separated by \x1f. Empty string for keys libslic3r does not know.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_optionDefs(JNIEnv *env, jclass, jobjectArray keys)
{
    std::vector<std::string> out;
    const jsize n = env->GetArrayLength(keys);
    for (jsize i = 0; i < n; ++i) {
        auto js = jstring(env->GetObjectArrayElement(keys, i));
        const std::string key = to_string(env, js);
        env->DeleteLocalRef(js);
        const ConfigOptionDef *d = print_config_def.get(key);
        if (d == nullptr) {
            out.emplace_back();
            continue;
        }
        const char S = '\x1e';
        std::ostringstream ss;
        ss << key << S << int(d->type & ~coVectorType) << S << one_line(d->label.empty() ? d->full_label : d->label) << S
           << one_line(d->sidetext) << S << one_line(d->tooltip) << S << int(d->mode) << S << d->min << S << d->max << S
           << join_clean(d->enum_values) << S << join_clean(d->enum_labels)
           << S << int(d->gui_type) << S << ((d->multiline || d->is_code || d->full_width || edited_whole(*d)) ? 1 : 0);
        out.push_back(ss.str());
    }
    return to_java(env, out);
}

// Current values of keys in the edited preset of type, plus a parallel dirty flag ("1"/"0") after a \x1e.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_optionValues(JNIEnv *env, jclass, jint type, jobjectArray keys)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    PresetCollection *c = collection(type);
    const jsize n = env->GetArrayLength(keys);
    for (jsize i = 0; i < n; ++i) {
        auto js = jstring(env->GetObjectArrayElement(keys, i));
        const std::string key = to_string(env, js);
        env->DeleteLocalRef(js);
        const ConfigOptionDef *d = print_config_def.get(key);
        if (c == nullptr || d == nullptr || !c->get_edited_preset().config.has(key)) {
            out.emplace_back();
            continue;
        }
        const ConfigOption *edited = c->get_edited_preset().config.option(key);
        const ConfigOption *saved = c->get_selected_preset().config.option(key);
        const bool dirty = saved == nullptr || !(*edited == *saved);
        out.push_back(option_text(c->get_edited_preset().config, *d, 0) + '\x1e' + (dirty ? "1" : "0"));
    }
    return to_java(env, out);
}

// Sets one option of the edited preset (element 0 of per-extruder/filament values).
// shortcut: edits element 0 only, upgrade with multi-extruder/multi-filament (phase H).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setOption(JNIEnv *env, jclass, jint type, jstring key, jstring value)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string k = to_string(env, key);
    const ConfigOptionDef *d = print_config_def.get(k);
    if (c == nullptr || d == nullptr)
        return throw_java(env, "Unknown setting");
    try {
        DynamicPrintConfig cfg = c->get_edited_preset().config; // edit a copy: a bad value must not half-apply
        set_option_text(cfg, *d, 0, to_string(env, value));
        c->get_edited_preset().config = std::move(cfg);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

// Puts one option (or, with key null, every option) of the edited preset back to the saved preset's value.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_revertOption(JNIEnv *env, jclass, jint type, jstring key)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    if (c == nullptr)
        return;
    if (key == nullptr)
        return c->discard_current_changes();
    const std::string k = to_string(env, key);
    if (const ConfigOption *saved = c->get_selected_preset().config.option(k))
        c->get_edited_preset().config.set_key_value(k, saved->clone());
}

// Number of options changed from the saved preset.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_dirtyCount(JNIEnv *, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    return c == nullptr ? 0 : jint(c->current_dirty_options().size());
}

// UnsavedChangesDialog's list: each setting changed from the saved preset as key, label, saved value, edited value
// (separated by \x1e; values on one line, as the editor's first field).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_dirtyOptions(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (PresetCollection *c = collection(type))
        for (const std::string &key : c->current_dirty_options())
            // Only settings, as Orca's dialog lists its tabs' options: not the bookkeeping ones (print_settings_id...).
            if (const ConfigOptionDef *d = print_config_def.get(key); d != nullptr && !(d->label.empty() && d->full_label.empty())) {
                const char S = '\x1e';
                out.push_back(key + S + one_line(d->full_label.empty() ? d->label : d->full_label) + S +
                              one_line(option_text(c->get_selected_preset().config, *d, 0)) + S +
                              one_line(option_text(c->get_edited_preset().config, *d, 0)));
            }
    return to_java(env, out);
}

// Tab::cache_config_diff: the edited values of [keys] (process 2 or filament 1), put on the presets the next printer
// selection picks (Tab::apply_config_from_cache), as Orca's Transfer on a printer change. Empty keys clear it.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_cacheTransfer(JNIEnv *env, jclass, jint type, jobjectArray keys)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    if (c == nullptr || type < 1 || type > 2)
        return;
    g_transfer[type].clear();
    g_transfer[type].apply_only(c->get_edited_preset().config, from_java(env, keys));
}

// Saves the edited preset of type as a user preset named name (Orca's "Save as") and selects it.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_savePreset(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string n = to_string(env, name);
    if (c == nullptr)
        return throw_java(env, "No printer selected");
    if (n.empty() || n.find_first_of("<>:/\\|?*\"") != std::string::npos)
        return throw_java(env, "The name must not be empty or contain any of <>:/\\|?*\"");
    if (const Preset *existing = c->find_preset(n, false); existing != nullptr && !existing->is_user())
        return throw_java(env, "A system preset has this name");
    const Preset::Type t = type == 0 ? Preset::TYPE_PRINTER : type == 1 ? Preset::TYPE_FILAMENT : Preset::TYPE_PRINT;
    try {
        const std::vector<std::string> before = g_bundle->filament_presets;
        g_bundle->save_changes_for_preset(n, t, {});
        if (type == 1 && g_edit_filament < before.size()) { // it set filament 1: the saved preset is the edited one's
            g_bundle->filament_presets = before;
            g_bundle->filament_presets[g_edit_filament] = c->get_selected_preset_name();
        }
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

// Deletes the selected user preset (and its file). Returns the preset it was based on, for the caller to select.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_deletePreset(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string parent = c == nullptr ? std::string() : c->get_selected_preset().inherits();
    if (c == nullptr || !c->get_selected_preset().is_user() || !c->delete_current_preset()) {
        throw_java(env, "Only your own presets can be deleted, and not while other presets are based on them");
        return nullptr;
    }
    return env->NewStringUTF(parent.c_str());
}

// Whether the selected preset of type is one of the user's own (can be overwritten or deleted).
// The name to remember for the next start: a project's preset ("name(file.3mf)", gone once the app restarts) gives its
// system parent; "" when that is not loaded either (a project for another vendor's printer).
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_restorableName(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    if (c == nullptr)
        return env->NewStringUTF("");
    const Preset *first = type == 1 && g_edit_filament != 0 && !g_bundle->filament_presets.empty()
                              ? c->find_preset(g_bundle->filament_presets.front(), false) : nullptr;
    const Preset &p = first != nullptr ? *first : c->get_selected_preset(); // the next start restores filament 1
    if (!p.is_external && !p.is_project_embedded)
        return env->NewStringUTF(p.is_default ? "" : p.name.c_str());
    const Preset *parent = c->get_preset_parent(p);
    return env->NewStringUTF(parent != nullptr && !parent->is_default ? parent->name.c_str() : "");
}

// Whether any preset of [type] has [name] (compatible with the printer or not), so a new one does not overwrite it.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_presetExists(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    return c != nullptr && c->find_preset(to_string(env, name), false) != nullptr;
}

JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_isUserPreset(JNIEnv *, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    return c != nullptr && c->get_selected_preset().is_user();
}

// Orca's greyed-out / hidden rules for the edited process preset: one "key\x1efield on\x1eline shown\x1ereason" per key
// the rules switched off (later calls win, as in Orca). Like Orca, the rules may also fix a few dependent values.
// Filament and printer: TabFilament/TabPrinter::toggle_options.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_settingToggles(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (!g_bundle || type < 0 || type > 2)
        return to_java(env, out);
    struct State { bool field = true, line = true; std::string reason; };
    std::map<std::string, State> states;
    auto record = [&states](bool is_line) {
        return [&states, is_line](const std::string &key, bool on, int, const std::string &reason) {
            State &st = states[key];
            (is_line ? st.line : st.field) = on;
            if (!on)
                st.reason = reason;
        };
    };
    try {
        if (type == 2) {
            g_toggle_bundle = g_bundle.get();
            GUI::ConfigManipulation(record(false), record(true)).toggle_print_fff_options(&g_bundle->prints.get_edited_preset().config, 0, true);
        } else
            GUI::toggle_tab_options(type, g_bundle.get(), record(false), record(true));
    } catch (const std::exception &e) {
        BOOST_LOG_TRIVIAL(error) << "setting toggles: " << e.what();
    }
    g_toggle_bundle = nullptr;
    for (const auto &[key, st] : states)
        if (!st.field || !st.line)
            out.push_back(key + '\x1e' + (st.field ? "1" : "0") + '\x1e' + (st.line ? "1" : "0") + '\x1e' + one_line(st.reason));
    return to_java(env, out);
}

} // extern "C"
