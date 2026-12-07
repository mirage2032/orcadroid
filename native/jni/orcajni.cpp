// JNI bridge: app.orcadroid.Native <-> libslic3r.
// One model + print held natively; Kotlin calls these from a single background thread.
#include "config_toggles.hpp"
#include "preview.hpp"
#include "libslic3r/Format/bbs_3mf.hpp"
#include "libslic3r/Format/STL.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/GCode/WipeTower.hpp"
#include "libslic3r/GCode/WipeTowerEstimate.hpp"
#include "libslic3r/BuildVolume.hpp"
#include "libslic3r/CutUtils.hpp"
#include "libslic3r/Measure.hpp"
#include "libslic3r/BrimEarsPoint.hpp"
#include "libslic3r/LayOnFace.hpp"
#include "libslic3r/calib.hpp"
#include "libslic3r/Flow.hpp"
#include "libslic3r/ClipperUtils.hpp"
#include "libslic3r/TriangleMeshSlicer.hpp"
#include "libslic3r/Emboss.hpp"
#include "libslic3r/EmbossShape.hpp"
#include "libslic3r/NSVGUtils.hpp"
#include "libslic3r/TextConfiguration.hpp"
#include <boost/nowide/convert.hpp>
#include "libslic3r/MeshBoolean.hpp"
#include "libslic3r/QuadricEdgeCollapse.hpp"
#include "libslic3r/Geometry.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/TriangleSelector.hpp"
#include "libslic3r/Format/DRC.hpp"
#include <queue>
#include <set>
#include "libslic3r/ModelArrange.hpp"
#include "libslic3r/Orient.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/GCode/Thumbnails.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/Slicing.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"
#include "libslic3r/miniz_extension.hpp"
#include <nlohmann/json.hpp>
#include <boost/nowide/fstream.hpp>

#include <jni.h>

#include <boost/algorithm/string/predicate.hpp>
#include <boost/filesystem.hpp>
#include <boost/log/trivial.hpp>

#include <exception>
#include <map>
#include <memory>
#include <algorithm>
#include <sstream>
#include <boost/algorithm/string/classification.hpp>
#include <boost/algorithm/string/split.hpp>
#include <boost/algorithm/string/join.hpp>
#include <mutex>
#include <array>
#include <deque>
#include <limits>
#include <optional>
#include <string>

using namespace Slic3r;

extern Slic3r::PresetBundle *g_toggle_bundle; // config_toggles.cpp

namespace {
std::mutex g_mutex;
Model g_model;
// Undo/redo: whole-model snapshots, like Orca's Ctrl+Z/Ctrl+Y stack. g_mutex held.
// A Model copy shares its meshes (ModelVolume holds them by shared_ptr), so a step costs the object tree, configs and
// painted facets only. shortcut: capped by count; Orca's UndoRedo caps by memory. Revisit with painting (phase H), whose
// facet data is copied per step.
constexpr size_t UNDO_LIMIT = 30;
std::deque<Model> g_undo, g_redo;
// Orca's calibration state (Print::set_calib_params), set by the Calibration menu and cleared by any file load, as
// Plater::priv::load_files does. Applied to each slice.
Calib_Params g_calib;
// While set (Native.batch), edits take no snapshot of their own: a group action is one undo step.
static bool g_batch = false;

void push_undo()
{
    if (g_batch)
        return;
    g_undo.push_back(g_model);
    if (g_undo.size() > UNDO_LIMIT)
        g_undo.pop_front();
    g_redo.clear();
}
// Slicing progress, written by Orca's status callback (any thread), polled by the UI.
std::mutex g_progress_mutex;
int g_progress = 0;
std::string g_progress_text;
// The Print being processed, for cancelSlice(); guarded by g_progress_mutex.
Print *g_active_print = nullptr;

// Profiles of the chosen vendor plus OrcaFilamentLibrary; null until loadVendor().
std::unique_ptr<PresetBundle> g_bundle;
// G-code thumbnails for the next slice, rendered by the app (Native.setThumbnails).
static std::vector<ThumbnailData> g_thumbnails;

PresetCollection *collection(int type)
{
    if (!g_bundle)
        return nullptr;
    switch (type) {
    case 0: return &g_bundle->printers;
    case 1: return &g_bundle->filaments;
    case 2: return &g_bundle->prints;
    default: return nullptr;
    }
}

// Print config: the selected printer/filament/process, or Orca's defaults before any printer is chosen.
DynamicPrintConfig current_config()
{
    if (g_bundle)
        return g_bundle->full_config();
    DynamicPrintConfig config = DynamicPrintConfig::full_print_config();
    // Orca's bare defaults fail validation (relative E without G92 E0).
    config.set_deserialize_strict({{"layer_change_gcode", "G92 E0"}});
    return config;
}

Vec2d bed_center()
{
    const BoundingBoxf bb(current_config().option<ConfigOptionPoints>("printable_area")->values);
    return bb.center();
}

jobjectArray to_java(JNIEnv *env, const std::vector<std::string> &v)
{
    jobjectArray arr = env->NewObjectArray(jsize(v.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < v.size(); ++i) {
        jstring s = env->NewStringUTF(v[i].c_str());
        env->SetObjectArrayElement(arr, jsize(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

std::string to_string(JNIEnv *env, jstring s)
{
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

void throw_java(JNIEnv *env, const char *msg)
{
    env->ThrowNew(env->FindClass("java/lang/RuntimeException"), msg);
}

// Settings editor: options edited as one text (lists, polygons) rather than one element per extruder/filament.
bool edited_whole(const ConfigOptionDef &def)
{
    switch (def.type) {
    case coPoints: case coPointsGroups: case coIntsGroups: return true;
    case coStrings:
        return def.opt_key == "compatible_printers" || def.opt_key == "compatible_prints" || def.gui_flags == "serialized" ||
               def.gui_type == ConfigOptionDef::GUIType::plugin_picker;
    default: return false;
    }
}

// Value of key as the editor shows it: element idx of per-extruder/filament vectors, else the whole value.
std::string option_text(const DynamicPrintConfig &cfg, const ConfigOptionDef &def, int idx)
{
    const ConfigOption *opt = cfg.option(def.opt_key);
    if (opt == nullptr)
        return {};
    if (def.type == coStrings && edited_whole(def))
        return boost::algorithm::join(static_cast<const ConfigOptionStrings *>(opt)->values, "\n");
    if (!opt->is_vector() || edited_whole(def))
        return opt->serialize();
    std::vector<std::string> v = static_cast<const ConfigOptionVectorBase *>(opt)->vserialize();
    return v.empty() ? std::string() : v[std::min(size_t(std::max(idx, 0)), v.size() - 1)];
}

// Sets key from the editor's text (inverse of option_text). Throws on values Orca would reject.
void set_option_text(DynamicPrintConfig &cfg, const ConfigOptionDef &def, int idx, const std::string &text)
{
    const ConfigOption *opt = cfg.option(def.opt_key);
    if (def.type == coStrings && edited_whole(def)) {
        std::vector<std::string> lines;
        boost::algorithm::split(lines, text, boost::is_any_of("\n"));
        lines.erase(std::remove_if(lines.begin(), lines.end(), [](const std::string &l) { return l.empty(); }), lines.end());
        cfg.set_key_value(def.opt_key, new ConfigOptionStrings(lines));
        return;
    }
    if (opt == nullptr || !opt->is_vector() || edited_whole(def))
        return cfg.set_deserialize_strict(def.opt_key, text);
    std::vector<std::string> v = static_cast<const ConfigOptionVectorBase *>(opt)->vserialize();
    if (v.empty())
        v.push_back(text);
    v[std::min(size_t(std::max(idx, 0)), v.size() - 1)] = text;
    cfg.set_deserialize_strict(def.opt_key, def.type == coStrings ? escape_strings_cstyle(v) : boost::algorithm::join(v, ","));
}

std::string one_line(std::string s)
{
    std::replace(s.begin(), s.end(), '\x1e', ' ');
    std::replace(s.begin(), s.end(), '\x1f', ' ');
    return s;
}
std::string join_clean(const std::vector<std::string> &items)
{
    std::vector<std::string> clean;
    for (const std::string &i : items)
        clean.push_back(one_line(i));
    return boost::algorithm::join(clean, "\x1f");
}
} // namespace

// Plater.cpp's set_config_values: every extruder's value of a vector option.
template<class T, class Opt> static void set_config_values(DynamicPrintConfig *config, const std::string &key, T value)
{
    if (auto *opt = config->option<Opt>(key))
        for (auto &v : opt->values)
            v = value;
}

extern "C" {

static void pa_pattern_gcode(const DynamicPrintConfig &config); // the PA pattern's plate G-code, before each slice
static void reset_wipe_towers(); // a new printer: every plate's prime tower back to Orca's default place
static void store_wipe_tower_positions(); // the towers into Orca's project wipe_tower_x/y, before saving

// Must be called once before anything else: Orca writes logs/data and temp files here (Android has no /tmp);
// resourcesDir holds profiles/ (unpacked from the APK).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_init(JNIEnv *env, jclass, jstring dataDir, jstring tmpDir,
                                                      jstring resourcesDir)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    set_data_dir(to_string(env, dataDir));
    set_temporary_dir(to_string(env, tmpDir));
    set_resources_dir(to_string(env, resourcesDir));
}

// Vendor names with bundled profiles (resources/profiles/<vendor>.json), sorted.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_listVendors(JNIEnv *env, jclass)
{
    namespace fs = boost::filesystem;
    std::vector<std::string> out;
    for (const fs::directory_entry &e : fs::directory_iterator(fs::path(resources_dir()) / PRESET_PROFILES_DIR)) {
        const std::string stem = e.path().stem().string();
        if (e.path().extension() == ".json" && stem != std::string(PresetBundle::ORCA_FILAMENT_LIBRARY) && stem != "blacklist" &&
            fs::is_directory(e.path().parent_path() / stem))
            out.push_back(stem);
    }
    std::sort(out.begin(), out.end(), [](const std::string &a, const std::string &b) {
        return boost::algorithm::ilexicographical_compare(a, b);
    });
    return to_java(env, out);
}

// ---- Makers of user presets. Orca loads every vendor's profiles; here only the picked one (and the shared filament
// library) is loaded, to keep start-up and memory small. A user preset (imported from Orca on a PC) based on another
// maker's system preset would then miss its parent and be skipped, so the makers user presets depend on are loaded too.
static std::string g_vendor;                 // the maker picked in the printer picker
static std::set<std::string> g_extra_vendors; // makers loaded only because user presets inherit from them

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
static size_t g_edit_filament = 0;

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
        pick(g_bundle->prints, pc.opt_string("default_print_profile"));
        const auto *fil = pc.option<ConfigOptionStrings>("default_filament_profile");
        pick(g_bundle->filaments, fil != nullptr && !fil->values.empty() ? fil->values.front() : std::string());
        g_bundle->update_compatible(PresetSelectCompatibleType::Always); // filaments can depend on the process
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
        out.push_back(p.name + "\t" + (a.empty() ? "Other" : a) + "\t" + (b.empty() ? "Other" : b) + "\t" + (p.is_system ? "1" : "0"));
    }
    return to_java(env, out);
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
// ---- Plates: Orca's PartPlateList layout. Plate i sits in a grid of compute_colum_count(count) columns, a plate
// width plus a fifth apart (LOGICAL_PART_PLATE_GAP), rows going towards -Y. An instance belongs to the plate under
// its bounding box centre. shortcut: plate count and the current plate are not in the undo snapshots.
static int g_plate_count = 1;
// Orca's plate settings (PartPlate::m_config: curr_bed_type, print_sequence, spiral_mode; unset = as the process) and
// plate names, per plate; resized lazily to g_plate_count.
static std::vector<DynamicPrintConfig> g_plate_configs;
static std::vector<std::string> g_plate_names;
// Prime tower position per plate (plate-local mm), once dragged or loaded from a project; unset = Orca's default
// corner. Orca keeps these as the project's wipe_tower_x/y lists, which is how projects carry them.
static std::vector<std::optional<Vec2d>> g_tower_pos;
static void reset_wipe_towers() { g_tower_pos.assign(g_tower_pos.size(), std::nullopt); }
static void sync_plate_settings()
{
    g_plate_configs.resize(size_t(g_plate_count));
    g_plate_names.resize(size_t(g_plate_count));
    g_tower_pos.resize(size_t(g_plate_count));
}
static int g_current_plate = 0;

static int plate_columns(int count)
{
    const float value = std::sqrt(float(count)), round_value = std::round(value);
    return value > round_value ? int(round_value) + 1 : int(round_value);
}

static BoundingBoxf bed_box() { return BoundingBoxf(current_config().option<ConfigOptionPoints>("printable_area")->values); }

static Vec2d plate_origin(const BoundingBoxf &bed, int i, int count = g_plate_count)
{
    const int cols = plate_columns(count);
    return Vec2d((i % cols) * bed.size().x() * 1.2, -(i / cols) * bed.size().y() * 1.2);
}

static int plate_of(const BoundingBoxf &bed, const ModelObject &mo, size_t inst = 0)
{
    const Vec3d c = mo.instance_bounding_box(inst).center();
    for (int p = 0; p < g_plate_count; ++p) {
        const Vec2d o = plate_origin(bed, p);
        if (c.x() >= bed.min.x() + o.x() && c.x() <= bed.max.x() + o.x() && c.y() >= bed.min.y() + o.y() && c.y() <= bed.max.y() + o.y())
            return p;
    }
    return -1;
}

// Changes the plate count; objects keep their plate when the grid reflows (PartPlate::set_pos moves them).
static void set_plate_count(int count)
{
    const BoundingBoxf bed = bed_box();
    std::vector<std::pair<ModelInstance *, int>> on;
    for (ModelObject *mo : g_model.objects)
        for (size_t i = 0; i < mo->instances.size(); ++i)
            on.emplace_back(mo->instances[i], plate_of(bed, *mo, i));
    const int old = g_plate_count;
    for (auto &[mi, p] : on)
        if (p >= 0) {
            const Vec2d d = plate_origin(bed, p, count) - plate_origin(bed, p, old);
            mi->set_offset(mi->get_offset() + Vec3d(d.x(), d.y(), 0.));
            mi->get_object()->invalidate_bounding_box();
        }
    g_plate_count = count;
    g_current_plate = std::min(g_current_plate, count - 1);
}

// "count, current, then min x, min y, max x, max y of each plate" (mm).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_plates(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const BoundingBoxf bed = bed_box();
    std::vector<float> out{float(g_plate_count), float(g_current_plate)};
    for (int p = 0; p < g_plate_count; ++p) {
        const Vec2d o = plate_origin(bed, p);
        out.insert(out.end(), {float(bed.min.x() + o.x()), float(bed.min.y() + o.y()), float(bed.max.x() + o.x()), float(bed.max.y() + o.y())});
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// GLCanvas3D's ObjectClashed check, live in Prepare: names of the objects laid over their plate's boundary or taller
// than the printer (ModelInstancePVS_Partly_Outside against the plate under them). Objects off every plate are fine.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_clashes(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> names;
    const DynamicPrintConfig config = current_config();
    const BoundingBoxf bed = bed_box();
    for (int p = 0; p < g_plate_count; ++p) {
        const Vec2d o = plate_origin(bed, p);
        Pointfs shape = config.option<ConfigOptionPoints>("printable_area")->values;
        for (Vec2d &pt : shape)
            pt += o;
        g_model.update_print_volume_state(BuildVolume(shape, config.opt_float("printable_height"), {}, {}));
        for (const ModelObject *mo : g_model.objects)
            for (size_t i = 0; i < mo->instances.size(); ++i)
                if (mo->instances[i]->print_volume_state == ModelInstancePVS_Partly_Outside && plate_of(bed, *mo, i) == p &&
                    std::find(names.begin(), names.end(), mo->name) == names.end())
                    names.push_back(mo->name);
    }
    return to_java(env, names);
}

// Orca's "Add plate": a new empty plate after the last; it becomes the current one.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_addPlate(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    set_plate_count(g_plate_count + 1);
    g_current_plate = g_plate_count - 1;
}

// Orca's "Delete plate": removes the plate with its objects; later plates move up. The last plate cannot go.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deletePlate(JNIEnv *env, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_plate_count <= 1 || plate < 0 || plate >= g_plate_count)
        return throw_java(env, "Cannot delete this plate");
    push_undo();
    const BoundingBoxf bed = bed_box();
    // Objects on the plate go; those on later plates take the place of the one before.
    std::vector<std::pair<ModelObject *, int>> plates_of;
    for (ModelObject *mo : g_model.objects)
        plates_of.emplace_back(mo, plate_of(bed, *mo));
    for (size_t i = g_model.objects.size(); i-- > 0;)
        if (plates_of[i].second == plate)
            g_model.delete_object(i);
    std::vector<std::pair<ModelObject *, Vec2d>> moves;
    for (auto &[mo, p] : plates_of)
        if (p > plate)
            moves.emplace_back(mo, plate_origin(bed, p - 1, g_plate_count - 1) - plate_origin(bed, p));
    for (auto &[mo, d] : moves)
        if (std::find(g_model.objects.begin(), g_model.objects.end(), mo) != g_model.objects.end()) {
            for (ModelInstance *mi : mo->instances)
                mi->set_offset(mi->get_offset() + Vec3d(d.x(), d.y(), 0.));
            mo->invalidate_bounding_box();
        }
    sync_plate_settings();
    g_plate_configs.erase(g_plate_configs.begin() + plate);
    g_plate_names.erase(g_plate_names.begin() + plate);
    g_tower_pos.erase(g_tower_pos.begin() + plate);
    g_plate_count -= 1;
    g_current_plate = std::min(g_current_plate, g_plate_count - 1);
}

// Orca's Plate Settings dialog: name, then bed type, print sequence and spiral vase as config text ("" = same as global).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_plateSettings(JNIEnv *env, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    sync_plate_settings();
    std::vector<std::string> out(4);
    if (plate >= 0 && plate < g_plate_count) {
        const DynamicPrintConfig &c = g_plate_configs[plate];
        out[0] = g_plate_names[plate];
        int i = 1;
        for (const char *k : {"curr_bed_type", "print_sequence", "spiral_mode"})
            out[i++] = c.has(k) ? c.opt_serialize(k) : std::string();
    }
    return to_java(env, out);
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_setPlateSettings(JNIEnv *env, jclass, jint plate, jobjectArray values)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    sync_plate_settings();
    if (plate < 0 || plate >= g_plate_count || env->GetArrayLength(values) < 4)
        return throw_java(env, "Bad plate");
    auto get = [&](int i) { auto *j = static_cast<jstring>(env->GetObjectArrayElement(values, i)); std::string v = to_string(env, j); env->DeleteLocalRef(j); return v; };
    try {
        DynamicPrintConfig c = g_plate_configs[plate];
        int i = 1;
        for (const char *k : {"curr_bed_type", "print_sequence", "spiral_mode"}) {
            const std::string v = get(i++);
            if (v.empty())
                c.erase(k);
            else
                c.set_deserialize_strict(k, v);
        }
        g_plate_configs[plate] = std::move(c);
        g_plate_names[plate] = get(0);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_selectPlate(JNIEnv *, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate >= 0 && plate < g_plate_count)
        g_current_plate = plate;
}

// Plate under object obj's first instance, or -1 when it is off every plate.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_objectPlate(JNIEnv *, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return -1;
    return plate_of(bed_box(), *g_model.objects[obj]);
}

JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_bed(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const DynamicPrintConfig config = current_config();
    const BoundingBoxf bb(config.option<ConfigOptionPoints>("printable_area")->values);
    const float out[5] = {float(bb.min.x()), float(bb.min.y()), float(bb.max.x()), float(bb.max.y()),
                          float(config.opt_float("printable_height"))};
    jfloatArray arr = env->NewFloatArray(5);
    env->SetFloatArrayRegion(arr, 0, 5, out);
    return arr;
}

// Starts (true: one snapshot now) or ends a batch of edits that make one undo step, as Orca's TakeSnapshot over a
// multi-selection action.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_batch(JNIEnv *, jclass, jboolean on)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (on) {
        g_batch = false;
        push_undo();
    }
    g_batch = on;
}

// Snapshot before an edit made from Kotlin (pose changes); the other edits here take their own.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_snapshot(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    push_undo();
}

// Steps back (redo = false) or forward through the snapshots. Returns false when there is nothing to step to.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_undo(JNIEnv *, jclass, jboolean redo)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    auto &from = redo ? g_redo : g_undo;
    auto &to = redo ? g_undo : g_redo;
    if (from.empty())
        return JNI_FALSE;
    to.push_back(std::move(g_model));
    g_model = std::move(from.back());
    from.pop_back();
    return JNI_TRUE;
}

// "undo count\tredo count", for enabling the buttons.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_undoState(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF((std::to_string(g_undo.size()) + '\t' + std::to_string(g_redo.size())).c_str());
}

// Loads STL/OBJ/3MF. Returns the object count, negated when the file was an Orca/Bambu project whose settings
// replaced the selected presets (the UI then re-reads them).
// A project keeps its object positions and settings, as Orca's Open project (load_files with model and config);
// other files are centered on the bed.
// [geometryOnly]: Orca's "Import geometry only" for a project 3MF: its objects without its settings, centered like an STL.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_loadModel(JNIEnv *env, jclass, jstring path, jboolean geometryOnly)
{
    int project_plates = 1;
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        const std::string file = to_string(env, path);
        DynamicPrintConfig config;
        bool project = false;
        Model loaded;
        if (boost::algorithm::iends_with(file, ".3mf")) {
            ConfigSubstitutionContext substitutions(ForwardCompatibilitySubstitutionRule::Enable);
            En3mfType type = En3mfType::From_BBS;
            PlateDataPtrs plates;
            std::vector<Preset *> project_presets;
            Semver version;
            loaded = Model::read_from_archive(file, &config, &substitutions, type,
                                              geometryOnly ? LoadStrategy::LoadModel : LoadStrategy::LoadModel | LoadStrategy::LoadConfig,
                                              &plates, &project_presets, &version);
            // Orca stores world positions, so objects land on their plates once the grid has as many plates.
            project_plates = std::max<int>(1, int(plates.size()));
            if (!geometryOnly) {
                g_plate_configs.assign(size_t(project_plates), DynamicPrintConfig());
                g_plate_names.assign(size_t(project_plates), std::string());
                for (size_t p = 0; p < plates.size(); ++p) {
                    g_plate_configs[p] = plates[p]->config;
                    g_plate_names[p] = plates[p]->plate_name;
                }
            }
            release_PlateData_list(plates);
            project = g_bundle && type != En3mfType::From_Prusa && !config.empty();
            if (project) {
                // User presets saved inside the project, then the project's settings, as Plater::priv::load_files.
                if (!project_presets.empty())
                    g_bundle->load_project_embedded_presets(project_presets, ForwardCompatibilitySubstitutionRule::Enable);
                DynamicPrintConfig full;
                full.apply(static_cast<const ConfigBase &>(FullPrintConfig::defaults()));
                full += std::move(config);
                g_bundle->load_config_model(file, std::move(full), version);
                // The towers where the project had them (Orca saves every plate's).
                g_tower_pos.assign(size_t(project_plates), std::nullopt);
                g_edit_filament = 0; // the project's filament 1 is the selection
                const auto *wx = g_bundle->project_config.option<ConfigOptionFloats>("wipe_tower_x");
                const auto *wy = g_bundle->project_config.option<ConfigOptionFloats>("wipe_tower_y");
                if (wx && wy)
                    for (size_t p = 0; p < g_tower_pos.size() && p < wx->values.size() && p < wy->values.size(); ++p)
                        g_tower_pos[p] = Vec2d(wx->values[p], wy->values[p]);
            }
            for (Preset *p : project_presets)
                delete p;
        } else
            loaded = Model::read_from_file(file, nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
        for (ModelObject *mo : loaded.objects)
            if (mo->instances.empty())
                mo->add_instance();
        push_undo();
        g_model = std::move(loaded);
        g_calib = Calib_Params(); // "SoftFever: ugly fix so we can exist pa calib mode"
        if (project) {
            g_plate_count = project_plates;
            g_current_plate = 0;
        } else {
            const Vec2d o = plate_origin(bed_box(), g_current_plate);
            g_model.center_instances_around_point(bed_center() + o);
        }
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return project ? -jint(g_model.objects.size()) : jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Where new objects land on the current plate: its centre when the plate is empty, else the nearest free spot
// (Plater::priv::load_model_objects, CloneDialog).
// shortcut: Orca's get_nearest_empty_cell scans the canvas; this tries spots around the centre, a footprint plus
// 5 mm apart, ring by ring, and keeps the nearest that overlaps nothing on the plate.
struct FreeSpots {
    BoundingBoxf bed = bed_box();
    Vec2d o = plate_origin(bed, g_current_plate), centre = bed.center() + o;
    std::vector<BoundingBoxf> taken;

    static BoundingBoxf footprint(const ModelObject &mo, size_t i)
    {
        const BoundingBoxf3 b = mo.instance_bounding_box(i);
        return BoundingBoxf(Vec2d(b.min.x(), b.min.y()), Vec2d(b.max.x(), b.max.y()));
    }

    FreeSpots()
    {
        for (const ModelObject *mo : g_model.objects)
            for (size_t i = 0; i < mo->instances.size(); ++i)
                if (plate_of(bed, *mo, i) == g_current_plate)
                    taken.push_back(footprint(*mo, i));
    }

    // Moves instance i of mo to a free spot and keeps that spot taken. No room: the plate centre, left to Arrange.
    void place(ModelObject &mo, size_t i)
    {
        ModelInstance *inst = mo.instances[i];
        mo.invalidate_bounding_box();
        const BoundingBoxf f = footprint(mo, i);
        const Vec2d size = f.size();
        const double gap = 5.;
        auto free_at = [&](const Vec2d &c) {
            const BoundingBoxf b(c - size / 2 - Vec2d(gap, gap), c + size / 2 + Vec2d(gap, gap));
            if (b.min.x() < bed.min.x() + o.x() || b.min.y() < bed.min.y() + o.y() ||
                b.max.x() > bed.max.x() + o.x() || b.max.y() > bed.max.y() + o.y())
                return false;
            for (const BoundingBoxf &t : taken)
                if (b.min.x() < t.max.x() && t.min.x() < b.max.x() && b.min.y() < t.max.y() && t.min.y() < b.max.y())
                    return false;
            return true;
        };
        Vec2d best = centre;
        bool found = taken.empty();
        const Vec2d step = size + Vec2d(gap, gap);
        for (int r = 1; !found && r < 20; ++r) {
            double best_d = 1e30;
            for (int dx = -r; dx <= r; ++dx)
                for (int dy = -r; dy <= r; ++dy) {
                    if (std::max(std::abs(dx), std::abs(dy)) != r)
                        continue;
                    const Vec2d c = centre + Vec2d(dx * step.x(), dy * step.y());
                    if ((c - centre).squaredNorm() < best_d && free_at(c)) {
                        best = c; best_d = (c - centre).squaredNorm(); found = true;
                    }
                }
        }
        inst->set_offset(inst->get_offset() + Vec3d(best.x() - f.center().x(), best.y() - f.center().y(), 0));
        mo.invalidate_bounding_box();
        taken.push_back(footprint(mo, i));
    }
};

// Orca's toolbar "Add" (Plater::add_model, geometry only): appends the file's objects to the current plate.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addModel(JNIEnv *env, jclass, jstring path)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        const std::string file = to_string(env, path);
        Model loaded;
        if (boost::algorithm::iends_with(file, ".3mf")) {
            DynamicPrintConfig config;
            ConfigSubstitutionContext substitutions(ForwardCompatibilitySubstitutionRule::Enable);
            En3mfType type = En3mfType::From_BBS;
            PlateDataPtrs plates;
            std::vector<Preset *> presets;
            Semver version;
            loaded = Model::read_from_archive(file, &config, &substitutions, type, LoadStrategy::LoadModel, &plates, &presets, &version);
            release_PlateData_list(plates);
            for (Preset *p : presets)
                delete p;
        } else
            loaded = Model::read_from_file(file, nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
        if (loaded.objects.empty())
            throw std::runtime_error("No objects in the file");
        push_undo();
        FreeSpots spots;
        for (const ModelObject *src : loaded.objects) {
            ModelObject *mo = g_model.add_object(*src);
            if (mo->instances.empty())
                mo->add_instance();
            mo->center_around_origin(); // also on Z = 0, as load_model_objects
            for (size_t i = 0; i < mo->instances.size(); ++i)
                spots.place(*mo, i);
            mo->ensure_on_bed();
        }
        return jint(loaded.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Orca's object menu Clone (CloneDialog): count copies of the object as new objects, each in a free spot. One undo step.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_cloneObject(JNIEnv *env, jclass, jint obj, jint count)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || count < 1) {
        throw_java(env, "Bad object index or count");
        return -1;
    }
    push_undo();
    FreeSpots spots;
    for (int c = 0; c < count; ++c) {
        ModelObject *copy = g_model.add_object(*g_model.objects[obj]);
        for (size_t i = 0; i < copy->instances.size(); ++i)
            spots.place(*copy, i);
    }
    return jint(g_model.objects.size() - 1);
}

// Orca's object menu Set number of instances (Plater::set_number_of_copies): adds instances as increase_instances
// (5% of the bed further each) or deletes the last ones. One undo step.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_setInstances(JNIEnv *env, jclass, jint obj, jint count)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || count < 1) {
        throw_java(env, "Bad object index or count");
        return 0;
    }
    ModelObject &mo = *g_model.objects[obj];
    if (size_t(count) == mo.instances.size())
        return count;
    push_undo();
    const double offset = 0.05 * bed_box().size().maxCoeff();
    while (mo.instances.size() < size_t(count)) {
        const ModelInstance &last = *mo.instances.back();
        mo.add_instance(last.get_offset() + Vec3d(offset, offset, 0.), last.get_scaling_factor(), last.get_rotation(), last.get_mirror());
    }
    while (mo.instances.size() > size_t(count))
        mo.delete_last_instance();
    mo.invalidate_bounding_box();
    return jint(mo.instances.size());
}

// Orca's File > Import > Import Configs (MainFrame::load_config_file): user presets from .json files or Orca's
// .zip / .orca_printer / .orca_filament / .orca_bundle exports, saved to the user folder. Returns how many imported.
// shortcut: Orca asks before overwriting a same-named user preset; here an import always overwrites ("Yes to all").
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
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_importPresets(JNIEnv *env, jclass, jobjectArray paths)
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
        const std::set<std::string> before = user_names(*g_bundle);
        AppConfig config;
        PresetsConfigSubstitutions subs = g_bundle->import_presets(files, [](const std::string &) { return 3; /* Yes to all */ },
                                                                   ForwardCompatibilitySubstitutionRule::Enable, config);
        g_bundle->update_compatible(PresetSelectCompatibleType::Never);
        const std::set<std::string> after = user_names(*g_bundle);
        std::vector<std::string> out;
        for (const PresetFileInfo &p : presets) {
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
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteAll(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model.objects.empty())
        return;
    push_undo();
    g_model.clear_objects();
}

// Saves the plate as an Orca project, as File > Save project (Plater::export_3mf with SplitModel | ShareMesh):
// one plate with every object, the edited settings and the user presets they use. No thumbnails yet.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_saveProject(JNIEnv *env, jclass, jstring path)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "Pick a printer first");
    PlateDataPtrs plates;
    try {
        const BoundingBoxf bed = bed_box();
        for (int p = 0; p < g_plate_count; ++p) {
            auto *plate = new PlateData();
            plates.push_back(plate);
            plate->plate_index = p;
            sync_plate_settings();
            plate->config.apply(g_plate_configs[p]);
            plate->plate_name = g_plate_names[p];
            for (size_t o = 0; o < g_model.objects.size(); ++o)
                for (size_t i = 0; i < g_model.objects[o]->instances.size(); ++i)
                    if (plate_of(bed, *g_model.objects[o], i) == p)
                        plate->objects_and_instances.emplace_back(int(o), int(i));
        }
        store_wipe_tower_positions();
        DynamicPrintConfig config = g_bundle->full_config_secure();
        StoreParams params;
        params.path = to_string(env, path);
        params.model = &g_model;
        params.plate_data_list = plates;
        params.project_presets = g_bundle->get_current_project_embedded_presets();
        params.config = &config;
        params.strategy = SaveStrategy::SplitModel | SaveStrategy::ShareMesh | SaveStrategy::Silence | SaveStrategy::Zip64;
        const bool ok = store_bbs_3mf(params);
        release_PlateData_list(plates);
        if (!ok)
            throw_java(env, "Could not write the project");
    } catch (const std::exception &e) {
        release_PlateData_list(plates);
        throw_java(env, e.what());
    }
}

// Each plate's last slice, for its preview when the plate is shown again (Orca keeps a result per PartPlate).
static std::map<int, std::pair<std::shared_ptr<GCodeProcessorResult>, std::vector<std::string>>> g_plate_results;

// PartPlateList::set_default_wipe_tower_pos_for_plate (GUI code there): the prime tower at Orca's default corner (back
// right; back left for i3 printers), pulled inside the bed by the estimated tower and its brim plus 15 mm, until the
// user drags it (g_tower_pos).
struct TowerBox { double x = 0., y = 0., w = 0., d = 0., h = 0.; };

// The prime tower of [plate] (plate-local): where it was put, else Orca's default corner; sized as Orca estimates it.
static TowerBox wipe_tower_box(const DynamicPrintConfig &config, int plate)
{
    const BoundingBoxf bed = bed_box();
    double max_height = 0., layer_height = config.opt_float("layer_height");
    for (size_t o = 0; o < g_model.objects.size(); ++o) {
        const ModelObject &mo = *g_model.objects[o];
        for (size_t i = 0; i < mo.instances.size(); ++i)
            if (plate_of(bed, mo, i) == plate) {
                max_height = std::max(max_height, mo.instance_convex_hull_bounding_box(i, true).size().z());
                if (const ConfigOption *lh = mo.config.option("layer_height"))
                    layer_height = std::min(layer_height, lh->getFloat());
            }
    }
    // As Orca's init_pos: sized for two filaments.
    const WipeTowerFootprint fp = estimate_wipe_tower_footprint(config, resolve_wipe_tower_type(config), {0u, 1u}, layer_height, max_height);
    TowerBox box;
    box.w = fp.width > 0. ? fp.width : config.opt_float("prime_tower_width");
    box.d = fp.depth > 0. ? fp.depth : box.w;
    box.h = max_height;
    sync_plate_settings();
    if (plate >= 0 && plate < int(g_tower_pos.size()) && g_tower_pos[plate]) {
        box.x = g_tower_pos[plate]->x();
        box.y = g_tower_pos[plate]->y();
        return box;
    }
    const auto *structure = config.option<ConfigOptionEnum<PrinterStructure>>("printer_structure");
    double x = structure != nullptr && structure->value == PrinterStructure::psI3 ? 0. : 165.;
    double y = 250.;
    const double margin = WIPE_TOWER_AUTO_MARGIN + fp.brim_width;
    const double max_x = bed.size().x(), max_y = bed.size().y();
    if (x + margin + box.w > max_x) x = max_x - box.w - margin; else if (x < margin) x = margin;
    if (y + margin + box.d > max_y) y = max_y - box.d - margin; else if (y < margin) y = margin;
    Polygons shape{Polygon::new_scale(config.option<ConfigOptionPoints>("printable_area")->values)};
    const Vec2f move = WipeTower::move_box_inside_polygon(BoundingBox(Point::new_scale(x, y), Point::new_scale(x + box.w, y + box.d)),
                                                          shape, scaled<coord_t>(margin));
    box.x = x + move.x();
    box.y = y + move.y();
    return box;
}

// Whether the current settings print a prime tower (several filaments and the tower enabled).
static bool has_wipe_tower(const DynamicPrintConfig &config)
{
    return g_bundle && g_bundle->filament_presets.size() > 1 && config.has("enable_prime_tower") && config.opt_bool("enable_prime_tower");
}

// The current plate's prime tower in world mm: x, y (front-left corner), width, depth, height; empty when none.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_wipeTower(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (g_bundle) {
        DynamicPrintConfig config = current_config();
        sync_plate_settings();
        config.apply(g_plate_configs[g_current_plate]);
        if (has_wipe_tower(config)) {
            const TowerBox b = wipe_tower_box(config, g_current_plate);
            const Vec2d o = plate_origin(bed_box(), g_current_plate);
            out = {float(b.x + o.x()), float(b.y + o.y()), float(b.w), float(b.d), float(std::max(b.h, 1.))};
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's prime tower drag: puts the current plate's tower at world (x, y) (its front-left corner), kept on the bed.
// shortcut: not an undo step (Orca records "Move wipe tower").
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setWipeTower(JNIEnv *, jclass, jfloat x, jfloat y)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return;
    DynamicPrintConfig config = current_config();
    sync_plate_settings();
    config.apply(g_plate_configs[g_current_plate]);
    const TowerBox b = wipe_tower_box(config, g_current_plate);
    const BoundingBoxf bed = bed_box();
    const Vec2d o = plate_origin(bed, g_current_plate);
    g_tower_pos[g_current_plate] = Vec2d(std::clamp(double(x) - o.x(), bed.min.x(), std::max(bed.min.x(), bed.max.x() - b.w)),
                                         std::clamp(double(y) - o.y(), bed.min.y(), std::max(bed.min.y(), bed.max.y() - b.d)));
}

// Orca's project wipe_tower_x/y lists, one entry per plate, from the towers' current places (for saving).
static void store_wipe_tower_positions()
{
    if (!g_bundle)
        return;
    DynamicPrintConfig config = current_config();
    std::vector<double> xs, ys;
    for (int p = 0; p < g_plate_count; ++p) {
        DynamicPrintConfig plate_config = config;
        sync_plate_settings();
        plate_config.apply(g_plate_configs[p]);
        const TowerBox b = wipe_tower_box(plate_config, p);
        xs.push_back(b.x);
        ys.push_back(b.y);
    }
    g_bundle->project_config.set_key_value("wipe_tower_x", new ConfigOptionFloats(xs));
    g_bundle->project_config.set_key_value("wipe_tower_y", new ConfigOptionFloats(ys));
}

// Slices the loaded model with the selected presets and writes G-code to outPath.
// Returns "layers=<n> seconds=<estimated print time>".
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_slice(JNIEnv *env, jclass, jstring outPath)
{
    Print print; // outside the try: its objects name the parts in SlicingErrors
    int plate = 0;
    try {
        DynamicPrintConfig config;
        {
            // Print::apply copies the model, so edits can continue while process() runs.
            std::lock_guard<std::mutex> lock(g_mutex);
            // As Plater::priv::update_background_process: full_config(false) keeps the filament arrays one column per
            // variant and fills filament_self_index. shortcut: single extruder (Orca passes filament maps on multi).
            config = g_bundle ? g_bundle->full_config(false) : current_config();
            if (g_model.objects.empty())
                throw std::runtime_error("No model loaded");
            sync_plate_settings();
            plate = g_current_plate;
            config.apply(g_plate_configs[g_current_plate]); // BackgroundSlicingProcess::apply: the plate's settings win
            if (has_wipe_tower(config)) {
                const TowerBox b = wipe_tower_box(config, g_current_plate);
                config.set_key_value("wipe_tower_x", new ConfigOptionFloats{b.x});
                config.set_key_value("wipe_tower_y", new ConfigOptionFloats{b.y});
            }
            // Orca slices the current plate: instances outside its area are left out, G-code is relative to it.
            const Vec2d o = plate_origin(bed_box(), g_current_plate);
            Pointfs shape = config.option<ConfigOptionPoints>("printable_area")->values;
            for (Vec2d &p : shape)
                p += o;
            g_model.update_print_volume_state(BuildVolume(shape, config.opt_float("printable_height"), {}, {}));
            bool any = false;
            for (const ModelObject *mo : g_model.objects)
                for (const ModelInstance *mi : mo->instances) {
                    // GLCanvas3D's object_clashed_text: Orca blocks slicing while anything straddles the plate edge.
                    if (mi->printable && mi->print_volume_state == ModelInstancePVS_Partly_Outside)
                        throw std::runtime_error("\"" + mo->name + "\" is laid over the boundary of the plate or exceeds the height limit. "
                            "Move it totally on or off the plate, or scale it down (tap the object, then Scale to fit).");
                    any = any || mi->is_printable();
                }
            if (!any) // matched by text: Native.NOTHING_TO_SLICE
                throw std::runtime_error("Nothing to slice on this plate");
            print.set_plate_origin(Vec3d(o.x(), o.y(), 0.));
            print.set_calib_params(g_calib);
            pa_pattern_gcode(config);
            // As BackgroundSlicingProcess::process_fff: Bambu printers skip checks and take Bambu-only G-code paths.
            print.is_BBL_printer() = g_bundle && g_bundle->is_bbl_vendor();
            print.apply(g_model, config);
        }
        // Warnings Orca shows as notifications after slicing: validate()'s, then the steps' (support necessity, ...).
        std::vector<StringObjectException> checks;
        std::string err = print.validate(&checks).string;
        if (!err.empty())
            throw std::runtime_error(err);
        auto warnings = std::make_shared<std::vector<std::string>>();
        for (const StringObjectException &w : checks)
            if (!w.string.empty())
                warnings->push_back(w.string);
        print.set_status_callback([warnings](const PrintBase::SlicingStatus &st) {
            std::lock_guard<std::mutex> l(g_progress_mutex);
            if (st.flags & (PrintBase::SlicingStatus::UPDATE_PRINT_STEP_WARNINGS | PrintBase::SlicingStatus::UPDATE_PRINT_OBJECT_STEP_WARNINGS)) {
                if (!st.text.empty() && std::find(warnings->begin(), warnings->end(), st.text) == warnings->end())
                    warnings->push_back(st.text);
                return;
            }
            if (st.percent < 0)
                return;
            g_progress = st.percent;
            g_progress_text = st.text;
        });
        struct Active { // registers the print for cancelSlice() while it runs
            explicit Active(Print *p) { std::lock_guard<std::mutex> l(g_progress_mutex); g_active_print = p; g_progress = 0; g_progress_text.clear(); }
            ~Active() { std::lock_guard<std::mutex> l(g_progress_mutex); g_active_print = nullptr; }
        } active(&print);
        print.process();
        auto result = std::make_shared<GCodeProcessorResult>(); // kept by the preview
        // Thumbnails rendered by the app before slicing (setThumbnails), as Orca's GUI renders them on request.
        ThumbnailsGeneratorCallback thumbnails = nullptr;
        if (!g_thumbnails.empty())
            thumbnails = [](const ThumbnailsParams &params) {
                ThumbnailsList list;
                for (const Vec2d &size : params.sizes)
                    for (const ThumbnailData &t : g_thumbnails)
                        if (t.width == unsigned(size.x()) && t.height == unsigned(size.y())) {
                            list.push_back(t);
                            break;
                        }
                return list;
            };
        print.export_gcode(to_string(env, outPath), result.get(), thumbnails);
        const auto &mode = result->print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)];
        size_t layers = 0; // the tallest object's: each object has its own layer stack
        for (const PrintObject *po : print.objects())
            layers = std::max(layers, po->layer_count());
        std::string summary = std::to_string(layers) + " layers, " + short_time(get_time_dhms(mode.time));
        {
            std::lock_guard<std::mutex> l(g_progress_mutex); // the callback may still be writing from a worker
            for (const std::string &w : *warnings)
                summary += "\n" + w;
        }
        const auto *colors = config.option<ConfigOptionStrings>("filament_colour");
        std::vector<std::string> cols = colors != nullptr ? colors->values : std::vector<std::string>{};
        {
            std::lock_guard<std::mutex> lock(g_mutex);
            g_plate_results[plate] = {result, cols};
        }
        preview_set_result(result, std::move(cols));
        return env->NewStringUTF(summary.c_str());
    } catch (const CanceledException &) {
        throw_java(env, "Canceled"); // matched by text: Native.CANCELED
        return nullptr;
    } catch (const SlicingErrors &e) {
        throw_java(env, print.slicing_errors_message(e).c_str());
        return nullptr;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

// Shows plate's last slice in the preview; false when it has none. The app decides whether it is still current.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_showPlateResult(JNIEnv *, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    auto it = g_plate_results.find(plate);
    if (it == g_plate_results.end())
        return JNI_FALSE;
    preview_set_result(it->second.first, it->second.second);
    return JNI_TRUE;
}

// The thumbnail sizes the printer asks for (its "thumbnails" setting), as width, height pairs.
JNIEXPORT jintArray JNICALL Java_app_orcadroid_Native_thumbnailSizes(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<jint> out;
    const DynamicPrintConfig config = current_config();
    auto [list, errors] = GCodeThumbnails::make_and_check_thumbnail_list(config);
    for (const auto &entry : list)
        out.insert(out.end(), {jint(entry.second.x()), jint(entry.second.y())});
    jintArray arr = env->NewIntArray(jsize(out.size()));
    env->SetIntArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// The first filament's colour ("#RRGGBB"), as the slice uses it: filament_colour is project config, not the preset's.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_filamentColour(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const DynamicPrintConfig config = current_config();
    const auto *colors = config.option<ConfigOptionStrings>("filament_colour");
    return env->NewStringUTF(colors != nullptr && !colors->values.empty() ? colors->values.front().c_str() : "");
}

// The app's renders for the next slice: sizes as width, height pairs and one RGBA image each (rows bottom first).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setThumbnails(JNIEnv *env, jclass, jintArray jsizes, jobjectArray images)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    g_thumbnails.clear();
    std::vector<jint> sizes(env->GetArrayLength(jsizes));
    env->GetIntArrayRegion(jsizes, 0, jsize(sizes.size()), sizes.data());
    for (jsize k = 0; k < env->GetArrayLength(images) && size_t(2 * k + 1) < sizes.size(); ++k) {
        auto img = jbyteArray(env->GetObjectArrayElement(images, k));
        ThumbnailData t;
        t.set(unsigned(sizes[2 * k]), unsigned(sizes[2 * k + 1]));
        if (env->GetArrayLength(img) == jsize(t.pixels.size()))
            env->GetByteArrayRegion(img, 0, jsize(t.pixels.size()), reinterpret_cast<jbyte *>(t.pixels.data()));
        env->DeleteLocalRef(img);
        g_thumbnails.push_back(std::move(t));
    }
}

// Latest slicing progress as "percent\tstep text".
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_sliceProgress(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> l(g_progress_mutex);
    return env->NewStringUTF((std::to_string(g_progress) + "\t" + g_progress_text).c_str());
}

// Asks a running slice() to stop; it then throws "Canceled".
JNIEXPORT void JNICALL Java_app_orcadroid_Native_cancelSlice(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> l(g_progress_mutex);
    if (g_active_print != nullptr)
        g_active_print->cancel();
}

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_objectCount(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return jint(g_model.objects.size());
}

// Object-space triangles (all volumes merged), flat: x,y,z,nx,ny,nz per vertex, 3 vertices per triangle.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getMesh(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return nullptr;
    }
    // shortcut: unindexed copy (72 bytes/triangle); fine for typical prints, index it if multi-million-triangle models matter.
    // ModelObject::raw_mesh, but mirrored parts keep their faces outward (fix_left_handed) for the normals below.
    TriangleMesh all;
    for (const ModelVolume *v : g_model.objects[obj]->volumes)
        if (v->is_model_part()) {
            TriangleMesh m(v->mesh());
            m.transform(v->get_matrix(), true);
            all.merge(m);
        }
    const indexed_triangle_set &its = all.its;
    std::vector<float> out;
    out.reserve(its.indices.size() * 18);
    for (const stl_triangle_vertex_indices &f : its.indices) {
        const Vec3f &a = its.vertices[f[0]], &b = its.vertices[f[1]], &c = its.vertices[f[2]];
        const Vec3f n = (b - a).cross(c - a).normalized();
        for (const Vec3f *v : {&a, &b, &c})
            out.insert(out.end(), {(*v).x(), (*v).y(), (*v).z(), n.x(), n.y(), n.z()});
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ---- Simplify (Orca's GLGizmoSimplify): its_quadric_edge_collapse on the object's first part, previewed before Apply.
struct Simplified { ObjectID object; int vol = -1; indexed_triangle_set its; };
static std::optional<Simplified> g_simplified;

static void append_triangles(std::vector<float> &out, const indexed_triangle_set &its, const Transform3f &m)
{
    for (const stl_triangle_vertex_indices &f : its.indices) {
        const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], c = m * its.vertices[f[2]];
        const Vec3f n = (b - a).cross(c - a).normalized();
        for (const Vec3f *v : {&a, &b, &c})
            out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z()});
    }
}

// Simplifies object obj's first part into a preview: by quadric error (maxError >= 0, Orca's detail levels) or down to
// wantedCount triangles (Orca's decimate ratio). Returns triangles before and after, then the object's mesh as getMesh
// gives it with the simplified part in. Runs without the model lock; call it off the UI thread.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_simplify(JNIEnv *env, jclass, jint obj, jfloat maxError, jint wantedCount)
{
    Simplified s;
    std::vector<std::pair<indexed_triangle_set, Transform3f>> parts;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
            throw_java(env, "Bad object index");
            return nullptr;
        }
        const ModelObject &mo = *g_model.objects[obj];
        s.object = mo.id();
        for (size_t v = 0; v < mo.volumes.size(); ++v)
            if (mo.volumes[v]->is_model_part()) {
                if (s.vol < 0) {
                    s.vol = int(v);
                    s.its = mo.volumes[v]->mesh().its;
                }
                parts.emplace_back(mo.volumes[v]->mesh().its, mo.volumes[v]->get_matrix().cast<float>());
            }
    }
    if (s.vol < 0)
        return env->NewFloatArray(0);
    const size_t before = s.its.indices.size();
    float max_error = maxError >= 0.f ? maxError : std::numeric_limits<float>::max();
    its_quadric_edge_collapse(s.its, maxError >= 0.f ? 0 : uint32_t(std::max(wantedCount, 0)), &max_error);
    std::vector<float> out{float(before), float(s.its.indices.size())};
    for (size_t i = 0; i < parts.size(); ++i)
        append_triangles(out, i == 0 ? s.its : parts[i].first, parts[i].second);
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_simplified = std::move(s);
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's Apply: the last preview of object obj becomes its part's mesh (GLGizmoSimplify::apply_simplify).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_simplifyApply(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || !g_simplified || g_simplified->object != g_model.objects[obj]->id())
        return throw_java(env, "Nothing to apply");
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *mv = mo.volumes[g_simplified->vol];
    mv->set_mesh(std::move(g_simplified->its));
    g_simplified.reset();
    mv->calculate_convex_hull();
    mv->invalidate_convex_hull_2d();
    mv->set_new_unique_id();
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
}

// ---- Mesh boolean (Orca's GLGizmoMeshBoolean): two volumes of one object through mcut; op 0 union, 1 difference
// (source minus tool), 2 intersection. The result replaces the source volume; the tool is deleted when deleteTool
// (always for union, as in Orca).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_meshBoolean(JNIEnv *env, jclass, jint obj, jint src, jint tool, jint op, jboolean deleteTool)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject &mo = *g_model.objects[obj];
    if (src < 0 || tool < 0 || src == tool || size_t(std::max(src, tool)) >= mo.volumes.size())
        return throw_java(env, "Pick two different parts");
    static const char *ops[] = {"UNION", "A_NOT_B", "INTERSECTION"};
    static const char *suffix[] = {"union", "difference", "intersection"};
    if (op < 0 || op > 2)
        return throw_java(env, "Bad operation");
    const ModelVolume &sv = *mo.volumes[src], &tv = *mo.volumes[tool];
    TriangleMesh a = sv.mesh(), b = tv.mesh();
    a.transform(sv.get_matrix());
    b.transform(tv.get_matrix());
    std::vector<TriangleMesh> results;
    try {
        MeshBoolean::mcut::make_boolean(a, b, results, ops[op]);
    } catch (const std::exception &e) {
        return throw_java(env, (std::string("Boolean failed: ") + e.what()).c_str());
    }
    if (results.empty() || results.front().empty())
        // Orca's warning text for an empty result.
        return throw_java(env, "Unable to perform boolean operation on model meshes. Only positive parts will be kept. You may fix the meshes and try again.");
    push_undo();
    const bool sinking = mo.instance_bounding_box(0).min.z() < SINKING_Z_THRESHOLD;
    ModelVolume *nv = mo.add_volume(std::move(results.front()));
    // shortcut: Orca also sets the source's offset here, which shifts the result when the centres differ; the
    // centred mesh's own offset keeps it in place.
    nv->name = sv.name + " - " + suffix[op];
    nv->set_new_unique_id();
    nv->config.apply(sv.config);
    nv->set_type(sv.type());
    nv->set_material_id(sv.material_id());
    std::swap(mo.volumes[src], mo.volumes.back());
    mo.delete_volume(mo.volumes.size() - 1);
    if (deleteTool || op == 0)
        mo.delete_volume(size_t(tool));
    mo.invalidate_bounding_box();
    // Orca leaves this commented out, but its object-list delete puts the object back on the bed; without it a tool
    // that reached below the part leaves the result floating ("empty first layer").
    if (!sinking)
        mo.ensure_on_bed();
}

// Orca's colours for the volumes that are not printed as they are (GLVolume::MODEL_MIDIFIER_COL and friends).
static std::array<float, 4> volume_color(ModelVolumeType t)
{
    switch (t) {
    case ModelVolumeType::NEGATIVE_VOLUME: return {0.3f, 0.3f, 0.3f, 0.4f};
    case ModelVolumeType::SUPPORT_ENFORCER: return {0.3f, 0.3f, 1.0f, 0.4f};
    case ModelVolumeType::SUPPORT_BLOCKER: return {1.0f, 0.3f, 0.3f, 0.4f};
    default: return {1.0f, 1.0f, 0.0f, 0.6f}; // modifiers (seam modifiers: shortcut, one colour for all six)
    }
}

// Modifiers, negative parts and support blockers/enforcers of object obj, drawn translucent over it as Orca does:
// unindexed triangles in object coordinates, 10 floats per vertex (position, normal, RGBA).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getVolumeOverlay(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (const ModelVolume *mv : g_model.objects[obj]->volumes) {
            if (mv->is_model_part())
                continue;
            const Transform3f m = mv->get_matrix().cast<float>();
            const std::array<float, 4> c = volume_color(mv->type());
            const indexed_triangle_set &its = mv->mesh().its;
            for (const stl_triangle_vertex_indices &f : its.indices) {
                const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                const Vec3f n = (b - a).cross(d - a).normalized();
                for (const Vec3f *v : {&a, &b, &d})
                    out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), c[0], c[1], c[2], c[3]});
            }
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Triangles of some of an object's volumes (object coordinates, like getVolumeOverlay), each volume in its RGBA from
// [colors] (4 floats per listed volume): the parts Orca's Mesh Boolean gizmo highlights.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_volumeHighlight(JNIEnv *env, jclass, jint obj, jintArray vols, jfloatArray colors)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const jsize n = env->GetArrayLength(vols);
    std::vector<jint> v(n);
    std::vector<jfloat> col(4 * n);
    env->GetIntArrayRegion(vols, 0, n, v.data());
    if (env->GetArrayLength(colors) >= 4 * n)
        env->GetFloatArrayRegion(colors, 0, 4 * n, col.data());
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (jsize k = 0; k < n; ++k) {
            const ModelObject &mo = *g_model.objects[obj];
            if (v[k] < 0 || size_t(v[k]) >= mo.volumes.size())
                continue;
            const ModelVolume &mv = *mo.volumes[v[k]];
            const Transform3f m = mv.get_matrix().cast<float>();
            const indexed_triangle_set &its = mv.mesh().its;
            for (const stl_triangle_vertex_indices &f : its.indices) {
                const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                const Vec3f nn = (b - a).cross(d - a).normalized();
                for (const Vec3f *p : {&a, &b, &d})
                    out.insert(out.end(), {p->x(), p->y(), p->z(), nn.x(), nn.y(), nn.z(), col[4 * k], col[4 * k + 1], col[4 * k + 2], col[4 * k + 3]});
            }
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ObjectList's create_mesh with primitive_size_fields' defaults (10 % of the bed's larger side,
// get_size_proportional_to_max_bed_size(0.1)); empty for an unknown shape.
static TriangleMesh primitive_mesh(const std::string &name)
{
    const BoundingBoxf bed(current_config().option<ConfigOptionPoints>("printable_area")->values);
    const double side = 0.1 * std::max(bed.size().x(), bed.size().y());
    auto step = [](double r) { return std::clamp(2. * std::acos(1. - std::min(1., 0.002 / r)), 2. * PI / 720., 2. * PI / 16.); };
    if (name == "Cube")
        return TriangleMesh(its_make_cube(side, side, side));
    if (name == "Cylinder")
        return TriangleMesh(its_make_cylinder(0.5 * side, side, step(0.5 * side)));
    if (name == "Disc")
        return TriangleMesh(its_make_cylinder(0.5 * side, 0.2, step(0.5 * side)));
    if (name == "Sphere")
        return TriangleMesh(its_make_sphere(0.5 * side, step(0.5 * side)));
    if (name == "Cone")
        return TriangleMesh(its_make_cone(0.5 * side, side, step(0.5 * side)));
    if (name == "Torus") {
        const double tube = 0.5 * 0.25 * side, radius = 0.5 * 0.75 * side + tube;
        return TriangleMesh(its_make_torus(radius, tube, step(radius + tube), step(tube)));
    }
    return {};
}

// Orca's "Add Primitive" on an empty spot (ObjectList::load_shape_object, default size, no size dialog): a new object
// of that shape in a free spot of the current plate. Returns its index.
// shortcut: Orca also turns non-cube shapes for cooling (orient_for_cooling with fan_direction); not done here.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addPrimitive(JNIEnv *env, jclass, jstring shape)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string name = to_string(env, shape);
    TriangleMesh mesh = primitive_mesh(name);
    if (mesh.empty()) {
        throw_java(env, "Unknown shape");
        return -1;
    }
    push_undo();
    const BoundingBoxf3 bb = mesh.bounding_box();
    ModelObject *mo = g_model.add_object();
    mo->name = name;
    mo->add_instance();
    mo->add_volume(std::move(mesh))->name = name;
    mo->config.set_key_value("extruder", new ConfigOptionInt(1));
    mo->invalidate_bounding_box();
    mo->translate(-bb.center());
    mo->ensure_on_bed();
    FreeSpots().place(*mo, 0);
    return jint(g_model.objects.size() - 1);
}

// Orca's "Add Part / Negative Part / Modifier / Support Blocker / Support Enforcer" > shape, as
// ObjectList::load_generic_subobject with the primitive's default size (no size dialog): placed against the
// object's right side, on its bottom. Returns the new volume's index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addVolume(JNIEnv *env, jclass, jint obj, jint type, jstring shape)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || type < 0 || type > int(ModelVolumeType::SUPPORT_ENFORCER)) {
        throw_java(env, "Bad object or volume type");
        return -1;
    }
    const std::string name = to_string(env, shape);
    ModelObject &mo = *g_model.objects[obj];
    const BoundingBoxf3 ibb = mo.instance_bounding_box(0);
    TriangleMesh mesh = primitive_mesh(name);
    if (mesh.empty()) {
        throw_java(env, "Unknown shape");
        return -1;
    }
    push_undo();
    ModelVolume *nv = mo.add_volume(std::move(mesh), ModelVolumeType(type));
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d inv = mi.get_transformation().get_matrix_no_offset().inverse();
    nv->set_transformation(Geometry::Transformation(inv));
    const BoundingBoxf3 mesh_bb = nv->mesh().bounding_box();
    const Vec3d offset = Vec3d(ibb.max.x(), ibb.min.y(), ibb.min.z()) + 0.5 * mesh_bb.size() - mi.get_offset();
    nv->set_offset(inv * offset);
    nv->name = "Generic-" + name;
    int extruder = 0;
    if (nv->is_model_part() && mo.config.has("extruder"))
        extruder = mo.config.opt_int("extruder");
    nv->config.set_key_value("extruder", new ConfigOptionInt(extruder));
    nv->source.is_from_builtin_objects = true;
    // Orca keeps parts first, then negative parts, modifiers and support volumes (sort_volumes on "order_volumes").
    mo.sort_volumes(true);
    mo.invalidate_bounding_box();
    if (nv->is_model_part())
        mo.ensure_on_bed();
    const auto it = std::find(mo.volumes.begin(), mo.volumes.end(), nv);
    return jint(it - mo.volumes.begin());
}

// Orca's Cut tool, cut by plane (GLGizmoCut3D::perform_cut without connectors or grooves): the plane goes through
// world point c, tilted by rx, ry (radians, Orca's rotation convention) from horizontal. flags: bit 0 keep upper,
// 1 keep lower, 2 cut to parts, 3 place upper on cut, 4 place lower on cut, 5 flip upper, 6 flip lower.
// The pieces replace the object at the end of the list; returns how many there are.
// GLGizmoCut3D's update_object_cut_id (a free function in the gizmo file, copied): the pieces of a full cut stay
// linked as one cut object, counting dowels as pieces.
static void update_object_cut_id(CutObjectBase &cut_id, ModelObjectCutAttributes attributes, const int dowels_count)
{
    using A = ModelObjectCutAttribute;
    if (!attributes.has(A::KeepUpper) || !attributes.has(A::KeepLower) || attributes.has(A::InvalidateCutInfo))
        return;
    if (cut_id.id().invalid())
        cut_id.init();
    int cut_obj_cnt = -1;
    if (attributes.has(A::KeepUpper)) cut_obj_cnt++;
    if (attributes.has(A::KeepLower)) cut_obj_cnt++;
    if (attributes.has(A::CreateDowels)) cut_obj_cnt += dowels_count;
    if (cut_obj_cnt > 0)
        cut_id.increase_check_sum(size_t(cut_obj_cnt));
}

// GLGizmoCut3D::get_connector_mesh: a unit connector of the given kind (Snap uses the gizmo's proportions).
static indexed_triangle_set connector_mesh(const CutConnectorAttributes &a)
{
    const int sectors = a.shape == CutConnectorShape::Triangle ? 3 : a.shape == CutConnectorShape::Square ? 4 :
                        a.shape == CutConnectorShape::Hexagon  ? 6 : 360;
    if (a.type == CutConnectorType::Snap)
        return its_make_snap(1.0, 1.0, 0.3f, 0.15f);
    if (a.style == CutConnectorStyle::Prism)
        return its_make_cylinder(1.0, 1.0, 2 * PI / sectors);
    if (a.type == CutConnectorType::Plug)
        return its_make_frustum(1.0, 1.0, 2 * PI / sectors);
    return its_make_frustum_dowel(1.0, 1.0, sectors);
}

// GLGizmoCut3D::apply_connectors_in_model + apply_cut_connectors: each connector becomes a negative volume that Cut
// turns into a plug on one half and a hole in the other (or a separate dowel). Returns the dowel count.
static int apply_connectors(ModelObject &mo, const Vec3d &cut_normal)
{
    int dowels = 0;
    size_t id = mo.cut_id.connectors_cnt();
    for (CutConnector &c : mo.cut_connectors) {
        if (c.attribs.type == CutConnectorType::Dowel) {
            if (c.attribs.style == CutConnectorStyle::Prism)
                c.height *= 2;
            ++dowels;
        } else
            c.pos += cut_normal * 0.5 * double(c.height); // the plug's centre is half its height above the plane
        ModelVolume *v = mo.add_volume(TriangleMesh(connector_mesh(c.attribs)), ModelVolumeType::NEGATIVE_VOLUME);
        v->set_transformation(Geometry::translation_transform(c.pos) * c.rotation_m *
                              Geometry::rotation_transform(-c.z_angle * Vec3d::UnitZ()) *
                              Geometry::scale_transform(Vec3d(c.radius, c.radius, c.height)));
        v->cut_info = {c.attribs.type, c.radius_tolerance, c.height_tolerance};
        v->name = "Connector-" + std::to_string(++id);
    }
    mo.cut_id.increase_connectors_cnt(mo.cut_connectors.size());
    mo.cut_connectors.clear();
    return dowels;
}

/*
 * Orca's cut (GLGizmoCut3D::perform_cut) by the plane through world point c, tilted rx, ry. flags: CUT_* bits.
 * connectors: world x, y, z per connector on the plane; conn = size, depth, size tolerance, depth tolerance (mm, as the
 * gizmo's fields), rotation degrees; kind = type, style, shape (Orca's enums). groove (tongue and groove mode, else
 * empty) = depth, width, flap angle°, groove angle°, count, gap. Returns the number of resulting objects.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_cutObject(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy, jfloat cz,
                                                           jfloat rx, jfloat ry, jint flags, jfloatArray jconnectors,
                                                           jfloatArray jconn, jintArray jkind, jfloatArray jgroove)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return throw_java(env, "Bad object index"), 0;
    std::vector<float> connectors(env->GetArrayLength(jconnectors)), groove(env->GetArrayLength(jgroove));
    env->GetFloatArrayRegion(jconnectors, 0, jsize(connectors.size()), connectors.data());
    env->GetFloatArrayRegion(jgroove, 0, jsize(groove.size()), groove.data());
    float conn[5];
    jint kind[3];
    env->GetFloatArrayRegion(jconn, 0, 5, conn);
    env->GetIntArrayRegion(jkind, 0, 3, kind);
    const bool with_groove = groove.size() >= 6, has_connectors = !with_groove && connectors.size() >= 3;
    if (!has_connectors && (flags & 3) == 0)
        return throw_java(env, "Keep the upper part, the lower part or both"), 0;
    try {
        push_undo();
        ModelObject *mo = g_model.objects[obj];
        const Vec3d offset = mo->instances.front()->get_offset();
        const Transform3d rotation = Geometry::rotation_transform(Vec3d(rx, ry, 0.));
        // Orca's connectors are in instance coordinates without the offset, like the cut matrix.
        for (size_t i = 0; has_connectors && i + 2 < connectors.size(); i += 3)
            mo->cut_connectors.emplace_back(Vec3d(connectors[i], connectors[i + 1], connectors[i + 2]) - offset, rotation,
                                            conn[0] * 0.5f, conn[1], conn[2] * 0.5f, conn[3], float(conn[4] * PI / 180.),
                                            CutConnectorAttributes(CutConnectorType(kind[0]), CutConnectorStyle(kind[1]),
                                                                   CutConnectorShape(kind[2])));
        const int dowels = has_connectors ? apply_connectors(*mo, rotation * Vec3d::UnitZ()) : 0;
        using A = ModelObjectCutAttribute;
        // With connectors Orca keeps both halves as objects, whatever the checkboxes say.
        ModelObjectCutAttributes attributes = only_if(has_connectors || (flags & 1), A::KeepUpper) |
                                              only_if(has_connectors || (flags & 2), A::KeepLower) |
                                              only_if(!has_connectors && (flags & 4), A::KeepAsParts) |
                                              only_if(flags & 8, A::PlaceOnCutUpper) | only_if(flags & 16, A::PlaceOnCutLower) |
                                              only_if(flags & 32, A::FlipUpper) | only_if(flags & 64, A::FlipLower) |
                                              only_if(dowels > 0, A::CreateDowels) |
                                              only_if(!has_connectors && !with_groove && mo->cut_id.id().invalid(), A::InvalidateCutInfo);
        update_object_cut_id(mo->cut_id, attributes, dowels);
        const Transform3d m = Geometry::translation_transform(Vec3d(cx, cy, cz) - offset) * rotation;
        Cut cut(mo, 0, m, attributes);
        const ModelObjectPtrs *pieces;
        if (with_groove) {
            Cut::Groove g;
            g.depth = g.depth_init = groove[0];
            g.width = g.width_init = groove[1];
            g.flaps_angle = g.flaps_angle_init = float(groove[2] * PI / 180.);
            g.angle = g.angle_init = float(groove[3] * PI / 180.);
            // GLGizmoCut3D::m_radius: the radius of the object's bounding box.
            pieces = &cut.perform_with_groove(g, rotation, std::max(1, int(groove[4])), groove[5],
                                              float(mo->instance_bounding_box(0).radius()));
        } else
            pieces = &cut.perform_with_plane();
        // shortcut: Orca offers to repair open edges left by the cut (CGAL); not done here.
        // apply_cut_object_to_model(): the pieces replace the object (copies: the Cut owns its results).
        for (const ModelObject *p : *pieces)
            g_model.add_object(*p)->ensure_on_bed();
        g_model.delete_object(size_t(obj));
        return jint(pieces->size());
    } catch (const std::exception &e) {
        // The connectors were already added to the object: put back the model as it was before the cut.
        g_model = std::move(g_undo.back());
        g_undo.pop_back();
        throw_java(env, e.what());
        return 0;
    }
}

// Dovetail preview, as Orca's cut gizmo shows the tongue and groove before cutting: the groove cut of a copy of obj
// (cutObject's plane and groove arguments, both halves kept as they are). Returns [upper float count, upper triangles...,
// lower triangles...], each vertex x y z nx ny nz in obj's object coordinates (before its instance transformation).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_groovePreview(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy, jfloat cz,
                                                                     jfloat rx, jfloat ry, jfloatArray jgroove)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out{0.f};
    std::vector<float> groove(env->GetArrayLength(jgroove));
    env->GetFloatArrayRegion(jgroove, 0, jsize(groove.size()), groove.data());
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty() || groove.size() < 6)
        return env->NewFloatArray(0);
    try {
        Model scratch;
        ModelObject *mo = scratch.add_object(*g_model.objects[obj]);
        const Transform3d to_object = mo->instances.front()->get_matrix().inverse();
        const Vec3d offset = mo->instances.front()->get_offset();
        const Transform3d rotation = Geometry::rotation_transform(Vec3d(rx, ry, 0.));
        const Vec3d normal = rotation * Vec3d::UnitZ();
        using A = ModelObjectCutAttribute;
        Cut cut(mo, 0, Geometry::translation_transform(Vec3d(cx, cy, cz) - offset) * rotation, A::KeepUpper | A::KeepLower);
        Cut::Groove g;
        g.depth = g.depth_init = groove[0];
        g.width = g.width_init = groove[1];
        g.flaps_angle = g.flaps_angle_init = float(groove[2] * PI / 180.);
        g.angle = g.angle_init = float(groove[3] * PI / 180.);
        const ModelObjectPtrs &pieces = cut.perform_with_groove(g, rotation, std::max(1, int(groove[4])), groove[5],
                                                                float(mo->instance_bounding_box(0).radius()));
        std::vector<float> halves[2]; // upper, lower
        for (const ModelObject *p : pieces) {
            const Transform3d inst = p->instances.front()->get_matrix();
            const bool upper = normal.dot(p->instance_bounding_box(0).center() - Vec3d(cx, cy, cz)) > 0.;
            for (const ModelVolume *mv : p->volumes) {
                if (!mv->is_model_part())
                    continue;
                const Transform3f m = (to_object * inst * mv->get_matrix()).cast<float>();
                const indexed_triangle_set &its = mv->mesh().its;
                for (const stl_triangle_vertex_indices &f : its.indices) {
                    const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                    const Vec3f n = (b - a).cross(d - a).normalized();
                    for (const Vec3f *v : {&a, &b, &d})
                        halves[upper ? 0 : 1].insert(halves[upper ? 0 : 1].end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z()});
                }
            }
        }
        out[0] = float(halves[0].size());
        out.insert(out.end(), halves[0].begin(), halves[0].end());
        out.insert(out.end(), halves[1].begin(), halves[1].end());
    } catch (const std::exception &) {
        return env->NewFloatArray(0); // no preview for a plane the groove does not fit; the cut itself reports why
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// The world point where the ray meets the cut plane (through c, tilted rx, ry), if it lies inside obj's cross-section
// there (Orca ignores clicks outside the cut contours); else empty.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_cutPlanePoint(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy,
                                                                     jfloat cz, jfloat rx, jfloat ry, jfloat ox, jfloat oy,
                                                                     jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    jfloatArray none = env->NewFloatArray(0);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return none;
    const Transform3d rot = Geometry::rotation_transform(Vec3d(rx, ry, 0.));
    const Vec3d n = rot * Vec3d::UnitZ(), c(cx, cy, cz), o(ox, oy, oz), d(dx, dy, dz);
    const double den = n.dot(d);
    if (std::abs(den) < 1e-9)
        return none;
    const Vec3d p = o + (n.dot(c - o) / den) * d;
    // Inside the section when a ray along the plane from p crosses the object's parts an odd number of times.
    const Vec3d dir = rot * Vec3d(0.8017, 0.5977, 0.).normalized(); // an odd direction, to miss edges and vertices
    const ModelObject &mo = *g_model.objects[obj];
    int crossings = 0;
    for (const ModelVolume *v : mo.volumes) {
        if (!v->is_model_part())
            continue;
        const Transform3d inv = (mo.instances.front()->get_matrix() * v->get_matrix()).inverse();
        const Vec3d lo = inv * p, ld = inv.linear() * dir;
        const indexed_triangle_set &its = v->mesh().its;
        for (const stl_triangle_vertex_indices &f : its.indices) {
            const Vec3d a = its.vertices[f[0]].cast<double>(), e1 = its.vertices[f[1]].cast<double>() - a,
                        e2 = its.vertices[f[2]].cast<double>() - a, q = ld.cross(e2);
            const double det = e1.dot(q);
            if (std::abs(det) < 1e-12)
                continue;
            const Vec3d s = lo - a;
            const double u = s.dot(q) / det;
            if (u < 0. || u > 1.)
                continue;
            const Vec3d r = s.cross(e1);
            const double w = ld.dot(r) / det;
            if (w < 0. || u + w > 1.)
                continue;
            if (e2.dot(r) / det > 0.)
                ++crossings;
        }
    }
    if (crossings % 2 == 0)
        return none;
    const float out[3] = {float(p.x()), float(p.y()), float(p.z())};
    jfloatArray arr = env->NewFloatArray(3);
    env->SetFloatArrayRegion(arr, 0, 3, out);
    return arr;
}

// Volume vol's position in world coordinates (instance 0), as Orca's part manipulation panel shows it.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getVolumePosition(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float out[3] = {0, 0, 0};
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const Vec3d p = mo.instances.front()->get_matrix() * mo.volumes[vol]->get_offset();
        for (int i = 0; i < 3; ++i)
            out[i] = float(p[i]);
    }
    jfloatArray arr = env->NewFloatArray(3);
    env->SetFloatArrayRegion(arr, 0, 3, out);
    return arr;
}

// Moves volume vol to a world position; a moved part puts the object back on the bed.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setVolumePosition(JNIEnv *env, jclass, jint obj, jint vol, jfloat x, jfloat y, jfloat z)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size())
        return throw_java(env, "Bad object or volume index");
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    mo.volumes[vol]->set_offset(mo.instances.front()->get_matrix().inverse() * Vec3d(x, y, z));
    mo.invalidate_bounding_box();
    if (mo.volumes[vol]->is_model_part())
        mo.ensure_on_bed();
}

// Deletes volume vol; the object's last part cannot go, as in Orca (delete the object instead).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteVolume(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject &mo = *g_model.objects[obj];
    if (vol < 0 || size_t(vol) >= mo.volumes.size())
        return throw_java(env, "Bad volume index");
    const bool part = mo.volumes[vol]->is_model_part();
    if (part && std::count_if(mo.volumes.begin(), mo.volumes.end(), [](const ModelVolume *v) { return v->is_model_part(); }) == 1)
        return throw_java(env, "An object needs at least one part");
    push_undo();
    mo.delete_volume(size_t(vol));
    mo.invalidate_bounding_box();
    if (part)
        mo.ensure_on_bed();
}

// Orca's "Change type" (ObjectList::change_part_type): the volume becomes a ModelVolumeType; the last solid part cannot
// change, nor text / SVG volumes into support volumes. Volumes are re-sorted by type, as Orca; returns the new index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_setVolumeType(JNIEnv *env, jclass, jint obj, jint vol, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), vol;
    ModelObject &mo = *g_model.objects[obj];
    if (vol < 0 || size_t(vol) >= mo.volumes.size() || type < 0 || type > int(ModelVolumeType::SUPPORT_ENFORCER))
        return throw_java(env, "Bad volume or type"), vol;
    ModelVolume *v = mo.volumes[vol];
    if (int(v->type()) == type)
        return vol;
    if (v->is_model_part() && std::count_if(mo.volumes.begin(), mo.volumes.end(), [](const ModelVolume *m) { return m->is_model_part(); }) == 1)
        return throw_java(env, "The type of the last solid object part cannot be changed."), vol;
    if ((v->is_svg() || v->is_text()) && type >= int(ModelVolumeType::SUPPORT_BLOCKER))
        return throw_java(env, "Text and SVG parts cannot be support blockers or enforcers"), vol;
    push_undo();
    v->set_type(ModelVolumeType(type));
    mo.sort_volumes(true);
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
    return jint(std::find(mo.volumes.begin(), mo.volumes.end(), v) - mo.volumes.begin());
}

// Nearest hit of the world ray o + t*d on the printable parts of the objects (Orca picks by mesh, not by bounding box).
struct RayHit { int obj = -1, vol = -1; size_t face = 0; double t = std::numeric_limits<double>::max(); };

// skip: an (object, volume) to see through, e.g. the text being moved.
static RayHit ray_hit(const Vec3d &o, const Vec3d &d, std::pair<int, int> skip = {-1, -1})
{
    RayHit best;
    for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
        const ModelObject &mo = *g_model.objects[oi];
        if (mo.instances.empty())
            continue;
        // Cheap reject on the world bounding box first.
        const BoundingBoxf3 bb = mo.instance_bounding_box(0);
        double t0 = 0., t1 = std::numeric_limits<double>::max();
        bool miss = false;
        for (int k = 0; k < 3 && !miss; ++k) {
            if (std::abs(d[k]) < 1e-12) { miss = o[k] < bb.min[k] || o[k] > bb.max[k]; continue; }
            double a = (bb.min[k] - o[k]) / d[k], b = (bb.max[k] - o[k]) / d[k];
            if (a > b) std::swap(a, b);
            t0 = std::max(t0, a); t1 = std::min(t1, b);
            miss = t0 > t1 || t0 > best.t;
        }
        if (miss)
            continue;
        for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
            const ModelVolume *mv = mo.volumes[vi];
            if (!mv->is_model_part() || (int(oi) == skip.first && int(vi) == skip.second))
                continue;
            // The ray in the mesh's own coordinates; t stays the same parameter along it.
            const Transform3d inv = (mo.instances.front()->get_matrix() * mv->get_matrix()).inverse();
            const Vec3d lo = inv * o, ld = inv.linear() * d;
            const indexed_triangle_set &its = mv->mesh().its;
            for (size_t fi = 0; fi < its.indices.size(); ++fi) {
                const stl_triangle_vertex_indices &f = its.indices[fi];
                // Moller-Trumbore, both faces.
                const Vec3d a = its.vertices[f[0]].cast<double>(), e1 = its.vertices[f[1]].cast<double>() - a,
                            e2 = its.vertices[f[2]].cast<double>() - a;
                const Vec3d p = ld.cross(e2);
                const double det = e1.dot(p);
                if (std::abs(det) < 1e-12)
                    continue;
                const Vec3d s = lo - a;
                const double u = s.dot(p) / det;
                if (u < 0. || u > 1.)
                    continue;
                const Vec3d q = s.cross(e1);
                const double v = ld.dot(q) / det;
                if (v < 0. || u + v > 1.)
                    continue;
                const double t = e2.dot(q) / det;
                if (t > 0. && t < best.t)
                    best = {int(oi), int(vi), fi, t};
            }
        }
    }
    return best;
}

// ---- Orca's painting gizmos (GLGizmoFdmSupports, GLGizmoSeam, GLGizmoFuzzySkin): a TriangleSelector per model part of
// the object, painted by a circle or sphere cursor and written back to the part's facets when the stroke ends.
// type: 0 support (enforcer 1 / blocker 2), 1 seam (enforce 1 / block 2), 2 fuzzy skin (1), 3 colour (GLGizmoMmuSegmentation:
// state = filament number, 0 = the object's filament).
static FacetsAnnotation &paint_facets(ModelVolume &mv, int type)
{
    return type == 1 ? mv.seam_facets : type == 2 ? mv.fuzzy_skin_facets : type == 3 ? mv.mmu_segmentation_facets : mv.supported_facets;
}

struct PaintStroke {
    int obj = -1, type = 0;
    std::vector<std::pair<int, std::unique_ptr<TriangleSelector>>> selectors; // volume index, its selector
    int last_vol = -1;
    Vec3f last_hit; // mesh coordinates of the previous dab, for the capsule between dabs (Orca's DoublePointCursor)
};
static PaintStroke g_paint;

// GLGizmoPainterBase::update_from_model_object, at each stroke's start: selectors from the parts' current facets.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintBegin(JNIEnv *env, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    g_paint = PaintStroke();
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo(); // Orca: one snapshot per stroke
    g_paint.obj = obj;
    g_paint.type = type;
    ModelObject &mo = *g_model.objects[obj];
    for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
        ModelVolume &mv = *mo.volumes[vi];
        if (!mv.is_model_part())
            continue;
        auto sel = std::make_unique<TriangleSelector>(mv.mesh());
        sel->deserialize(paint_facets(mv, type).get_data(), true);
        g_paint.selectors.emplace_back(int(vi), std::move(sel));
    }
}

// One dab of the brush where the ray meets the object: state 0 erases. radius in mm, sphere or circle cursor, eye the
// camera position; overhang > 0 paints only overhangs up to that angle (Orca's "Highlight overhang areas" painting).
// fill >= 0: Orca's Smart fill instead, the faces joined to the hit one within that angle (seed fill). Returns false when
// the ray misses the object.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_paintAt(JNIEnv *, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy,
                                                             jfloat dz, jfloat ex, jfloat ey, jfloat ez, jfloat radius, jint state,
                                                             jboolean sphere, jfloat overhang, jfloat fill)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_paint.obj < 0 || size_t(g_paint.obj) >= g_model.objects.size())
        return JNI_FALSE;
    const RayHit hit = ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz));
    if (hit.obj != g_paint.obj) {
        g_paint.last_vol = -1;
        return JNI_FALSE;
    }
    auto it = std::find_if(g_paint.selectors.begin(), g_paint.selectors.end(), [&](const auto &p) { return p.first == hit.vol; });
    if (it == g_paint.selectors.end())
        return JNI_FALSE;
    const ModelObject &mo = *g_model.objects[g_paint.obj];
    const ModelVolume &mv = *mo.volumes[hit.vol];
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d trafo = mi.get_matrix() * mv.get_matrix();
    const Transform3d trafo_no_translate = mi.get_transformation().get_matrix_no_offset() * mv.get_matrix_no_offset();
    const Transform3d inv = trafo.inverse();
    const Vec3f local_hit = (inv * (Vec3d(ox, oy, oz) + hit.t * Vec3d(dx, dy, dz))).cast<float>();
    const Vec3f camera = (inv * Vec3d(ex, ey, ez)).cast<float>();
    const auto type = sphere ? TriangleSelector::CursorType::SPHERE : TriangleSelector::CursorType::CIRCLE;
    const TriangleSelector::ClippingPlane clp;
    if (fill >= 0.f) {
        it->second->seed_fill_select_triangles(local_hit, int(hit.face), trafo_no_translate, clp, fill, overhang, Vec3f::UnitZ(), true);
        it->second->seed_fill_apply_on_triangles(EnforcerBlockerType(state));
        return JNI_TRUE;
    }
    std::unique_ptr<TriangleSelector::Cursor> cursor =
        g_paint.last_vol == hit.vol && (g_paint.last_hit - local_hit).norm() > 1e-4f
            ? TriangleSelector::DoublePointCursor::cursor_factory(g_paint.last_hit, local_hit, camera, radius, type, trafo, clp)
            : TriangleSelector::SinglePointCursor::cursor_factory(local_hit, camera, radius, type, trafo, clp);
    it->second->select_patch(int(hit.face), std::move(cursor), EnforcerBlockerType(state), trafo_no_translate, true, overhang);
    g_paint.last_vol = hit.vol;
    g_paint.last_hit = local_hit;
    return JNI_TRUE;
}

// GLGizmoFdmSupports::update_model_object: the stroke into the parts' facets.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintEnd(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_paint.obj >= 0 && size_t(g_paint.obj) < g_model.objects.size()) {
        ModelObject &mo = *g_model.objects[g_paint.obj];
        for (auto &[vi, sel] : g_paint.selectors)
            if (size_t(vi) < mo.volumes.size())
                paint_facets(*mo.volumes[vi], g_paint.type).set(*sel);
    }
    g_paint = PaintStroke();
}

// Orca's "Erase all painting" of one kind on the object.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintClear(JNIEnv *, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return;
    push_undo();
    for (ModelVolume *mv : g_model.objects[obj]->volumes)
        paint_facets(*mv, type).reset();
}

// Orca's Gap fill (TriangleSelectorPatch::update_triangles_per_patch + update_selector_triangles, GUI code there): every
// connected patch of one state smaller than gap_area mm² takes the state of a neighbouring patch.
struct GapFiller : TriangleSelector {
    using TriangleSelector::TriangleSelector;
    void gap_fill(float gap_area)
    {
        auto [neighbors, neighbors_propagated] = precompute_all_neighbors();
        std::vector<bool> visited(m_triangles.size(), false);
        for (size_t start = 0; start < m_triangles.size(); ++start) {
            if (visited[start] || !m_triangles[start].valid() || m_triangles[start].is_split())
                continue;
            const EnforcerBlockerType state = m_triangles[start].get_state();
            std::vector<int> facets;
            std::set<EnforcerBlockerType> neighbor_types;
            double area = 0.;
            std::queue<int> queue;
            queue.push(int(start));
            while (!queue.empty()) {
                const int f = queue.front();
                queue.pop();
                if (visited[f])
                    continue;
                visited[f] = true;
                facets.push_back(f);
                const auto &v = m_triangles[f].verts_idxs;
                area += (m_vertices[v[0]].v - m_vertices[v[1]].v).cross(m_vertices[v[0]].v - m_vertices[v[2]].v).norm() / 2.;
                std::vector<int> touching;
                append_touching_subtriangles(neighbors[f](0), v[1], v[0], touching);
                append_touching_subtriangles(neighbors[f](1), v[2], v[1], touching);
                append_touching_subtriangles(neighbors[f](2), v[0], v[2], touching);
                for (int n : neighbors_propagated[f])
                    if (n != -1 && !m_triangles[n].is_split())
                        touching.push_back(n);
                for (int t : touching) {
                    if (t < 0)
                        continue;
                    if (m_triangles[t].get_state() != state)
                        neighbor_types.insert(m_triangles[t].get_state());
                    else if (!visited[t])
                        queue.push(t);
                }
            }
            // Orca colours a fragment by the first (lowest) neighbouring state and applies that.
            if (area < gap_area && !neighbor_types.empty())
                for (int f : facets)
                    m_triangles[f].set_state(*neighbor_types.begin());
        }
    }
};

// Applies Gap fill to the object's painting of one kind (one undo step, as Orca's "Perform" button).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintGapFill(JNIEnv *, jclass, jint obj, jint type, jfloat area)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return;
    push_undo();
    for (ModelVolume *mv : g_model.objects[obj]->volumes) {
        if (!mv->is_model_part())
            continue;
        GapFiller sel(mv->mesh());
        sel.deserialize(paint_facets(*mv, type).get_data(), true);
        sel.gap_fill(area);
        paint_facets(*mv, type).set(sel);
    }
}

// The painted triangles of one kind, in object coordinates with 10 floats per vertex (as getVolumeOverlay), in Orca's
// colours: support enforcers green / blockers red, seam enforce blue / block red, fuzzy skin orange. During a stroke the
// live selectors are drawn.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_paintOverlay(JNIEnv *env, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const bool live = g_paint.obj == obj && g_paint.type == type;
        for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
            const ModelVolume &mv = *mo.volumes[vi];
            if (!mv.is_model_part())
                continue;
            const TriangleSelector *sel = nullptr;
            if (live)
                for (auto &p : g_paint.selectors)
                    if (p.first == int(vi))
                        sel = p.second.get();
            const Transform3f m = mv.get_matrix().cast<float>();
            // Colour painting: every filament's state, opaque in that filament's colour.
            const auto *fcols = g_bundle ? g_bundle->project_config.option<ConfigOptionStrings>("filament_colour") : nullptr;
            const int states = type == 3 ? int(fcols != nullptr ? fcols->values.size() : 1) : 2;
            for (int state = 1; state <= states; ++state) {
                if (type == 2 && state == 2)
                    continue;
                std::array<float, 4> fc{0.95f, 0.55f, 0.15f, 1.f};
                if (type == 3) {
                    unsigned rgb = 0;
                    if (fcols != nullptr && size_t(state - 1) < fcols->values.size() && sscanf(fcols->values[state - 1].c_str(), "#%6x", &rgb) == 1)
                        fc = {((rgb >> 16) & 255) / 255.f, ((rgb >> 8) & 255) / 255.f, (rgb & 255) / 255.f, 1.f};
                }
                const std::array<float, 4> c = type == 3 ? fc : type == 2 ? std::array<float, 4>{1.f, 0.55f, 0.f, 0.85f}
                    : state == 1 ? (type == 1 ? std::array<float, 4>{0.27f, 0.27f, 1.f, 0.85f} : std::array<float, 4>{0.2f, 0.85f, 0.2f, 0.85f})
                                 : std::array<float, 4>{1.f, 0.2f, 0.2f, 0.85f};
                const indexed_triangle_set its = sel ? sel->get_facets(EnforcerBlockerType(state))
                                                     : paint_facets(const_cast<ModelVolume &>(mv), type).get_facets(mv, EnforcerBlockerType(state));
                for (const stl_triangle_vertex_indices &f : its.indices) {
                    const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                    const Vec3f n = (b - a).cross(d - a).normalized();
                    for (const Vec3f *v : {&a, &b, &d})
                        out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), c[0], c[1], c[2], c[3]});
                }
            }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_pick(JNIEnv *, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz)).obj;
}

// Object and volume the world ray hits first ({-1, -1} for none); only printable parts are hit.
JNIEXPORT jintArray JNICALL Java_app_orcadroid_Native_pickVolume(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const RayHit hit = ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz));
    const jint out[2] = {hit.obj, hit.vol};
    jintArray arr = env->NewIntArray(2);
    env->SetIntArrayRegion(arr, 0, 2, out);
    return arr;
}

// ---- Measure (Orca's GLGizmoMeasure): Measuring runs on a volume's mesh with the linear part of its world transform
// applied (register_single_mesh_pick); features come back in world coordinates.
// shortcut: one cache entry per volume and transform, never trimmed; fine for a session's handful of measured parts.
static std::map<std::pair<size_t, std::string>, std::unique_ptr<Measure::Measuring>> g_measuring;

// Feature as floats: type, pt1 (3), pt2 (3), value, has pt3, pt3 (3), then for planes the plane's triangles
// (count of floats, x y z per vertex, world coordinates) for highlighting.
static std::vector<float> feature_floats(const Measure::SurfaceFeature &f)
{
    const Vec3d p1 = f.get_pt1(), p2 = f.get_pt2();
    const std::optional<Vec3d> &p3 = f.get_pt3();
    return {float(int(f.get_type())), float(p1.x()), float(p1.y()), float(p1.z()), float(p2.x()), float(p2.y()), float(p2.z()),
            float(f.get_value()), p3 ? 1.f : 0.f, p3 ? float(p3->x()) : 0.f, p3 ? float(p3->y()) : 0.f, p3 ? float(p3->z()) : 0.f};
}

static Measure::SurfaceFeature feature_at(const float *f)
{
    std::optional<Vec3d> p3;
    if (f[8] != 0.f)
        p3 = Vec3d(f[9], f[10], f[11]);
    return Measure::SurfaceFeature(Measure::SurfaceFeatureType(int(f[0])), Vec3d(f[1], f[2], f[3]), Vec3d(f[4], f[5], f[6]), p3, f[7]);
}

// A plane carries, after its triangles, its edges and circles in world coordinates (count, then 12 floats each): Orca's
// get_measurement reads them (world_plane_features) to measure a plane against an edge or circle.
static Measure::SurfaceFeature feature_from(JNIEnv *env, jfloatArray a)
{
    std::vector<float> f(size_t(env->GetArrayLength(a)));
    env->GetFloatArrayRegion(a, 0, jsize(f.size()), f.data());
    Measure::SurfaceFeature sf = feature_at(f.data());
    if (sf.get_type() == Measure::SurfaceFeatureType::Plane) {
        sf.world_plane_features = std::make_shared<std::vector<Measure::SurfaceFeature>>();
        const size_t at = f.size() > 12 ? 13 + size_t(f[12]) : f.size();
        if (at < f.size())
            for (size_t k = at + 1; k + 12 <= std::min(f.size(), at + 1 + size_t(f[at])); k += 12)
                sf.world_plane_features->push_back(feature_at(&f[k]));
    }
    return sf;
}

// The hit volume's Measuring (cached) with its transforms: world, and base (world's linear part, already in the mesh).
struct MeasureHit
{
    Measure::Measuring *m = nullptr;
    Transform3d world, base;
};
static MeasureHit measuring_for(const RayHit &hit)
{
    const ModelObject &mo = *g_model.objects[hit.obj];
    const ModelVolume &mv = *mo.volumes[hit.vol];
    MeasureHit r;
    r.world = mo.instances.front()->get_matrix() * mv.get_matrix();
    r.base = Transform3d::Identity();
    r.base.linear() = r.world.linear();
    std::ostringstream key;
    key << r.base.linear();
    auto &m = g_measuring[{mv.id().id, key.str()}];
    if (!m) {
        indexed_triangle_set its = mv.mesh().its;
        for (Vec3f &v : its.vertices)
            v = (r.base * v.cast<double>()).cast<float>();
        if (r.base.linear().determinant() < 0.)
            its_flip_triangles(its);
        m = std::make_unique<Measure::Measuring>(its);
    }
    r.m = m.get();
    return r;
}

// Touch snapping (Orca snaps within 0.025..0.5 mm of the mouse, too fine for a finger): the snap targets of the flat face
// under the world ray, in world coordinates, as feature_floats (12 each): a point per corner (edge end), then its edges
// and circles. The app picks the one nearest the finger on screen.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measureCandidates(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz,
                                                                          jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj >= 0) {
        const MeasureHit mh = measuring_for(hit);
        const Transform3d to_world = mh.world * mh.base.inverse();
        const Vec3d local_hit = mh.world.inverse() * (o + hit.t * d);
        if (std::optional<Measure::SurfaceFeature> plane = mh.m->get_feature(hit.face, mh.base * local_hit, Transform3d::Identity(), true);
            plane && plane->get_type() == Measure::SurfaceFeatureType::Plane) {
            std::vector<Measure::SurfaceFeature> corners, rest;
            for (Measure::SurfaceFeature f : mh.m->get_plane_features(unsigned(std::get<0>(plane->get_plane())))) {
                f.translate(to_world);
                if (f.get_type() == Measure::SurfaceFeatureType::Edge)
                    for (const Vec3d &p : {f.get_pt1(), f.get_pt2()})
                        if (std::none_of(corners.begin(), corners.end(), [&p](const auto &c) { return (c.get_pt1() - p).norm() < 1e-4; }))
                            corners.emplace_back(p);
                if (f.get_type() == Measure::SurfaceFeatureType::Edge || f.get_type() == Measure::SurfaceFeatureType::Circle)
                    rest.push_back(f);
            }
            for (const auto *list : {&corners, &rest})
                for (const Measure::SurfaceFeature &f : *list) {
                    const std::vector<float> v = feature_floats(f);
                    out.insert(out.end(), v.begin(), v.end());
                }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// The feature (point, edge, circle or plane) under the world ray, as Orca's measure tool highlights it; empty if none.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measureFeature(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx,
                                                                       jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj >= 0) {
        const MeasureHit mh = measuring_for(hit);
        Measure::Measuring *m = mh.m;
        const Transform3d &world = mh.world, &base = mh.base;
        const Vec3d local_hit = world.inverse() * (o + hit.t * d);
        if (std::optional<Measure::SurfaceFeature> f = m->get_feature(hit.face, base * local_hit, world * base.inverse(), false)) {
            out = feature_floats(*f);
            if (f->get_type() == Measure::SurfaceFeatureType::Plane) {
                const indexed_triangle_set &its = m->get_its();
                const Transform3d to_world = world * base.inverse();
                std::vector<float> tris;
                for (int t : m->get_plane_triangle_indices(std::get<0>(f->get_plane())))
                    for (int k = 0; k < 3; ++k) {
                        const Vec3d v = to_world * its.vertices[its.indices[t][k]].cast<double>();
                        tris.insert(tris.end(), {float(v.x()), float(v.y()), float(v.z())});
                    }
                out.push_back(float(tris.size()));
                out.insert(out.end(), tris.begin(), tris.end());
                std::vector<float> edges;
                for (Measure::SurfaceFeature e : m->get_plane_features(unsigned(std::get<0>(f->get_plane())))) {
                    e.translate(to_world);
                    const std::vector<float> v = feature_floats(e);
                    edges.insert(edges.end(), v.begin(), v.end());
                }
                out.push_back(float(edges.size()));
                out.insert(out.end(), edges.begin(), edges.end());
            }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Measure::get_measurement(a, b) as Orca's panel shows it: has angle, angle (rad); has distance, distance, from (3), to (3);
// has xyz, dx, dy, dz. The distance is the strict one, else the infinite one (lines extended).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measure(JNIEnv *env, jclass, jfloatArray a, jfloatArray b)
{
    const Measure::MeasurementResult r = Measure::get_measurement(feature_from(env, a), feature_from(env, b), true);
    std::vector<float> out(14, 0.f);
    if (r.angle) { out[0] = 1.f; out[1] = float(r.angle->angle); }
    const std::optional<Measure::DistAndPoints> &dist = r.distance_strict ? r.distance_strict : r.distance_infinite;
    if (dist) {
        out[2] = 1.f; out[3] = float(dist->dist);
        for (int k = 0; k < 3; ++k) { out[4 + k] = float(dist->from[k]); out[7 + k] = float(dist->to[k]); }
    }
    if (r.distance_xyz) { out[10] = 1.f; for (int k = 0; k < 3; ++k) out[11 + k] = float((*r.distance_xyz)[k]); }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ---- Text emboss (Orca's GLGizmoEmboss + EmbossJob): text from a TrueType file becomes a part, negative part or
// modifier lying on the tapped surface of the object, built as EmbossJob's try_create_mesh does (one shape, no
// per-glyph projection), placed by create_transformation_onto_surface like Orca's "add text" on a right click.
// shortcut: no "use surface", per-glyph placement, distance from surface, saved styles or keep-up lock yet.
static std::map<std::string, Emboss::FontFileWithCache> g_fonts;

// Text options as the Kotlin side sends them (Orca's emboss style: GLGizmoEmboss's inputs, in its units).
struct TextArgs {
    std::string text, font;
    float size, depth, boldness, skew, angle_deg; // angle: clockwise degrees, as Orca's Rotation slider
    int char_gap, line_gap, align, type;           // align: FontProp::HorizontalAlign
};

static TextArgs text_args(JNIEnv *env, jstring text, jstring font, jfloatArray f, jintArray i)
{
    float fv[5];
    int iv[4];
    env->GetFloatArrayRegion(f, 0, 5, fv);
    env->GetIntArrayRegion(i, 0, 4, iv);
    return {to_string(env, text), to_string(env, font), fv[0], fv[1], fv[2], fv[3], fv[4], iv[0], iv[1], iv[2], iv[3]};
}

// EmbossJob's try_create_mesh projection: SAFE_SURFACE_OFFSET 0.015 mm; a raised part starts just under the
// surface, an engraving reaches down.
static TriangleMesh emboss_mesh(const ExPolygons &shapes, const EmbossShape &shape, int type)
{
    const double depth = shape.projection.depth;
    const double offset = type == int(ModelVolumeType::MODEL_PART) ? -0.015 : 0.015 - depth;
    Emboss::ProjectTransform project(std::make_unique<Emboss::ProjectZ>(depth / shape.scale),
                                     Eigen::Translation<double, 3>(0., 0., offset) * Eigen::Scaling(shape.scale));
    return TriangleMesh(Emboss::polygons2model(shapes, project));
}

// The text's mesh in its own coordinates, as EmbossJob's try_create_mesh makes it (one shape, no per-glyph
// projection), plus the style and shape Orca stores on the volume. Empty mesh and an error message on failure.
static TriangleMesh text_mesh(const TextArgs &t, EmbossStyle &style, EmbossShape &shape, std::string &error)
{
    if (t.text.empty())
        return error = "Type some text first", TriangleMesh();
    Emboss::FontFileWithCache &font = g_fonts[t.font];
    if (!font.has_value()) {
        font = Emboss::FontFileWithCache(Emboss::create_font_file(t.font.c_str()));
        if (!font.has_value())
            return error = "Can't load the font", TriangleMesh();
    }
    style.name = boost::filesystem::path(t.font).stem().string();
    style.path = t.font;
    style.type = EmbossStyle::Type::file_path;
    FontProp &fp = style.prop;
    fp.size_in_mm = std::clamp(t.size, 0.1f, 1000.f); // GLGizmoEmboss limits
    // Orca leaves an option unset at its zero default (that is how it stores them in 3MF).
    auto opt = [](auto v) { return v == 0 ? std::nullopt : std::make_optional(v); };
    fp.char_gap = opt(std::clamp(t.char_gap, -20000, 20000));
    fp.line_gap = opt(std::clamp(t.line_gap, -20000, 20000));
    fp.boldness = opt(std::clamp(t.boldness, -5e5f, 5e5f));
    fp.skew = opt(std::clamp(t.skew, -100.f, 100.f));
    fp.align.first = FontProp::HorizontalAlign(std::clamp(t.align, 0, 2));
    shape = EmbossShape();
    shape.projection.depth = std::clamp(double(t.depth), 0.01, 1e4);
    shape.scale = Emboss::get_text_shape_scale(fp, *font.font_file);
    shape.shapes_with_ids = Emboss::text2vshapes(font, boost::nowide::widen(t.text), fp);
    const ExPolygons shapes = union_with_delta(shape, Emboss::UNION_DELTA, Emboss::UNION_MAX_ITERATIN);
    if (shapes.empty())
        return error = "The font has no shapes for this text", TriangleMesh();
    TriangleMesh mesh = emboss_mesh(shapes, shape, t.type);
    if (mesh.empty())
        error = "The text gave an empty shape";
    return mesh;
}

static void write_text(ModelVolume &v, const TextArgs &t, const EmbossStyle &style, const EmbossShape &shape)
{
    v.name = t.text;
    std::replace(v.name.begin(), v.name.end(), '\n', ' ');
    v.emboss_shape = shape;
    v.text_configuration = TextConfiguration{style, t.text};
}

// Orca's text rotation (SurfaceDrag calc_angle): the text's up direction about its normal, CCW radians; 0 if it
// lies too flat to tell.
static double text_angle(const Transform3d &world) { return Emboss::calc_up(world, 0.9).value_or(0.f); }

static void set_text_angle(ModelVolume &v, const ModelObject &mo, double angle_deg)
{
    const double want = -angle_deg * M_PI / 180.; // the slider is clockwise degrees, stored CCW radians
    const double diff = want - text_angle(mo.instances.front()->get_matrix() * v.get_matrix());
    if (std::abs(diff) > 1e-6)
        v.set_transformation(v.get_matrix() * Eigen::AngleAxisd(diff, Vec3d::UnitZ())); // do_local_z_rotate
}

// World placement onto the surface the ray hits (EmbossJob: create_transformation_onto_surface, UP_LIMIT 0.9).
static std::optional<Transform3d> surface_at(const Vec3d &o, const Vec3d &d, int obj, std::pair<int, int> skip = {-1, -1})
{
    const RayHit hit = ray_hit(o, d, skip);
    if (hit.obj != obj)
        return std::nullopt;
    const ModelObject &mo = *g_model.objects[obj];
    const ModelVolume &hv = *mo.volumes[hit.vol];
    const Transform3d world = mo.instances.front()->get_matrix() * hv.get_matrix();
    const indexed_triangle_set &its = hv.mesh().its;
    const stl_triangle_vertex_indices &tri = its.indices[hit.face];
    const Vec3d a = world * its.vertices[tri[0]].cast<double>(), b = world * its.vertices[tri[1]].cast<double>(),
                c = world * its.vertices[tri[2]].cast<double>();
    return Emboss::create_transformation_onto_surface(o + hit.t * d, (b - a).cross(c - a).normalized(), 0.9);
}

// Orca's surface drag, by tap: text volume vol moves to where the world ray meets the object (not the text itself),
// keeping its rotation.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_moveText(JNIEnv *env, jclass, jint obj, jint vol, jfloat ox, jfloat oy, jfloat oz,
                                                          jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size() ||
        !g_model.objects[obj]->volumes[vol]->emboss_shape)
        return throw_java(env, "Not a text or SVG part");
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj, {obj, vol});
    if (!surface)
        return throw_java(env, "Tap on the selected object where the text goes");
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    const double angle_deg = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
    push_undo();
    v.set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(v, mo, angle_deg);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// Text emboss: a new text volume of type on the surface of obj the world ray hits; returns its index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addText(JNIEnv *env, jclass, jint obj, jstring jtext, jstring jfont, jfloatArray f,
                                                         jintArray i, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const TextArgs t = text_args(env, jtext, jfont, f, i);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), -1;
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj);
    if (!surface)
        return throw_java(env, "Tap on the selected object where the text goes"), -1;
    EmbossStyle style;
    EmbossShape shape;
    std::string error;
    TriangleMesh mesh = text_mesh(t, style, shape, error);
    if (mesh.empty())
        return throw_java(env, error.c_str()), -1;
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *v = mo.add_volume(std::move(mesh), ModelVolumeType(t.type), false);
    v->calculate_convex_hull();
    v->config.set_key_value("extruder", new ConfigOptionInt(0));
    v->source.is_from_builtin_objects = true;
    v->set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(*v, mo, t.angle_deg);
    write_text(*v, t, style, shape);
    mo.invalidate_bounding_box();
    if (t.type == int(ModelVolumeType::MODEL_PART))
        mo.ensure_on_bed();
    return jint(mo.volumes.size() - 1);
}

// Orca's text editing (EmbossUpdateJob): the text volume's mesh is rebuilt from new options where it lies.
// snapshot: take an undo step (the first change of an edit, not every keystroke).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_updateText(JNIEnv *env, jclass, jint obj, jint vol, jstring jtext, jstring jfont,
                                                            jfloatArray f, jintArray i, jboolean snapshot)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const TextArgs t = text_args(env, jtext, jfont, f, i);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size() ||
        !g_model.objects[obj]->volumes[vol]->text_configuration)
        return throw_java(env, "Not a text part");
    EmbossStyle style;
    EmbossShape shape;
    std::string error;
    TriangleMesh mesh = text_mesh(t, style, shape, error);
    if (mesh.empty())
        return throw_java(env, error.c_str());
    if (snapshot)
        push_undo();
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    v.set_mesh(std::move(mesh));
    v.set_new_unique_id();
    v.calculate_convex_hull();
    v.invalidate_convex_hull_2d();
    if (int(v.type()) != t.type)
        v.set_type(ModelVolumeType(t.type));
    set_text_angle(v, mo, t.angle_deg);
    write_text(v, t, style, shape);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// ---- SVG emboss (Orca's GLGizmoSVG): the paths of an SVG file as a part, negative part or modifier on the tapped
// surface, made as GLGizmoSVG's select_shape (nanosvg, 0.1 mm tesselation, 10 mm deep by default) and EmbossJob.
// shortcut: size is one width with the aspect ratio kept, applied through the shape's scale (Orca scales the volume and
// can unlock the ratio); no mirror, "use surface" or distance from surface.
static int unique_svg_number = 0;

// Shapes of the SVG at path; empty with an error message when it can't be used (Orca's messages).
static bool svg_shape(const std::string &path, EmbossShape &shape, std::string &error)
{
    EmbossShape::SvgFile svg;
    svg.path = path;
    if (!boost::filesystem::exists(path))
        return error = "File does NOT exist (" + path + ").", false;
    if (init_image(svg) == nullptr)
        return error = "Nano SVG parser can't load from file (" + path + ").", false;
    const double tol_mm = .1; // GLGizmoSVG get_tesselation_tolerance(1.)
    NSVGLineParams params{tol_mm * tol_mm / SCALING_FACTOR / SCALING_FACTOR};
    shape.shapes_with_ids = create_shape_with_ids(*svg.image, params); // centred, as Orca uses SVGs
    shape.final_shape = {};                                           // union_with_delta's cache of the old shapes
    if (shape.shapes_with_ids.empty())
        return error = "SVG file does NOT contain a single path to be embossed (" + path + ").", false;
    // Orca gives the SVG its place in a project 3MF when saving the project (Plater create_unique_3mf_filepath).
    svg.path_in_3mf = "3D/" + boost::filesystem::path(path).stem().string() + "_" + std::to_string(++unique_svg_number) + ".svg";
    shape.svg_file = std::move(svg);
    return true;
}

// A loaded 3MF brings the SVG's data but not its shapes: parse them again from it, as GLGizmoSVG does on opening.
static void ensure_svg_shapes(EmbossShape &es)
{
    if (!es.shapes_with_ids.empty() || !es.svg_file)
        return;
    if (NSVGimage *image = init_image(*es.svg_file)) {
        const double tol_mm = .1;
        es.shapes_with_ids = create_shape_with_ids(*image, NSVGLineParams{tol_mm * tol_mm / SCALING_FACTOR / SCALING_FACTOR});
        es.final_shape = {};
    }
}

// SVG options: f = width mm (0 for the file's own size), depth mm, rotation (clockwise degrees); type.
static TriangleMesh svg_mesh(EmbossShape &shape, const float *f, int type, std::string &error)
{
    shape.projection.depth = std::clamp(double(f[1]), 0.01, 1e4);
    shape.scale = SCALING_FACTOR;
    ExPolygons shapes = union_with_delta(shape, Emboss::UNION_DELTA, Emboss::UNION_MAX_ITERATIN);
    if (shapes.empty())
        return error = "SVG file does NOT contain a single path to be embossed.", TriangleMesh();
    const double natural = get_extents(shapes).size().x() * SCALING_FACTOR;
    if (f[0] > 0.f && natural > 0.)
        shape.scale = SCALING_FACTOR * std::clamp(double(f[0]), 0.1, 1e4) / natural;
    return emboss_mesh(shapes, shape, type);
}

static void write_svg(ModelVolume &v, const EmbossShape &shape)
{
    v.name = boost::filesystem::path(shape.svg_file->path).stem().string();
    v.emboss_shape = shape;
    v.text_configuration.reset();
}

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addSvg(JNIEnv *env, jclass, jint obj, jstring jpath, jfloatArray jf, jint type,
                                                        jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float f[3];
    env->GetFloatArrayRegion(jf, 0, 3, f);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), -1;
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj);
    if (!surface)
        return throw_java(env, "Tap on the selected object where the SVG goes"), -1;
    EmbossShape shape;
    std::string error;
    if (!svg_shape(to_string(env, jpath), shape, error))
        return throw_java(env, error.c_str()), -1;
    TriangleMesh mesh = svg_mesh(shape, f, type, error);
    if (mesh.empty())
        return throw_java(env, error.empty() ? "The SVG gave an empty shape" : error.c_str()), -1;
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *v = mo.add_volume(std::move(mesh), ModelVolumeType(type), false);
    v->calculate_convex_hull();
    v->config.set_key_value("extruder", new ConfigOptionInt(0));
    v->source.is_from_builtin_objects = true;
    v->set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(*v, mo, f[2]);
    write_svg(*v, shape);
    mo.invalidate_bounding_box();
    if (type == int(ModelVolumeType::MODEL_PART))
        mo.ensure_on_bed();
    return jint(mo.volumes.size() - 1);
}

// Rebuilds SVG volume vol with new options; path empty keeps its file. snapshot: take an undo step first.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_updateSvg(JNIEnv *env, jclass, jint obj, jint vol, jstring jpath, jfloatArray jf,
                                                           jint type, jboolean snapshot)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float f[3];
    env->GetFloatArrayRegion(jf, 0, 3, f);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size())
        return throw_java(env, "Not an SVG part");
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    if (!v.emboss_shape || !v.emboss_shape->svg_file)
        return throw_java(env, "Not an SVG part");
    EmbossShape shape = *v.emboss_shape;
    ensure_svg_shapes(shape);
    std::string error;
    const std::string path = to_string(env, jpath);
    if (!path.empty() && path != shape.svg_file->path && !svg_shape(path, shape, error))
        return throw_java(env, error.c_str());
    TriangleMesh mesh = svg_mesh(shape, f, type, error);
    if (mesh.empty())
        return throw_java(env, error.empty() ? "The SVG gave an empty shape" : error.c_str());
    if (snapshot)
        push_undo();
    v.set_mesh(std::move(mesh));
    v.set_new_unique_id();
    v.calculate_convex_hull();
    v.invalidate_convex_hull_2d();
    if (int(v.type()) != type)
        v.set_type(ModelVolumeType(type));
    set_text_angle(v, mo, f[2]);
    write_svg(v, shape);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// An SVG volume's options: path, then "width depth rotation type" tab separated; empty if not an SVG.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_getSvg(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const ModelVolume &v = *mo.volumes[vol];
        if (v.emboss_shape && v.emboss_shape->svg_file && !v.text_configuration) {
            EmbossShape es = *v.emboss_shape;
            ensure_svg_shapes(es);
            const double width = get_extents(es.shapes_with_ids).size().x() * es.scale;
            const double angle = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
            std::ostringstream ss;
            ss << width << '\t' << es.projection.depth << '\t' << angle << '\t' << int(v.type());
            out = {es.svg_file->path, ss.str()};
        }
    }
    jobjectArray arr = env->NewObjectArray(jsize(out.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t k = 0; k < out.size(); ++k) {
        jstring js = env->NewStringUTF(out[k].c_str());
        env->SetObjectArrayElement(arr, jsize(k), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

// GLGizmoFlatten::on_render: obj's candidate faces (instance 0) as translucent triangles in object coordinates, in
// volumeHighlight's layout (x y z, normal, RGBA per vertex), in Orca's FLATTEN_COLOR. shortcut: no hover colour (touch).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_layOnFacePlanes(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && !g_model.objects[obj]->instances.empty()) {
        const ModelObject &mo = *g_model.objects[obj];
        const Transform3d no_offset = mo.instances.front()->get_matrix_no_offset();
        for (const LayOnFacePlane &p : lay_on_face_planes(mo, no_offset)) {
            // The outline is in the plane frame, where the face is horizontal: back to object coordinates.
            const Transform3d to_object = no_offset.inverse() * p.to_plane_frame.inverse();
            std::vector<Vec3f> pts;
            for (const Vec3d &q : p.outline)
                pts.push_back((to_object * q + 0.02 * p.normal).cast<float>()); // a hair off the face, against z-fighting
            const Vec3f n = p.normal.cast<float>();
            for (size_t k = 1; k + 1 < pts.size(); ++k) // convex: a fan
                for (const Vec3f *v : {&pts[0], &pts[k], &pts[k + 1]})
                    out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), 0.96f, 0.93f, 0.93f, 0.5f});
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's Lay on Face: the flat face of obj (instance 0) under the world ray goes down onto the bed. Returns false when
// the tap is not on one of Orca's candidate faces (lay_on_face_planes drops small and curved ones).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_layOnFace(JNIEnv *env, jclass, jint obj, jfloat ox, jfloat oy, jfloat oz,
                                                               jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj != obj || g_model.objects[obj]->instances.empty())
        return false;
    ModelObject &mo = *g_model.objects[obj];
    const ModelInstance &inst = *mo.instances.front();
    const Transform3d no_offset = inst.get_matrix_no_offset();
    const std::vector<LayOnFacePlane> planes = lay_on_face_planes(mo, no_offset);
    const Vec3d point = inst.get_matrix().inverse() * (o + hit.t * d);
    // A tap lands on the mesh, so allow a little more than the CLI's 0.01 mm for faces Orca flattens slightly.
    const int i = find_plane_at_point(planes, no_offset, point, 0.1);
    if (i < 0)
        return false;
    push_undo();
    lay_on_face(mo, 0, planes[i].normal);
    return true;
}

// ---- Brim ears (Orca's GLGizmoBrimEars): points on the object, in its own coordinates, each with a radius; Brim.cpp
// prints an ear at each when the object's brim type is "painted".
static ModelObject *object_at(jint obj) { return obj >= 0 && size_t(obj) < g_model.objects.size() ? g_model.objects[obj] : nullptr; }

// World x, y, z and radius per ear of obj (instance 0).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_brimEars(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (ModelObject *mo = object_at(obj); mo && !mo->instances.empty())
        for (BrimPoint p : mo->brim_points) {
            const Vec3f w = p.transform(mo->instances.front()->get_matrix());
            out.insert(out.end(), {w.x(), w.y(), w.z(), p.head_front_radius});
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's default ear radius: 8 first-layer line widths, within 0.1..100 mm.
JNIEXPORT jfloat JNICALL Java_app_orcadroid_Native_brimEarDefaultRadius(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const DynamicPrintConfig cfg = current_config();
    const double nozzle = cfg.option<ConfigOptionFloats>("nozzle_diameter")->get_at(0);
    return std::clamp(float(cfg.get_abs_value("initial_layer_line_width", nozzle) * 8.), 0.1f, 100.f);
}

// An ear where the world ray meets obj (Orca adds one where the mouse clicks the object).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_addBrimEar(JNIEnv *env, jclass, jint obj, jfloat radius, jfloat ox, jfloat oy, jfloat oz,
                                                            jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    ModelObject *mo = object_at(obj);
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (!mo || hit.obj != obj)
        return throw_java(env, "Tap the selected object near the bed where an ear goes");
    push_undo();
    const Vec3d local = mo->instances.front()->get_matrix().inverse() * (o + hit.t * d);
    mo->brim_points.emplace_back(local.cast<float>(), std::clamp(float(radius), 0.1f, 100.f));
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_removeBrimEar(JNIEnv *, jclass, jint obj, jint index)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (ModelObject *mo = object_at(obj); mo && index >= 0 && size_t(index) < mo->brim_points.size()) {
        push_undo();
        mo->brim_points.erase(mo->brim_points.begin() + index);
    }
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_clearBrimEars(JNIEnv *, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (ModelObject *mo = object_at(obj); mo && !mo->brim_points.empty()) {
        push_undo();
        mo->brim_points.clear();
    }
}

// GLGizmoBrimEars::generate_points (a gizmo member upstream, copied): corners sharper than max_angle, after
// simplifying the outline by the detection length.
static Points brim_ear_points(Polygon poly, float detection_length, float max_angle, bool is_outer)
{
    const coordf_t angle_threshold = (180 - max_angle) * PI / 180.0;
    if (detection_length > 0) {
        Points points = poly.points;
        points.push_back(points.front());
        points = MultiPoint::_douglas_peucker(points, detection_length / SCALING_FACTOR);
        if (points.size() > 4)
            points.erase(points.end() - 1);
        poly.points = points;
    }
    return is_outer ? poly.convex_points(angle_threshold) : poly.concave_points(angle_threshold);
}

// Orca's Auto-generate: the object's first layer (GLGizmoBrimEars::first_layer_slicer, at 0.1 mm) gets an ear at
// each sharp corner; returns how many were added.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_autoBrimEars(JNIEnv *env, jclass, jint obj, jfloat radius, jfloat maxAngle,
                                                             jfloat detection)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    ModelObject *mo = object_at(obj);
    if (!mo || mo->instances.empty())
        return throw_java(env, "Bad object index"), 0;
    const Transform3d inst = mo->instances.front()->get_matrix();
    MeshSlicingParamsEx params;
    params.mode = MeshSlicingParams::SlicingMode::Regular;
    params.closing_radius = 0.1f;
    params.extra_offset = 0.05f;
    params.resolution = 0.01;
    ExPolygons part_ex, negative_ex;
    for (const ModelVolume *v : mo->volumes) {
        if (!v->is_model_part() && !v->is_negative_volume())
            continue;
        indexed_triangle_set its = v->mesh().its;
        if (its.indices.empty())
            continue;
        MeshSlicingParamsEx p(params);
        p.trafo = p.trafo * inst * v->get_matrix();
        if (p.trafo.rotation().determinant() < 0.)
            its_flip_triangles(its);
        ExPolygons layer = slice_mesh_ex(its, std::vector<float>{0.1f}, p).front();
        if (v->is_model_part())
            part_ex = union_ex(part_ex, layer);
        else
            negative_ex = union_ex(negative_ex, layer);
    }
    const ExPolygons first_layer = diff_ex(part_ex, negative_ex);
    Points ears;
    for (const ExPolygon &e : first_layer) {
        append(ears, brim_ear_points(e.contour, detection, maxAngle, true));
        Polygons holes = e.holes;
        polygons_reverse(holes);
        for (const Polygon &h : holes)
            append(ears, brim_ear_points(h, detection, maxAngle, false));
    }
    push_undo();
    int added = 0;
    for (const Point &p : ears) {
        const Vec3d local = inst.inverse() * Vec3d(unscale<double>(p.x()), unscale<double>(p.y()), -0.0001);
        const BrimPoint bp(local.cast<float>(), std::clamp(float(radius), 0.1f, 100.f));
        // Orca's add_point_to_cache skips duplicates.
        if (std::find(mo->brim_points.begin(), mo->brim_points.end(), bp) == mo->brim_points.end()) {
            mo->brim_points.push_back(bp);
            ++added;
        }
    }
    return added;
}

// A text volume's options in TextArgs order: text, font, then "size depth boldness skew angle char_gap line_gap
// align type" (tab separated); empty if the volume holds no text.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_getText(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const ModelVolume &v = *mo.volumes[vol];
        if (v.text_configuration) {
            const TextConfiguration &tc = *v.text_configuration;
            const FontProp &fp = tc.style.prop;
            const double angle = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
            std::ostringstream ss;
            ss << fp.size_in_mm << '\t' << (v.emboss_shape ? v.emboss_shape->projection.depth : 1.) << '\t' << fp.boldness.value_or(0.f)
               << '\t' << fp.skew.value_or(0.f) << '\t' << angle << '\t' << fp.char_gap.value_or(0) << '\t' << fp.line_gap.value_or(0)
               << '\t' << int(fp.align.first) << '\t' << int(v.type());
            // A 3MF from another computer keeps only the font's file name: fall back to a system font of that name.
            std::string font = tc.style.path;
            if (!boost::filesystem::exists(font))
                font = "/system/fonts/" + boost::filesystem::path(font).filename().string();
            out = {tc.text, font, ss.str()};
        }
    }
    jobjectArray arr = env->NewObjectArray(jsize(out.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t k = 0; k < out.size(); ++k) {
        jstring js = env->NewStringUTF(out[k].c_str());
        env->SetObjectArrayElement(arr, jsize(k), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

// Instance 0 state, 31 floats: [0..15] model matrix (column-major, for GL), [16..21] world bbox min/max,
// [22..24] offset, [25..27] rotation (radians, XYZ Euler), [28..30] scale along the object's own axes.
static jfloatArray instance_state(JNIEnv *env, ModelObject &mo)
{
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d &m = mi.get_matrix();
    const BoundingBoxf3 bb = mo.instance_bounding_box(0);
    const Vec3d off = mi.get_offset(), rot = mi.get_rotation();
    float out[31];
    for (int i = 0; i < 16; ++i)
        out[i] = float(m.data()[i]); // Eigen is column-major, like GL
    for (int i = 0; i < 3; ++i) {
        out[16 + i] = float(bb.min[i]);
        out[19 + i] = float(bb.max[i]);
        out[22 + i] = float(off[i]);
        out[25 + i] = float(rot[i]);
    }
    for (int i = 0; i < 3; ++i)
        out[28 + i] = float(mi.get_scaling_factor()[i]);
    jfloatArray arr = env->NewFloatArray(31);
    env->SetFloatArrayRegion(arr, 0, 31, out);
    return arr;
}

// Orca's + / - (Plater::increase_instances, decrease_instances): one more instance, offset from the last by 5% of the
// bed's larger side in X and Y; or the last one removed (never the first). Returns the instance count.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_changeInstances(JNIEnv *env, jclass, jint obj, jboolean add)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    ModelObject &mo = *g_model.objects[obj];
    if (!add && mo.instances.size() < 2)
        return jint(mo.instances.size());
    push_undo();
    if (add) {
        const ModelInstance &last = *mo.instances.back();
        const double offset = 0.05 * bed_box().size().maxCoeff();
        mo.add_instance(last.get_offset() + Vec3d(offset, offset, 0.), last.get_scaling_factor(), last.get_rotation(), last.get_mirror());
    } else
        mo.delete_last_instance();
    mo.invalidate_bounding_box();
    return jint(mo.instances.size());
}

// The object's other instances (Orca's copies, "×N" in the object list): their matrices, 16 floats each, column-major.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_instanceCopies(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (size_t i = 1; i < g_model.objects[obj]->instances.size(); ++i) {
            const Transform3d &m = g_model.objects[obj]->instances[i]->get_matrix();
            for (int k = 0; k < 16; ++k)
                out.push_back(float(m.data()[k]));
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's "Scale to fit" (Selection::scale_to_fit_print_volume): uniform scale so the object fills the build volume
// of the current plate, centred on it and on the bed. Returns the instance state, like setInstance.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_scaleToFit(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return nullptr;
    ModelObject &mo = *g_model.objects[obj];
    ModelInstance &mi = *mo.instances.front();
    const BoundingBoxf bed = bed_box();
    const double height = current_config().opt_float("printable_height");
    // 1/100 mm on all sides against false out-of-volume detections from rounding, as Orca.
    const Vec3d box = mo.instance_bounding_box(0).size() + 0.01 * Vec3d::Ones();
    const double s = std::min({bed.size().x() / box.x(), bed.size().y() / box.y(), height / box.z()});
    if (s > 0. && std::abs(s - 1.) > 1e-6)
        mi.set_scaling_factor(mi.get_scaling_factor() * s);
    mo.invalidate_bounding_box();
    const Vec2d target = bed.center() + plate_origin(bed, g_current_plate);
    const Vec3d c = mo.instance_bounding_box(0).center();
    mi.set_offset(mi.get_offset() + Vec3d(target.x() - c.x(), target.y() - c.y(), 0.));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
    return instance_state(env, mo);
}

JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getInstance(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return nullptr;
    }
    return instance_state(env, *g_model.objects[obj]);
}

// Sets position, rotation (radians) and scale per local axis of instance 0, then drops it onto the bed.
// allowSink keeps an object that is partly below the bed there (Orca's sinking); otherwise it rests on the bed.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_setInstance(JNIEnv *env, jclass, jint obj, jfloat x, jfloat y, jfloat z,
                                                                    jfloat rx, jfloat ry, jfloat rz, jfloat sx, jfloat sy,
                                                                    jfloat sz, jboolean allowSink)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || !(sx > 0.f && sy > 0.f && sz > 0.f)) {
        throw_java(env, "Bad object index or scale");
        return nullptr;
    }
    ModelObject &mo = *g_model.objects[obj];
    ModelInstance &mi = *mo.instances.front();
    mi.set_rotation(Vec3d(rx, ry, rz));
    mi.set_scaling_factor(Vec3d(sx, sy, sz));
    mi.set_offset(Vec3d(x, y, z));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed(allowSink);
    return instance_state(env, mo);
}

// Sets the first instance's whole transform (column-major 4x4), as Orca's gizmos on a multi-selection do: a group
// stretched along a world axis skews rotated members, which Euler angles and a scale cannot hold.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_setInstanceMatrix(JNIEnv *env, jclass, jint obj, jfloatArray matrix, jboolean allowSink)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || env->GetArrayLength(matrix) != 16) {
        throw_java(env, "Bad object index or matrix");
        return nullptr;
    }
    float f[16];
    env->GetFloatArrayRegion(matrix, 0, 16, f);
    Transform3d m;
    for (int i = 0; i < 16; ++i)
        m.data()[i] = double(f[i]);
    if (std::abs(m.linear().determinant()) < 1e-9) {
        throw_java(env, "Degenerate transform");
        return nullptr;
    }
    ModelObject &mo = *g_model.objects[obj];
    mo.instances.front()->set_transformation(Geometry::Transformation(m));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed(allowSink);
    return instance_state(env, mo);
}

// Orca's object list: per object "object\t<name>\t<instances>\t<setting overrides>", followed by one
// "volume\t<ModelVolumeType>\t<name>\t<setting overrides>\t<1 if text / SVG>" per part, modifier or negative volume.
// Each row ends with its filament ("extruder", 1-based; a volume's 0 follows the object, an object's 0 is filament 1).
// Setting overrides Orca lists under an object or volume; the filament ("extruder") shows in its own column there.
static size_t overrides(const ModelConfig &config) { return config.size() - (config.has("extruder") ? 1 : 0); }

JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_objectList(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> rows;
    for (const ModelObject *mo : g_model.objects) {
        const bool printable = mo->printable && std::any_of(mo->instances.begin(), mo->instances.end(), [](const ModelInstance *i) { return i->printable; });
        rows.push_back("object\t" + one_line(mo->name) + '\t' + std::to_string(mo->instances.size()) + '\t' + std::to_string(overrides(mo->config)) +
                       '\t' + (printable ? "1" : "0") + '\t' + std::to_string(std::max(1, mo->config.has("extruder") ? mo->config.extruder() : 1)));
        for (const ModelVolume *mv : mo->volumes)
            rows.push_back("volume\t" + std::to_string(int(mv->type())) + '\t' + one_line(mv->name) + '\t' + std::to_string(overrides(mv->config)) +
                           (mv->is_text() || mv->is_svg() ? "\t1" : "\t0") + '\t' + std::to_string(mv->config.has("extruder") ? mv->config.extruder() : 0));
    }
    return to_java(env, rows);
}

// Orca's object list filament column: the object's (vol -1) or a part's filament, 1-based (0: a part follows the object).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setExtruder(JNIEnv *env, jclass, jint obj, jint vol, jint extruder)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject &mo = *g_model.objects[obj];
    if (vol >= int(mo.volumes.size()))
        return throw_java(env, "Bad part index");
    push_undo();
    (vol < 0 ? mo.config : mo.volumes[vol]->config).set_key_value("extruder", new ConfigOptionInt(vol < 0 ? std::max(1, int(extruder)) : int(extruder)));
}

// Orca's object menu Printable (ObjectList::toggle_printable_state): every instance of the object. Slicing leaves
// unprintable instances out (ModelInstance::is_printable).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setPrintable(JNIEnv *env, jclass, jint obj, jboolean printable)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo();
    for (ModelInstance *i : g_model.objects[obj]->instances)
        i->printable = printable;
}

// Renames an object (its name labels it in the G-code, for the printer's object exclusion).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_renameObject(JNIEnv *env, jclass, jint obj, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo();
    g_model.objects[obj]->name = to_string(env, name);
}

// Settings of object obj (vol == -1), of its volume vol (>= 0) or of its height range -2 - vol (Orca's Height
// Range Modifier, in Z order), as Orca's object list edits them; null if out of range.
static ModelConfig *model_config(int obj, int vol)
{
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return nullptr;
    ModelObject *mo = g_model.objects[obj];
    if (vol <= -2) {
        auto it = mo->layer_config_ranges.begin();
        for (int r = -2 - vol; r > 0 && it != mo->layer_config_ranges.end(); --r)
            ++it;
        return it != mo->layer_config_ranges.end() ? &it->second : nullptr;
    }
    if (vol < 0)
        return &mo->config;
    return size_t(vol) < mo->volumes.size() ? &mo->volumes[vol]->config : nullptr;
}

// Keys the object or volume overrides, in Orca's order, without the filament ("extruder").
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_objectOptionKeys(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> keys;
    if (const ModelConfig *mc = model_config(obj, vol))
        for (const std::string &k : mc->keys())
            if (k != "extruder")
                keys.push_back(k);
    return to_java(env, keys);
}

// Override values as the editor shows them ("" where not overridden).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_objectOptionValues(JNIEnv *env, jclass, jint obj, jint vol, jobjectArray keys)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    const ModelConfig *mc = model_config(obj, vol);
    for (jsize i = 0, n = env->GetArrayLength(keys); i < n; ++i) {
        auto *k = static_cast<jstring>(env->GetObjectArrayElement(keys, i));
        const ConfigOptionDef *def = print_config_def.get(to_string(env, k));
        env->DeleteLocalRef(k);
        out.push_back(mc && def ? option_text(mc->get(), *def, 0) : std::string());
    }
    return to_java(env, out);
}

// Sets an override from the editor's text; null value adds the key with the current process value, as Orca's
// "Add settings" does. Throws on values Orca would reject.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setObjectOption(JNIEnv *env, jclass, jint obj, jint vol, jstring key, jstring value)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    ModelConfig *mc = model_config(obj, vol);
    const std::string k = to_string(env, key);
    const ConfigOptionDef *def = print_config_def.get(k);
    if (!mc || !def)
        return throw_java(env, "Bad object or setting");
    try {
        DynamicPrintConfig cfg = mc->get();
        if (!cfg.has(k)) {
            const DynamicPrintConfig global = current_config();
            const ConfigOption *opt = global.option(k);
            if (!opt)
                return throw_java(env, ("Unknown setting " + k).c_str());
            cfg.set_key_value(k, opt->clone()); // starts from the process value; vectors keep their other elements
        }
        if (value != nullptr)
            set_option_text(cfg, *def, 0, to_string(env, value));
        push_undo();
        mc->assign_config(std::move(cfg));
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

// Removes an override; the object then follows the process again.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_removeObjectOption(JNIEnv *env, jclass, jint obj, jint vol, jstring key)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (ModelConfig *mc = model_config(obj, vol)) {
        push_undo();
        mc->erase(to_string(env, key));
    }
}

// Orca's Height Range Modifier: the object's height ranges, min and max Z (mm, from the object's bottom) each.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_layerRanges(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (const auto &r : g_model.objects[obj]->layer_config_ranges) {
            out.push_back(float(r.first.first));
            out.push_back(float(r.first.second));
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ObjectList::get_default_layer_config: a new range starts with the object's (or process) layer height.
static ModelConfig default_layer_config(const ModelObject &mo)
{
    DynamicPrintConfig config;
    const double h = mo.config.has("layer_height") ? mo.config.opt_float("layer_height") : current_config().opt_float("layer_height");
    config.set_key_value("layer_height", new ConfigOptionFloat(h));
    config.set_key_value("extruder", new ConfigOptionInt(0));
    ModelConfig mc;
    mc.assign_config(config);
    return mc;
}

// Adds a height range as Orca: the first one is 0-2 mm (ObjectList::layers_editing); after range [after]
// (ObjectList::add_layer_range_after_current) it continues 2 mm past the last, fills the gap to the next, or splits a
// touching next range in two. Returns false when there is no room.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_addLayerRange(JNIEnv *env, jclass, jint obj, jint after)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return JNI_FALSE;
    }
    ModelObject &mo = *g_model.objects[obj];
    auto &ranges = mo.layer_config_ranges;
    const double min_h = 0.07; // shortcut: Orca asks the extruder's min_layer_height; this is its common default
    if (ranges.empty() || after < 0) {
        if (!ranges.empty())
            return JNI_FALSE; // Orca only makes the first range this way
        push_undo();
        ranges[{0.0, 2.0}] = default_layer_config(mo);
        return JNI_TRUE;
    }
    auto it = ranges.begin();
    for (int r = after; r > 0 && it != ranges.end(); --r)
        ++it;
    if (it == ranges.end())
        return JNI_FALSE;
    const t_layer_height_range cur = it->first;
    auto next = std::next(it);
    if (next == ranges.end()) {
        push_undo();
        ranges[{cur.second, cur.second + 2.0}] = default_layer_config(mo);
        return JNI_TRUE;
    }
    const t_layer_height_range nr = next->first;
    if (cur.second == nr.first) {
        const double delta = nr.second - nr.first;
        if (delta < 2 * min_h - EPSILON)
            return JNI_FALSE;
        const double middle = nr.first + std::max(min_h, 0.5 * delta);
        push_undo();
        ModelConfig old = next->second;
        ranges.erase(next);
        ranges[{middle, nr.second}] = old;
        ranges[{cur.second, middle}] = default_layer_config(mo);
        return JNI_TRUE;
    }
    if (nr.first - cur.second < min_h - EPSILON)
        return JNI_FALSE;
    push_undo();
    ranges[{cur.second, nr.first}] = default_layer_config(mo);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteLayerRange(JNIEnv *env, jclass, jint obj, jint index)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    auto &ranges = g_model.objects[obj]->layer_config_ranges;
    auto it = ranges.begin();
    for (int r = index; r > 0 && it != ranges.end(); --r)
        ++it;
    if (it == ranges.end())
        return;
    push_undo();
    ranges.erase(it);
}

// Orca's range editor (ObjectList::edit_layer_range): new min and max Z; refused when empty or overlapping another.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setLayerRange(JNIEnv *env, jclass, jint obj, jint index, jfloat lo, jfloat hi)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    auto &ranges = g_model.objects[obj]->layer_config_ranges;
    auto it = ranges.begin();
    for (int r = index; r > 0 && it != ranges.end(); --r)
        ++it;
    if (it == ranges.end())
        return throw_java(env, "Bad range");
    if (!(lo >= 0.f && hi > lo))
        return throw_java(env, "The range's top must be above its bottom");
    for (auto o = ranges.begin(); o != ranges.end(); ++o)
        if (o != it && double(lo) < o->first.second - EPSILON && double(hi) > o->first.first + EPSILON)
            return throw_java(env, "Ranges cannot overlap");
    push_undo();
    ModelConfig config = it->second;
    ranges.erase(it);
    ranges[{double(lo), double(hi)}] = config;
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo();
    g_model.delete_object(size_t(obj));
}

// Orca's Center (Selection::center): the object's box centred on the current plate, in X and Y.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_centerObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo();
    ModelObject &mo = *g_model.objects[obj];
    ModelInstance &mi = *mo.instances.front();
    const Vec2d target = bed_center() + plate_origin(bed_box(), g_current_plate);
    const Vec3d c = mo.instance_bounding_box(0).center();
    mi.set_offset(mi.get_offset() + Vec3d(target.x() - c.x(), target.y() - c.y(), 0.));
    mo.invalidate_bounding_box();
}

// Orca's Convert from inch / from meter (Plater::convert_unit): the object scaled 25.4x or 1000x into a new object at
// the end of the list. Returns its index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_convertUnits(JNIEnv *env, jclass, jint obj, jboolean fromMeter)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return -1;
    }
    push_undo();
    ModelObjectPtrs converted;
    g_model.objects[obj]->convert_units(converted, fromMeter ? ConversionType::CONV_FROM_METER : ConversionType::CONV_FROM_INCH, {});
    g_model.delete_object(size_t(obj));
    Model owner; // frees the converted objects (ModelObject's destructor is Model's)
    owner.objects = converted;
    for (ModelObject *c : converted)
        g_model.add_object(*c)->ensure_on_bed();
    return jint(g_model.objects.size()) - 1;
}

// Orca's File > New project: an empty plate, keeping the selected presets. Undoable here (Orca clears the history).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_newProject(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    push_undo();
    g_model.clear_objects();
    g_model.plates_custom_gcodes.clear();
    g_calib = Calib_Params();
    g_plate_count = 1;
    g_current_plate = 0;
    g_plate_configs.clear();
    g_plate_names.clear();
    g_tower_pos.clear();
}

// Orca's File > Export > Export all objects as STL: every instance of every object, merged, as a binary STL.
// shortcut: Orca subtracts negative parts first (CSG); here only the positive parts are written.
// With obj >= 0, that object only (its object menu's Export as one STL).
// drc: Orca's "Export as DRC" (Draco, DRC_BITS_DEFAULT quantization as Orca's default drc_bits preference).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_exportStl(JNIEnv *env, jclass, jstring path, jint obj, jboolean drc)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    TriangleMesh all;
    for (size_t k = 0; k < g_model.objects.size(); ++k) {
        if (obj >= 0 && size_t(obj) != k)
            continue;
        const ModelObject *mo = g_model.objects[k];
        TriangleMesh parts;
        for (const ModelVolume *v : mo->volumes)
            if (v->is_model_part()) {
                TriangleMesh m(v->mesh());
                m.transform(v->get_matrix(), true);
                parts.merge(m);
            }
        for (const ModelInstance *i : mo->instances) {
            TriangleMesh m = parts;
            m.transform(i->get_matrix(), true);
            all.merge(m);
        }
    }
    const std::string file = to_string(env, path);
    if (all.empty() || !(drc ? store_drc(file.c_str(), &all, DRC_BITS_DEFAULT) : store_stl(file.c_str(), &all, true)))
        throw_java(env, "Nothing to export or the file could not be written");
}

// Copies an object, placed 10 mm further along X and Y. Returns the new object's index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_duplicateObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return -1;
    }
    push_undo();
    ModelObject *copy = g_model.add_object(*g_model.objects[obj]);
    ModelInstance &mi = *copy->instances.front();
    mi.set_offset(mi.get_offset() + Vec3d(10., 10., 0.));
    copy->invalidate_bounding_box();
    return jint(g_model.objects.size() - 1);
}

// Orca's Mirror > Along X/Y/Z axis: a mirror along the world axis through the instance origin (Selection::mirror).
// shortcut: Orca puts the mirror into the instance transformation; the app's pose (rotation, scale) has no mirror, so
// it goes into the parts' meshes instead, which slices the same (a text part's text can no longer be edited after it).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_mirrorObject(JNIEnv *env, jclass, jint obj, jint axis)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || axis < 0 || axis > 2) {
        throw_java(env, "Bad object index or axis");
        return;
    }
    push_undo();
    ModelObject &mo = *g_model.objects[obj];
    Transform3d m = mo.instances.front()->get_matrix_no_offset();
    Vec3d s = Vec3d::Ones();
    s(axis) = -1.;
    const Transform3d local = m.inverse() * Geometry::scale_transform(s) * m;
    // In each part's mesh (faces turned back outward), so no transformation is mirrored: Orca's split re-centres pieces
    // by an offset that ignores the part's own matrix.
    for (ModelVolume *v : mo.volumes) { // ModelVolume::transform_this_mesh, which is protected
        TriangleMesh mesh = v->mesh();
        mesh.transform(Transform3d(v->get_matrix().inverse() * local * v->get_matrix()), true);
        v->set_mesh(std::move(mesh));
        v->calculate_convex_hull();
        v->set_new_unique_id();
    }
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
}

// Orca's Split > To objects (Plater::priv::split_object): one object per unconnected piece, kept in place.
// Returns how many objects it made (1: nothing to split).
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_splitToObjects(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    Model copy = g_model;
    ModelObjectPtrs pieces;
    copy.objects[obj]->split(&pieces, false);
    const jint n = jint(pieces.size());
    if (n > 1) {
        push_undo();
        g_model.delete_object(size_t(obj));
        for (ModelObject *p : pieces) {
            ModelObject *added = g_model.add_object(*p);
            added->ensure_on_bed();
        }
    }
    return n;
}

// Orca's Split > To parts (ObjectList::split): the object's single part becomes one part per unconnected piece.
// Returns the part count (1: nothing to split); throws when the object already has several parts.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_splitToParts(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    ModelObject &mo = *g_model.objects[obj];
    if (mo.volumes.size() != 1) {
        throw_java(env, "Split to parts works on an object with one part.");
        return 0;
    }
    if (!mo.volumes.front()->is_splittable())
        return 1;
    push_undo();
    mo.volumes.front()->split(1, false);
    mo.input_file.clear();
    mo.invalidate_bounding_box();
    return jint(mo.volumes.size());
}

// Orca's default arrange settings for the current config (init_arrange_params in ArrangeJob.cpp): auto spacing, no rotation.
static arrangement::ArrangeParams arrange_params(const DynamicPrintConfig &config)
{
    Print print;
    print.apply(g_model, config);
    const PrintConfig &pc = print.config();
    auto [skirt_offset, skirt_width] = print.object_skirt_offset();
    (void)skirt_width;

    arrangement::ArrangeParams params;
    params.clearance_height_to_rod = pc.extruder_clearance_height_to_rod.value;
    params.clearance_height_to_lid = pc.extruder_clearance_height_to_lid.value;
    params.clearance_dist_to_rod   = pc.extruder_clearance_dist_to_rod.value;
    params.clearance_radius        = pc.extruder_clearance_radius.value + skirt_offset * 2;
    params.object_skirt_offset     = skirt_offset;
    params.printable_height        = pc.printable_height.value;
    params.nozzle_height           = pc.nozzle_height.value;
    params.align_center            = pc.best_object_pos.value;
    params.is_seq_print            = pc.print_sequence.value == PrintSequence::ByObject;
    params.min_obj_distance        = 0; // "0 means auto spacing", Orca's default
    if (params.is_seq_print)
        params.bed_shrink_x = params.bed_shrink_y = BED_SHRINK_SEQ_PRINT;
    params.compacted_tower = !params.is_seq_print && wipe_tower_sparse_layers_skipped(pc);
    // shortcut: belt printers, excluded bed regions and the wipe tower are not kept clear yet; add with plates (Phase D).

    return params;
}

// Orca's "Fill bed with copies" / "Fill bed with instances" (FillBedJob): as many copies of the object as fit around
// what is already on the current plate. Returns how many were added; one undo step.
// shortcut: Orca switches to a grid of empty cells above 100 copies; here the arranger always places them.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_fillBed(JNIEnv *env, jclass, jint obj, jboolean asInstances)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        const BoundingBoxf bed = bed_box();
        const Vec2d origin = plate_origin(bed, g_current_plate);
        const Point shift = scaled<coord_t>(origin);
        ModelObject *mo = g_model.objects[obj];
        // The object's printable instances move freely (priority 1, kept); everything else on the plate stays put.
        arrangement::ArrangePolygons selected, unselected;
        std::vector<ModelInstance *> kept;
        for (ModelObject *o : g_model.objects)
            for (size_t i = 0; i < o->instances.size(); ++i) {
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(o->instances[i], config);
                ap.translation -= shift;
                if (o == mo && o->instances[i]->printable) {
                    ++ap.priority;
                    ap.itemid = int(selected.size());
                    selected.push_back(std::move(ap));
                    kept.push_back(o->instances[i]);
                } else if (plate_of(bed, *o, i) == g_current_plate) {
                    ap.bed_idx = 0;
                    ap.itemid = int(unselected.size());
                    unselected.push_back(std::move(ap));
                }
            }
        if (selected.empty())
            return 0;
        // The most copies that could fit by area; the arranger keeps those that really do.
        const double sc = scaled<double>(1.) * scaled<double>(1.);
        const ExPolygons grown = offset_ex(selected.front().poly, float(params.min_obj_distance / 2));
        const double item_area = (grown.empty() ? selected.front().poly : grown.front()).area() / sc;
        double fixed_area = selected.size() * item_area;
        for (const auto &ap : unselected)
            fixed_area += ap.poly.area() / sc;
        arrangement::update_arrange_items(selected, unselected, &config, params);
        const Points bedpts = get_shrink_bedpts(&config, params);
        const int candidates = std::max(0, int((Polygon(bedpts).area() / sc - fixed_area) / item_area));
        const arrangement::ArrangePolygon tmpl = selected.front();
        for (int i = 0; i < candidates; ++i) {
            arrangement::ArrangePolygon ap = tmpl;
            ap.priority = 0;
            ap.bed_idx = 36; // PartPlateList::MAX_PLATES_COUNT, as FillBedJob: not on any plate yet
            ap.itemid = -1;
            selected.push_back(std::move(ap));
        }
        bool stop = false;
        params.stopcondition = [&stop] { return stop; };
        params.on_packed = [&stop](const arrangement::ArrangePolygon &ap) { stop = ap.bed_idx > 0 && ap.priority == 0; };
        arrangement::arrange(selected, unselected, bedpts, params);

        int added = 0;
        for (const auto &ap : selected)
            added += ap.priority == 0 && ap.bed_idx == 0;
        if (added == 0)
            return 0;
        push_undo();
        ModelInstance *source = mo->instances.front();
        const size_t old_objects = g_model.objects.size();
        for (size_t k = 0; k < selected.size(); ++k) {
            const arrangement::ArrangePolygon &ap = selected[k];
            if (ap.bed_idx != 0)
                continue;
            const Vec2d t = ap.translation.cast<double>() + scaled<double>(origin);
            if (k < kept.size()) // the object's own instances come first and keep their order
                kept[k]->apply_arrange_result(t, ap.rotation);
            else if (asInstances)
                mo->add_instance(*source)->apply_arrange_result(t, ap.rotation);
            else {
                ModelObject *copy = g_model.add_object(*mo);
                copy->name = mo->name + " " + std::to_string(g_model.objects.size() - old_objects);
                copy->clear_instances();
                copy->add_instance(*source)->apply_arrange_result(t, ap.rotation);
                copy->invalidate_bounding_box();
            }
        }
        mo->invalidate_bounding_box();
        return added;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Orca's Variable layer height panel (GLCanvas3D::LayersEditing): action 0 Reset, 1 Adaptive (quality 0..1, Orca's
// "Quality / Speed"), 2 Smooth (radius 1..10, keep min), -1 only read. Returns the profile as z, height pairs (the
// object's own, or the even default when it has none). One undo step per change.
// shortcut: no brush on a height bar (Orca's mouse editing); shrinkage compensation is taken as none.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_layerProfile(JNIEnv *env, jclass, jint obj, jint action, jfloat quality,
                                                                     jint radius, jboolean keepMin)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return nullptr;
    }
    ModelObject &mo = *g_model.objects[obj];
    std::vector<double> profile;
    try {
        const SlicingParameters sp = PrintObject::slicing_parameters(current_config(), mo, float(mo.max_z()), Vec3d::Ones());
        if (action >= 0)
            push_undo();
        if (action == 0)
            mo.layer_height_profile.clear();
        else if (action == 1)
            mo.layer_height_profile.set(layer_height_profile_adaptive(sp, mo, std::clamp(quality, 0.f, 1.f)));
        else if (action == 2) {
            std::vector<double> current = mo.layer_height_profile.get();
            PrintObject::update_layer_height_profile(mo, sp, current);
            mo.layer_height_profile.set(smooth_height_profile(current, sp,
                HeightProfileSmoothingParams(unsigned(std::clamp(int(radius), 1, 10)), keepMin)));
        }
        profile = mo.layer_height_profile.get();
        PrintObject::update_layer_height_profile(mo, sp, profile);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
    std::vector<float> out(profile.begin(), profile.end());
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's plate menu "Arrange current plate": the instances on the current plate, arranged on it alone.
// Returns how many did not fit (left where they were).
static jint arrange_on_plate(JNIEnv *env, const std::vector<bool> *chosen);

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrangePlate(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return arrange_on_plate(env, nullptr);
}

// Orca's "Arrange selection" (Shift+A): the given objects arranged on the current plate around what else is on it.
// Returns how many did not fit.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrangeObjects(JNIEnv *env, jclass, jintArray objs)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<bool> chosen(g_model.objects.size(), false);
    std::vector<jint> idx(env->GetArrayLength(objs));
    env->GetIntArrayRegion(objs, 0, jsize(idx.size()), idx.data());
    for (jint i : idx)
        if (i >= 0 && size_t(i) < chosen.size())
            chosen[i] = true;
    return arrange_on_plate(env, &chosen);
}

// Arranges on the current plate: every instance on it (chosen == null), or the chosen objects' instances with the
// plate's other instances as fixed obstacles.
static jint arrange_on_plate(JNIEnv *env, const std::vector<bool> *chosen)
{
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        const BoundingBoxf bed = bed_box();
        const Vec2d origin = plate_origin(bed, g_current_plate);
        arrangement::ArrangePolygons selected, unselected;
        std::vector<ModelInstance *> instances;
        for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
            ModelObject *mo = g_model.objects[oi];
            const bool pick = chosen && (*chosen)[oi];
            for (size_t i = 0; i < mo->instances.size(); ++i) {
                const bool on_plate = plate_of(bed, *mo, i) == g_current_plate;
                if (!pick && !on_plate)
                    continue;
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(mo->instances[i], config);
                ap.translation -= scaled<coord_t>(origin);
                if (chosen && !pick) {
                    ap.bed_idx = 0; // fixed obstacle
                    unselected.push_back(std::move(ap));
                    continue;
                }
                ap.itemid = int(selected.size());
                selected.push_back(std::move(ap));
                instances.push_back(mo->instances[i]);
            }
        }
        if (selected.empty())
            return 0;
        push_undo();
        arrangement::update_arrange_items(selected, unselected, &config, params);
        arrangement::arrange(selected, unselected, get_shrink_bedpts(&config, params), params);
        int misfits = 0;
        for (size_t i = 0; i < selected.size(); ++i) {
            const arrangement::ArrangePolygon &ap = selected[i];
            if (ap.bed_idx != 0) {
                ++misfits;
                continue;
            }
            instances[i]->apply_arrange_result(ap.translation.cast<double>() + scaled<double>(origin), ap.rotation);
            instances[i]->get_object()->invalidate_bounding_box();
        }
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return misfits;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Orca's plate menu "Delete all objects on the current plate": its instances go; objects left without one go too.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deletePlateObjects(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const BoundingBoxf bed = bed_box();
    push_undo();
    for (int oi = int(g_model.objects.size()) - 1; oi >= 0; --oi) {
        ModelObject *mo = g_model.objects[oi];
        for (int i = int(mo->instances.size()) - 1; i >= 0; --i)
            if (plate_of(bed, *mo, size_t(i)) == g_current_plate)
                mo->delete_instance(size_t(i));
        if (mo->instances.empty())
            g_model.delete_object(size_t(oi));
        else
            mo->invalidate_bounding_box();
    }
}

// Orca's "Set as Individual Objects" (ObjectList::instances_to_separated_objects): each instance of the object
// becomes an object of its own. Returns how many objects there are now from it.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_instancesToObjects(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    const int count = int(g_model.objects[obj]->instances.size());
    if (count < 2)
        return 1;
    push_undo();
    for (int i = count - 1; i > 0; --i) {
        ModelObject *copy = g_model.add_object(*g_model.objects[obj]);
        for (int k = int(copy->instances.size()) - 1; k >= 0; --k)
            if (k != i)
                copy->delete_instance(size_t(k));
        copy->invalidate_bounding_box();
        g_model.objects[obj]->delete_instance(size_t(i));
    }
    g_model.objects[obj]->invalidate_bounding_box();
    return count;
}

// Orca's "Assemble" (ObjectList::merge(true)): the given objects become one "Assembly" object with all their parts,
// each instance counting as an object of its own as Orca does when all instances are selected. Returns its index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_assemble(JNIEnv *env, jclass, jintArray objs)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<jint> idx(env->GetArrayLength(objs));
    env->GetIntArrayRegion(objs, 0, jsize(idx.size()), idx.data());
    std::sort(idx.begin(), idx.end());
    idx.erase(std::unique(idx.begin(), idx.end()), idx.end());
    if (idx.size() < 2 || idx.front() < 0 || size_t(idx.back()) >= g_model.objects.size()) {
        throw_java(env, "Select at least two objects");
        return -1;
    }
    push_undo();
    ModelObject *assembly = g_model.add_object();
    assembly->name = "Assembly";
    assembly->add_instance();
    for (jint oi : idx) {
        const ModelObject *object = g_model.objects[oi];
        for (const ModelInstance *inst : object->instances) {
            const Transform3d &m = inst->get_transformation().get_matrix();
            for (const ModelVolume *volume : object->volumes) {
                ModelVolume *v = assembly->add_volume(*volume);
                v->set_transformation(m * volume->get_matrix());
                if (object->volumes.size() > 1)
                    v->config.assign_config(volume->config);
                if (!v->config.option("extruder"))
                    if (const ConfigOption *opt = object->config.option("extruder"))
                        v->config.set_key_value("extruder", new ConfigOptionInt(opt->getInt()));
            }
            if (!inst->printable)
                assembly->printable = assembly->instances[0]->printable = false;
        }
        // Object settings: the first object that sets a key wins.
        for (const std::string &key : object->config.keys())
            if (!assembly->config.has(key))
                assembly->config.set_key_value(key, object->config.option(key)->clone());
        if (!object->auto_drop)
            assembly->auto_drop = false;
        for (const auto &range : object->layer_config_ranges)
            assembly->layer_config_ranges.emplace(range);
    }
    assembly->sort_volumes(true);
    assembly->ensure_on_bed();
    assembly->center_around_origin();
    assembly->translate_instances(-assembly->origin_translation);
    assembly->origin_translation = Vec3d::Zero();
    assembly->instances[0]->set_assemble_transformation(assembly->instances[0]->get_transformation());
    for (auto it = idx.rbegin(); it != idx.rend(); ++it)
        g_model.delete_object(size_t(*it));
    return jint(g_model.objects.size() - 1);
}

// Orca's other "Assemble" (ObjectList::merge(false)): an object's parts become one part; part settings are lost.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_mergeParts(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject *mo = g_model.objects[obj];
    // shortcut: not ModelObject::merge(), which drops each part's own transform (moved parts collapse onto each
    // other) and folds modifiers in too; here the model parts merge with their transforms, other volumes stay.
    TriangleMesh mesh;
    std::vector<size_t> parts;
    for (size_t i = 0; i < mo->volumes.size(); ++i)
        if (mo->volumes[i]->is_model_part()) {
            TriangleMesh m = mo->volumes[i]->mesh();
            m.transform(mo->volumes[i]->get_matrix());
            mesh.merge(m);
            parts.push_back(i);
        }
    if (parts.size() < 2)
        return;
    push_undo();
    ModelVolume *merged = mo->add_volume(std::move(mesh));
    merged->name = mo->name;
    for (auto it = parts.rbegin(); it != parts.rend(); ++it)
        mo->delete_volume(*it);
    mo->sort_volumes(true);
    mo->invalidate_bounding_box();
}

// Arranges every object on the bed, as Orca's Arrange (A) with its default settings: auto spacing,
// no rotation. Mirrors init_arrange_params() and ArrangeJob::process() in slic3r/GUI/Jobs/ArrangeJob.cpp.
// Returns how many objects could not be placed on any plate.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrange(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    push_undo();
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        arrangement::ArrangePolygons selected, unselected;
        ModelInstancePtrs instances;
        for (ModelObject *mo : g_model.objects)
            for (ModelInstance *mi : mo->instances) {
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(mi, config);
                ap.itemid = int(selected.size());
                selected.push_back(std::move(ap));
                instances.push_back(mi);
            }
        arrangement::update_arrange_items(selected, unselected, &config, params);
        const Points bed = get_shrink_bedpts(&config, params);
        arrangement::arrange(selected, unselected, bed, params);

        // Orca's Arrange all: bed k of the result is plate k, with plates added as needed.
        int misfits = 0, beds = 1;
        for (const arrangement::ArrangePolygon &ap : selected)
            beds = std::max(beds, ap.bed_idx + 1);
        if (beds > g_plate_count)
            set_plate_count(beds);
        const BoundingBoxf plate_bed = bed_box();
        for (size_t i = 0; i < selected.size(); ++i) {
            arrangement::ArrangePolygon &ap = selected[i];
            if (ap.bed_idx < 0) {
                ++misfits;
                continue; // could not be placed at all: leave it where it was
            }
            // Arrange works in scaled coordinates, relative to its own bed.
            const Vec2d t = ap.translation.cast<double>() + scaled<double>(plate_origin(plate_bed, ap.bed_idx));
            instances[i]->apply_arrange_result(t, ap.rotation);
            instances[i]->get_object()->invalidate_bounding_box();
        }
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return misfits;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Auto-orients one object (obj >= 0), all (-1) or those on the current plate (-2, Orca's "Auto rotate current plate"), as Orca's Orient with its default "minimize support area".
// Mirrors OrientJob::process() and get_orient_mesh() in slic3r/GUI/Jobs/OrientJob.cpp.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_orient(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj >= int(g_model.objects.size()))
        return throw_java(env, "Bad object index");
    push_undo();
    try {
        const DynamicPrintConfig config = current_config();
        orientation::OrientMeshs selected, unselected;
        const BoundingBoxf bed = bed_box();
        for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
            ModelObject *mo = g_model.objects[oi];
            for (size_t ii = 0; ii < mo->instances.size(); ++ii) {
                ModelInstance *mi = mo->instances[ii];
                orientation::OrientMesh om;
                om.name = mo->name;
                om.mesh = mo->mesh();
                om.overhang_angle = mo->config.has("support_threshold_angle") ? mo->config.opt_int("support_threshold_angle")
                                                                              : config.opt_int("support_threshold_angle");
                if (config.has("fan_direction") && config.has("auxiliary_fan")) {
                    const FanDirection dir = config.option<ConfigOptionEnum<FanDirection>>("fan_direction")->value;
                    if (dir == FanDirection::fdUndefine || !config.opt_bool("auxiliary_fan"))
                        om.cooling_direction = {0, 0, 0};
                    else {
                        om.cooling_direction = {dir == FanDirection::fdRight ? 1.f : -1.f, 0, 0};
                        om.has_cooling_fan = true;
                    }
                }
                om.setter = [mi](const orientation::OrientMesh &p) {
                    mi->rotate(p.rotation_matrix);
                    mi->rotate(p.rotation_matrix_vertical);
                    mi->get_object()->invalidate_bounding_box();
                    mi->get_object()->ensure_on_bed();
                };
                const bool chosen = obj == -1 || int(oi) == obj || (obj == -2 && plate_of(bed, *mo, ii) == g_current_plate);
                (chosen ? selected : unselected).push_back(std::move(om));
            }
        }
        // setMinimalSupportAreaPrams() in OrientJob.cpp: Orca's default orient settings (min_area = true).
        orientation::OrientParams params;
        params.TAR_A = 0.015f; params.TAR_B = 0.177f; params.RELATIVE_F = 20; params.CONTOUR_F = 0.5f;
        params.BOTTOM_F = 2.5f; params.BOTTOM_HULL_F = 0.1f; params.TAR_C = 0.1f; params.TAR_D = 1;
        params.TAR_E = 0.0115f; params.FIRST_LAY_H = 0.2f; params.VECTOR_TOL = -0.00083f; params.NEGL_FACE_SIZE = 0.01f;
        params.ASCENT = -0.5f; params.PLAFOND_ADV = 0.0599f; params.CONTOUR_AMOUNT = 0.0182427f; params.OV_H = 2.574f;
        params.height_offset = 2.3728f; params.height_log = 0.041375f; params.height_log_k = 1.9325457f;
        params.LAF_MAX = 0.999f; params.LAF_MIN = 0.97f; params.TAR_LAF = 0.001f; params.TAR_PROJ_AREA = 0.1f;
        params.BOTTOM_MIN = 0.1f; params.BOTTOM_MAX = 2000; params.height_to_bottom_hull_ratio_MIN = 1;
        params.BOTTOM_HULL_MAX = 2000; params.APPERANCE_FACE_SUPP = 3; params.overhang_angle = 60.f;
        params.use_low_angle_face = true; params.min_volume = false; params.parallel = true;
        // orient() calls both unconditionally, as Orca's job always sets them.
        params.progressind = [](unsigned, std::string) {};
        params.stopcondition = [] { return false; };
        orientation::orient(selected, unselected, params);
        for (orientation::OrientMesh &om : selected)
            om.apply();
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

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


// ---- Calibration (Orca's Calibration menu: Plater::calib_* with the parameters of calib_dlg.cpp). Each test starts a
// new project with Orca's model from resources/calib, sets Orca's overrides on the edited presets and the object, and
// stores the Calib_Params the G-code generator reads. g_mutex held throughout.
// shortcut: belt printers (_calib_apply_belt_mode, belt temperature towers) are not handled.

// Plater::new_project + add_model: the model replaces the scene, centred on the current plate. Orca's new project also
// drops the undo history, so a calibration cannot be undone into a model that keeps its calibration G-code.
static ModelObject *calib_load(const std::string &file)
{
    Model loaded = Model::read_from_file(file, nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
    if (loaded.objects.empty())
        throw std::runtime_error("Could not load " + file);
    for (ModelObject *mo : loaded.objects)
        if (mo->instances.empty())
            mo->add_instance();
    g_undo.clear();
    g_redo.clear();
    g_model = std::move(loaded);
    g_calib = Calib_Params();
    g_model.center_instances_around_point(bed_center() + plate_origin(bed_box(), g_current_plate));
    for (ModelObject *mo : g_model.objects)
        mo->ensure_on_bed();
    return g_model.objects.front();
}

// Plater::cut_horizontal on object 0, instance 0: the kept piece replaces the object.
static void cut_horizontal(double z, ModelObjectCutAttributes attributes)
{
    ModelObject *object = g_model.objects.front();
    const Vec3d offset = object->instances.front()->get_offset();
    Cut cut(object, 0, Geometry::translation_transform(z * Vec3d::UnitZ() - offset), attributes);
    const ModelObjectPtrs pieces = cut.perform_with_plane();
    for (const ModelObject *p : pieces)
        g_model.add_object(*p)->ensure_on_bed();
    g_model.delete_object(size_t(0));
}

static double nozzle_at(const DynamicPrintConfig &printer, int extruder, double fallback)
{
    const auto *opt = printer.option<ConfigOptionFloats>("nozzle_diameter");
    if (!opt || opt->values.empty())
        return fallback;
    const double d = opt->values[std::min<size_t>(size_t(std::max(extruder, 0)), opt->values.size() - 1)];
    return d > 0 ? d : fallback;
}

static void raise_max_layer_height(DynamicPrintConfig *printer, double layer_height)
{
    if (auto *max_lh = printer->option<ConfigOptionFloats>("max_layer_height"))
        for (double &v : max_lh->values)
            v = std::max(v, layer_height);
}

static void calib_temp(Calib_Params params)
{
    constexpr double base_nozzle = 0.4, block_height = 10.0;
    constexpr int temp_step = 5;
    calib_load(resources_dir() + "/calib/temperature_tower/temperature_tower.drc");
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    const long start_temp = lround(params.start);
    const double nozzle_diameter = nozzle_at(*printer_config, params.extruder_id, base_nozzle);
    const double nozzle_scale = nozzle_diameter / base_nozzle;
    // The tower has 5 °C blocks from 500 down: cut off the blocks above the start and below the end temperature.
    auto obj_bb = g_model.objects[0]->bounding_box_exact();
    long block_count = lround((500 - params.end) / temp_step + 1);
    if (block_count > 0 && block_count * block_height - EPSILON < obj_bb.size().z())
        cut_horizontal(block_count * block_height - EPSILON, ModelObjectCutAttribute::KeepLower);
    obj_bb = g_model.objects[0]->bounding_box_exact();
    block_count = lround((500 - params.start) / temp_step);
    if (block_count > 0 && block_count * block_height + EPSILON < obj_bb.size().z())
        cut_horizontal(block_count * block_height + EPSILON, ModelObjectCutAttribute::KeepUpper);
    ModelObject *obj = g_model.objects[0];
    if (params.nozzle_based_resize && std::abs(nozzle_scale - 1.0) > EPSILON)
        obj->scale(nozzle_scale, nozzle_scale, nozzle_scale);
    obj->ensure_on_bed();
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    set_config_values<int, ConfigOptionInts>(filament_config, "nozzle_temperature_initial_layer", int(start_temp));
    set_config_values<int, ConfigOptionInts>(filament_config, "nozzle_temperature", int(start_temp));
    if (params.nozzle_based_resize)
        obj->config.set_key_value("layer_height", new ConfigOptionFloat(nozzle_diameter / 2));
    obj->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj->config.set_key_value("brim_width", new ConfigOptionFloat(5.0));
    obj->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    obj->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
    obj->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
    obj->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    if (params.nozzle_based_resize)
        print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(nozzle_diameter / 2));
    g_calib = params;
}

static void calib_max_vol_speed(Calib_Params params)
{
    ModelObject *obj = calib_load(resources_dir() + "/calib/volumetric_speed/SpeedTestStructure.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto &obj_cfg = obj->config;
    const BoundingBoxf bed_ext = get_extents(printer_config->option<ConfigOptionPoints>("printable_area")->values);
    const double scale_obj = (bed_ext.size().x() - 10) / obj->bounding_box_exact().size().x();
    if (scale_obj < 1.0)
        obj->scale(scale_obj, 1, 1);
    const double nozzle_diameter = printer_config->option<ConfigOptionFloats>("nozzle_diameter")->values[0];
    const double line_width = nozzle_diameter * 1.75, layer_height = nozzle_diameter * 0.8;
    raise_max_layer_height(printer_config, layer_height);
    const double max_vol = filament_config->option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0);
    set_config_values<double, ConfigOptionFloats>(filament_config, "filament_max_volumetric_speed", std::max(max_vol, 200.0));
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    obj_cfg.set_key_value("enable_overhang_speed", new ConfigOptionBoolsNullable(1, false));
    obj_cfg.set_key_value("wall_loops", new ConfigOptionInt(1));
    obj_cfg.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj_cfg.set_key_value("top_shell_layers", new ConfigOptionInt(0));
    obj_cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
    obj_cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    obj_cfg.set_key_value("outer_wall_line_width", new ConfigOptionFloatOrPercent(line_width, false));
    obj_cfg.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    obj_cfg.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterAndInner));
    obj_cfg.set_key_value("brim_width", new ConfigOptionFloat(5.0));
    obj_cfg.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    obj_cfg.set_key_value("precise_z_height", new ConfigOptionBool(false));
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("spiral_starting_flow_ratio", new ConfigOptionFloat(1));
    print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    const double height = (params.end - params.start + 1) / params.step;
    if (height < obj->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    // The generator steps the speed in mm/s: convert the volumetric range with the wall's cross-section.
    const double mm3_per_mm = Flow(float(line_width), float(layer_height), float(nozzle_diameter)).mm3_per_mm() *
                              filament_config->option<ConfigOptionFloatsNullable>("filament_flow_ratio")->get_at(0);
    params.end /= mm3_per_mm;
    params.start /= mm3_per_mm;
    params.step /= mm3_per_mm;
    g_calib = params;
}

static void calib_retraction(Calib_Params params)
{
    ModelObject *obj = calib_load(resources_dir() + "/calib/retraction/retraction_tower.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
    const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0));
    const float layer_height = nozzle_diameter <= 0.1f ? 0.05f : nozzle_diameter <= 0.2f ? 0.1f : 0.2f;
    raise_max_layer_height(printer_config, layer_height);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    printer_config->set_key_value("use_firmware_retraction", new ConfigOptionBool(false));
    obj->config.set_key_value("wall_loops", new ConfigOptionInt(2));
    obj->config.set_key_value("top_shell_layers", new ConfigOptionInt(0));
    obj->config.set_key_value("bottom_shell_layers", new ConfigOptionInt(3));
    obj->config.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(layer_height));
    obj->config.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    obj->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spAligned));
    obj->config.set_key_value("wall_sequence", new ConfigOptionEnum<WallSequence>(WallSequence::InnerOuter));
    obj->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
    obj->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
    // Orca cuts EPSILON (1e-4) below a ring edge of the tower (1.4 + n mm); there cut_mesh leaves the left tower's cap
    // broken and that tower slices away. 0.01 mm below the edge caps cleanly and prints the same layers.
    const double height = 1.0 + 0.4 + (params.end - params.start) / params.step - 0.01;
    if (height < obj->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    g_calib = params;
}

static void calib_vfa(Calib_Params params)
{
    calib_load(resources_dir() + "/calib/vfa/vfa.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    const double nozzle_diameter = nozzle_at(*printer_config, params.extruder_id, vfa_base_nozzle_diameter);
    // shortcut: no "Auto-adjust to max volumetric speed" (VFA_Test_Dlg lowers the layer height when the end speed
    // exceeds the filament's limit); the tower uses nozzle/2.
    const double layer_height = params.vfa_layer_height > 0.0 ? params.vfa_layer_height : nozzle_diameter / 2.0;
    const double height = vfa_base_block_height * ((params.end - params.start) / params.step + 1) - EPSILON;
    if (height < g_model.objects[0]->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    ModelObject *obj = g_model.objects[0];
    if (params.nozzle_based_resize) {
        const double xy_scale = nozzle_diameter / vfa_base_nozzle_diameter;
        const double z_scale = (vfa_layers_per_block * layer_height) / vfa_base_block_height;
        if (std::abs(xy_scale - 1.0) > EPSILON || std::abs(z_scale - 1.0) > EPSILON)
            obj->scale(xy_scale, xy_scale, z_scale);
    }
    obj->ensure_on_bed();
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    set_config_values<bool, ConfigOptionBoolsNullable>(print_config, "enable_overhang_speed", false);
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("wall_loops", new ConfigOptionInt(1));
    print_config->set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    print_config->set_key_value("top_shell_layers", new ConfigOptionInt(0));
    print_config->set_key_value("bottom_shell_layers", new ConfigOptionInt(1));
    print_config->set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("detect_thin_wall", new ConfigOptionBool(false));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    if (params.nozzle_based_resize) {
        print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(layer_height));
        obj->config.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    }
    obj->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj->config.set_key_value("brim_width", new ConfigOptionFloat(3.0));
    obj->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    params.vfa_layer_height = params.nozzle_based_resize ? layer_height : 0.0;
    g_calib = params;
}


// CalibUtils' update_speed_parameter / generate_max_speed_parameter_value: speeds capped by the filament's max
// volumetric speed. shortcut: first extruder only (Orca indexes per extruder type and nozzle volume).
static double max_speed_for(const DynamicPrintConfig &filament, float line_width, float layer_height, float nozzle)
{
    return filament.option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0) /
           Flow(line_width, layer_height, nozzle).mm3_per_mm();
}

static void calib_flowrate(bool linear, int pass, InfillPattern pattern)
{
    const std::string dir = resources_dir() + "/calib/filament_flow/";
    calib_load(dir + (linear ? (pass == 1 ? "Orca-LinearFlow.3mf" : "Orca-LinearFlow_fine.3mf")
                             : (pass == 1 ? "flowrate-test-pass1.3mf" : "flowrate-test-pass2.3mf")));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    // adjust_settings_for_flowrate_calib
    const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->values[0]);
    const float xy_scale = nozzle_diameter / 0.6f;
    double first_layer_height = print_config->option<ConfigOptionFloat>("initial_layer_print_height")->value;
    const double layer_height = nozzle_diameter / 2.0;
    first_layer_height = std::max(first_layer_height, layer_height);
    // Orca scales the selection (all test objects) as a group: sizes and their spacing.
    const double zscale = (first_layer_height + 9 * layer_height) / 2;
    const double s = xy_scale > 1.2f ? xy_scale : 1.0;
    BoundingBoxf3 group;
    for (const ModelObject *mo : g_model.objects)
        group.merge(mo->instance_bounding_box(0));
    const Vec3d c = group.center();
    for (ModelObject *mo : g_model.objects) {
        ModelInstance *inst = mo->instances.front();
        inst->set_scaling_factor(inst->get_scaling_factor().cwiseProduct(Vec3d(s, s, zscale)));
        const Vec3d o = inst->get_offset();
        inst->set_offset(Vec3d(c.x() + (o.x() - c.x()) * s, c.y() + (o.y() - c.y()) * s, o.z()));
    }
    const double cur_flowrate = filament_config->option<ConfigOptionFloats>("filament_flow_ratio")->get_at(0);
    const float infill_line_width = nozzle_diameter * 1.2f;
    const double cap = max_speed_for(*filament_config, infill_line_width, float(layer_height), nozzle_diameter) /
                       (linear ? (cur_flowrate + (pass == 2 ? 0.035 : 0.05)) / cur_flowrate : (pass == 1 ? 1.2 : 1));
    auto capped = [&](const char *key) {
        auto values = print_config->option<ConfigOptionFloatsNullable>(key)->values;
        for (double &v : values)
            v = std::floor(std::min(v, cap));
        return new ConfigOptionFloatsNullable(values);
    };
    for (ModelObject *obj : g_model.objects) {
        obj->ensure_on_bed();
        auto &cfg = obj->config;
        cfg.set_key_value("wall_loops", new ConfigOptionInt(1));
        cfg.set_key_value("only_one_wall_top", new ConfigOptionBool(true));
        cfg.set_key_value("thick_internal_bridges", new ConfigOptionBool(false));
        cfg.set_key_value("enable_extra_bridge_layer", new ConfigOptionEnum<EnableExtraBridgeLayer>(eblDisabled));
        cfg.set_key_value("internal_bridge_density", new ConfigOptionPercent(100));
        cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(35));
        cfg.set_key_value("min_width_top_surface", new ConfigOptionFloatOrPercent(100, true));
        cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(2));
        cfg.set_key_value("top_shell_layers", new ConfigOptionInt(5));
        cfg.set_key_value("top_shell_thickness", new ConfigOptionFloat(0));
        cfg.set_key_value("bottom_shell_thickness", new ConfigOptionFloat(0));
        cfg.set_key_value("detect_thin_wall", new ConfigOptionBool(true));
        cfg.set_key_value("filter_out_gap_fill", new ConfigOptionFloat(0));
        cfg.set_key_value("sparse_infill_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
        cfg.set_key_value("top_surface_line_width", new ConfigOptionFloatOrPercent(infill_line_width, false));
        cfg.set_key_value("internal_solid_infill_line_width", new ConfigOptionFloatOrPercent(infill_line_width, false));
        cfg.set_key_value("top_surface_pattern", new ConfigOptionEnum<InfillPattern>(pattern));
        const auto *top_solid_flow = dynamic_cast<const ConfigOptionFloatsNullable *>(cfg.option("top_solid_infill_flow_ratio"));
        cfg.set_key_value("top_solid_infill_flow_ratio", new ConfigOptionFloatsNullable(top_solid_flow ? top_solid_flow->size() : 1, 1.0f));
        cfg.set_key_value("infill_direction", new ConfigOptionFloat(45));
        cfg.set_key_value("solid_infill_direction", new ConfigOptionFloat(135));
        cfg.set_key_value("center_of_surface_pattern", new ConfigOptionEnum<CenterOfSurfacePattern>(CenterOfSurfacePattern::Each_Surface));
        cfg.set_key_value("separated_infills", new ConfigOptionBool(false));
        cfg.set_key_value("align_infill_direction_to_model", new ConfigOptionBool(true));
        cfg.set_key_value("ironing_type", new ConfigOptionEnum<IroningType>(IroningType::NoIroning));
        cfg.set_key_value("internal_solid_infill_speed", capped("internal_solid_infill_speed"));
        cfg.set_key_value("top_surface_speed", capped("top_surface_speed"));
        cfg.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
        cfg.set_key_value("gap_fill_target", new ConfigOptionEnum<GapFillTarget>(GapFillTarget::gftNowhere));
        cfg.set_key_value("calib_flowrate_topinfill_special_order", new ConfigOptionBool(true));
        cfg.set_key_value("top_surface_fill_order", new ConfigOptionEnum<SurfaceFillOrder>(SurfaceFillOrder::Default));
        // The flow offset is in the name: flowrate_<n>, with 'm' for minus.
        std::string n = obj->name.size() > 9 ? obj->name.substr(9) : std::string();
        if (!n.empty() && n[0] == 'm')
            n[0] = '-';
        float modifier = 1.0f;
        try { modifier = std::stof(n); } catch (...) {}
        cfg.set_key_value("print_flow_ratio", new ConfigOptionFloat(linear ? (cur_flowrate + modifier) / cur_flowrate : 1.0f + modifier / 100.f));
    }
    print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
    print_config->set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    print_config->set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(first_layer_height));
    print_config->set_key_value("reduce_crossing_wall", new ConfigOptionBool(true));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
}

// Plater::calib_pa for the line and tower methods.
static void calib_pa(const Calib_Params &params)
{
    const bool tower = params.mode == CalibMode::Calib_PA_Tower;
    calib_load(resources_dir() + (tower ? "/calib/pressure_advance/tower_with_seam.drc"
                                        : "/calib/pressure_advance/pressure_advance_test.drc"));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    print_config->set_key_value("overhang_reverse", new ConfigOptionBool(false));
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    if (tower) { // _calib_pa_tower
        const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0));
        print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
        filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{1.0f});
        auto &obj_cfg = g_model.objects[0]->config;
        obj_cfg.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
        // update_speed_parameter: walls at the filament's volumetric limit.
        const float layer_height = float(print_config->option<ConfigOptionFloat>("layer_height")->value);
        float line_width = float(print_config->get_abs_value("line_width", nozzle_diameter));
        if (line_width <= 0.f)
            line_width = Flow::auto_extrusion_width(frPerimeter, nozzle_diameter);
        const double max_speed = max_speed_for(*filament_config, line_width, layer_height, nozzle_diameter);
        for (const char *key : {"outer_wall_speed", "inner_wall_speed"})
            if (auto *opt = print_config->option<ConfigOptionFloatsNullable>(key); opt && !opt->values.empty())
                opt->values[0] = max_speed;
        obj_cfg.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spRear));
        obj_cfg.set_key_value("wall_loops", new ConfigOptionInt(2));
        obj_cfg.set_key_value("top_shell_layers", new ConfigOptionInt(0));
        obj_cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
        obj_cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
        obj_cfg.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btEar));
        obj_cfg.set_key_value("brim_object_gap", new ConfigOptionFloat(.0f));
        obj_cfg.set_key_value("brim_ears_max_angle", new ConfigOptionFloat(135.f));
        obj_cfg.set_key_value("brim_width", new ConfigOptionFloat(6.f));
        obj_cfg.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
        print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
        const double new_height = std::ceil((params.end - params.start) / params.step) + 1;
        if (new_height < g_model.objects[0]->bounding_box_exact().size().z())
            cut_horizontal(new_height, ModelObjectCutAttribute::KeepLower);
    }
    g_calib = params;
}

// Plater.cpp's has_junction_deviation: Marlin 2 with a junction deviation set.
static bool has_junction_deviation(const DynamicPrintConfig *printer_config)
{
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const auto *jd = printer_config->option<ConfigOptionFloats>("machine_max_junction_deviation");
    return flavor && flavor->value == GCodeFlavor::gcfMarlinFirmware && jd && !jd->values.empty() && jd->values.front() > 0.0;
}

// Plater::_calib_pa_pattern: one "handle" cube per (speed, acceleration) pair, arranged on the plate; the pattern itself is
// custom G-code generated at each slice (pa_pattern_gcode). shortcut: tests that do not fit stay on plate 1 (Orca adds plates).
static void calib_pa_pattern(const Calib_Params &params)
{
    std::vector<double> speeds{params.speeds}, accels{params.accelerations};
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    DynamicPrintConfig &print_config = g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    const double nozzle_diameter = printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0);
    set_config_values<bool, ConfigOptionBoolsNullable>(filament_config, "filament_retract_when_changing_layer", false);
    set_config_values<bool, ConfigOptionBoolsNullable>(filament_config, "filament_wipe", false);
    set_config_values<bool, ConfigOptionBools>(printer_config, "wipe", false);
    set_config_values<bool, ConfigOptionBools>(printer_config, "retract_when_changing_layer", false);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool(false));

    double accel = print_config.get_abs_value_at("outer_wall_acceleration", params.extruder_id);
    if (accel == 0)
        accel = print_config.get_abs_value_at("inner_wall_acceleration", params.extruder_id);
    if (accel == 0)
        accel = print_config.get_abs_value_at("default_acceleration", params.extruder_id);
    if (accels.empty())
        accels.assign({accel});
    else
        accel = *std::max_element(accels.begin(), accels.end()); // the largest sizes the pattern
    set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_acceleration", accel);
    print_config.set_key_value("print_sequence", new ConfigOptionEnum(PrintSequence::ByLayer));

    if (!has_junction_deviation(printer_config) && print_config.get_abs_value_at("default_jerk", params.extruder_id) > 0) {
        double jerk = print_config.get_abs_value_at("outer_wall_jerk", params.extruder_id);
        if (jerk == 0)
            jerk = print_config.get_abs_value_at("inner_wall_jerk", params.extruder_id);
        if (jerk == 0)
            jerk = print_config.get_abs_value_at("default_jerk", params.extruder_id);
        for (const char *key : {"default_jerk", "outer_wall_jerk", "inner_wall_jerk", "top_surface_jerk", "infill_jerk", "travel_jerk"})
            set_config_values<double, ConfigOptionFloatsNullable>(&print_config, key, jerk);
    }
    if (has_junction_deviation(printer_config))
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "default_junction_deviation", 0);

    const SuggestedConfigCalibPAPattern suggested;
    for (const auto &opt : suggested.floats_pairs)
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, opt.first, opt.second[0]);
    for (const auto &opt : suggested.nozzle_ratio_pairs)
        print_config.set_key_value(opt.first, new ConfigOptionFloatOrPercent(nozzle_diameter * opt.second / 100, false));
    for (const auto &opt : suggested.int_pairs)
        print_config.set_key_value(opt.first, new ConfigOptionInt(opt.second));
    print_config.set_key_value(suggested.brim_pair.first, new ConfigOptionEnum<BrimType>(suggested.brim_pair.second));
    print_config.set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));

    if (speeds.empty()) {
        const double speed = CalibPressureAdvance::find_optimal_PA_speed(g_bundle->full_config(), print_config.get_abs_value("line_width", nozzle_diameter),
                                                                         print_config.get_abs_value("layer_height"), 0, 0);
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_speed", speed);
        speeds.assign({speed});
    } else if (speeds.size() == 1)
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_speed", speeds.front());

    // new_project + load_generic_subobject("Cube"): a fresh plate with one cube, its mesh centred on its origin.
    Model model;
    ModelObject *cube = model.add_object();
    cube->name = "Cube";
    cube->add_volume(TriangleMesh(its_make_cube(10, 10, 10)));
    cube->center_around_origin(false);
    cube->add_instance();
    g_undo.clear();
    g_redo.clear();
    g_model = std::move(model);
    cube = g_model.objects.front();

    const DynamicPrintConfig full_config = g_bundle->full_config();
    const Vec2d o = plate_origin(bed_box(), g_current_plate);
    const Vec3d origin(o.x(), o.y(), 0.);
    // The pattern keeps a reference to its Calib_Params (Orca's lives in the dialog): it must be g_calib, which outlives it.
    g_calib = params;
    CalibPressureAdvancePattern pa_pattern(g_calib, full_config, g_bundle->is_bbl_vendor(), *cube, origin);

    // Arranged at pattern size (plus spacing), then shrunk back to the handle.
    BoundingBoxf3 bb = cube->raw_bounding_box();
    cube->scale((pa_pattern.print_size_x() + 4) / bb.size().x(), (pa_pattern.print_size_y() + 4) / bb.size().y(), pa_pattern.max_layer_z() / bb.size().z());
    arrangement::ArrangePolygons items;
    {
        arrangement::ArrangeParams ap;
        const Points bedpts = arrangement::get_shrink_bedpts(&full_config, ap);
        for (size_t i = 0; i < speeds.size() * accels.size(); ++i) {
            arrangement::ArrangePolygon p;
            cube->instances[0]->get_arrange_polygon(&p);
            p.bed_idx = 0;
            items.emplace_back(p);
        }
        arrangement::arrange(items, bedpts, ap);
    }
    bb = cube->raw_bounding_box();
    cube->scale(pa_pattern.handle_xy_size() / bb.size().x(), pa_pattern.handle_xy_size() / bb.size().y(), pa_pattern.max_layer_z() / bb.size().z());

    for (size_t i = 0; i < items.size(); ++i) {
        const double tspd = speeds[i % speeds.size()], tacc = accels[i / speeds.size()];
        ModelObject *obj = i == 0 ? cube : g_model.add_object(*cube);
        obj->name = "pa_pattern_" + std::to_string(int(tspd)) + "_" + std::to_string(int(tacc));
        if (speeds.size() > 1)
            obj->config.set_key_value("outer_wall_speed", new ConfigOptionFloatsNullable(1, tspd));
        if (accels.size() > 1)
            obj->config.set_key_value("outer_wall_acceleration", new ConfigOptionFloatsNullable(1, tacc));
        const Vec3d offset(unscale<double>(items[i].translation(X)), unscale<double>(items[i].translation(Y)), 0);
        obj->instances[0]->set_offset(origin + offset + pa_pattern.handle_pos_offset());
        obj->ensure_on_bed();
    }
    g_model.calib_pa_pattern = std::make_unique<CalibPressureAdvancePattern>(pa_pattern);
}

// Plater::_calib_pa_pattern_gen_gcode, before each slice: the pattern of every handle on the current plate, merged layer
// by layer into the plate's custom G-code.
static void pa_pattern_gcode(const DynamicPrintConfig &config)
{
    if (!g_model.calib_pa_pattern || g_calib.mode != CalibMode::Calib_PA_Pattern)
        return;
    const BoundingBoxf bed = bed_box();
    const Vec2d o = plate_origin(bed, g_current_plate);
    std::vector<CustomGCode::Info> mgc;
    for (const ModelObject *obj : g_model.objects)
        if (plate_of(bed, *obj) == g_current_plate)
            mgc.emplace_back(g_model.calib_pa_pattern->generate_custom_gcodes(config, g_bundle->is_bbl_vendor(), *obj, Vec3d(o.x(), o.y(), 0.)));
    g_model.curr_plate_index = g_current_plate;
    if (mgc.empty())
        return;
    CustomGCode::Info &pcgc = g_model.plates_custom_gcodes[g_current_plate];
    pcgc = std::move(mgc[0]);
    for (size_t i = 0; i < pcgc.gcodes.size(); ++i)
        for (size_t k = 1; k < mgc.size(); ++k)
            pcgc.gcodes[i].extra += mgc[k].gcodes[i].extra;
}

// Plater.cpp's zero_pressure_advance_where_disabled: PA 0 where it is off, so a stored value cannot skew the test.
static void zero_pressure_advance_where_disabled(DynamicPrintConfig *filament_config)
{
    auto enable_pa = filament_config->option<ConfigOptionBools>("enable_pressure_advance");
    auto pa = filament_config->option<ConfigOptionFloats>("pressure_advance");
    auto adaptive_pa = filament_config->option<ConfigOptionBools>("adaptive_pressure_advance");
    if (!enable_pa || !pa || !adaptive_pa || pa->empty() || adaptive_pa->empty())
        return;
    if (pa->size() < enable_pa->size())
        pa->resize(enable_pa->size());
    if (adaptive_pa->size() < enable_pa->size())
        adaptive_pa->resize(enable_pa->size());
    for (size_t v = 0; v < enable_pa->size(); ++v)
        if (!enable_pa->get_at(v)) {
            enable_pa->values[v] = true;
            pa->values[v] = 0.0;
            adaptive_pa->values[v] = false;
        }
}

// Plater::calib_input_shaping_freq / calib_input_shaping_damp / Calib_Cornering: one of the ringing towers (or SCV-V2), a
// fast single-wall spiral at the machine's limits; the G-code steps the shaper or the jerk / junction deviation per layer.
static void calib_motion(const Calib_Params &params)
{
    const bool cornering = params.mode == CalibMode::Calib_Cornering;
    calib_load(resources_dir() + (params.test_model == 0 ? "/calib/input_shaping/ringing_tower.drc"
                                  : params.test_model == 1 ? "/calib/input_shaping/fast_tower_test.drc"
                                                           : "/calib/cornering/SCV-V2.drc"));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    if (has_junction_deviation(printer_config)) {
        const double jd = cornering ? params.end : std::max(printer_config->option<ConfigOptionFloats>("machine_max_junction_deviation")->values.front(), 0.25);
        printer_config->set_key_value("machine_max_junction_deviation", new ConfigOptionFloats{jd});
        set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_junction_deviation", 0);
    } else {
        const double jerk = flavor && flavor->value == GCodeFlavor::gcfKlipper ? 5.0 : 10.0;
        for (const char *k : {"machine_max_jerk_x", "machine_max_jerk_y"})
            printer_config->set_key_value(k, new ConfigOptionFloats{cornering ? params.end : std::max(printer_config->option<ConfigOptionFloats>(k)->values.front(), jerk)});
        set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_jerk", 0);
    }
    zero_pressure_advance_where_disabled(filament_config);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    printer_config->set_key_value("input_shaping_emit", new ConfigOptionBool{cornering});
    if (cornering) {
        printer_config->set_key_value("input_shaping_type", new ConfigOptionEnum<InputShaperType>(InputShaperType::Disable));
        const double mvs = filament_config->option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0);
        filament_config->set_key_value("filament_max_volumetric_speed", new ConfigOptionFloats{std::max(mvs, 200.0)});
    }
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    filament_config->set_key_value("slow_down_min_speed", new ConfigOptionFloats{0.0});
    filament_config->set_key_value("slow_down_for_layer_cooling", new ConfigOptionBools{false});
    if (params.mode == CalibMode::Calib_Input_shaping_freq)
        print_config->set_key_value("layer_height", new ConfigOptionFloat(0.2));
    set_config_values<bool, ConfigOptionBools>(print_config, "enable_overhang_speed", false);
    if (!cornering) {
        // A 100% factor sends Klipper MINIMUM_CRUISE_RATIO=0 with every acceleration change, for the whole test.
        print_config->set_key_value("accel_to_decel_enable", new ConfigOptionBool(true));
        print_config->set_key_value("accel_to_decel_factor", new ConfigOptionPercent(100));
    }
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("wall_loops", new ConfigOptionInt(1));
    print_config->set_key_value("top_shell_layers", new ConfigOptionInt(0));
    print_config->set_key_value("bottom_shell_layers", new ConfigOptionInt(1));
    print_config->set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("detect_thin_wall", new ConfigOptionBool(false));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("spiral_mode_smooth", new ConfigOptionBool(false));
    print_config->set_key_value("bottom_surface_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
    const double max_speed = std::min(printer_config->option<ConfigOptionFloats>("machine_max_speed_x")->get_at(0),
                                      printer_config->option<ConfigOptionFloats>("machine_max_speed_y")->get_at(0));
    const double max_accel = printer_config->option<ConfigOptionFloats>("machine_max_acceleration_extruding")->get_at(0);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "outer_wall_speed", max_speed);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_acceleration", max_accel);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "outer_wall_acceleration", max_accel);
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    ModelConfig &obj = g_model.objects[0]->config;
    obj.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj.set_key_value("brim_width", new ConfigOptionFloat(3.0));
    obj.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    g_calib = params;
}

// What Orca's motion test dialogs adapt to: "jd" or "jerk" (cornering units), "rrf" when one frequency range serves both
// axes, then the shaper types the firmware takes (Tab.cpp's input_shaper_types_for_flavor, without Disable).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_motionCalibInfo(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out{"jerk", ""};
    if (!g_bundle)
        return to_java(env, out);
    const DynamicPrintConfig *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const GCodeFlavor f = flavor ? flavor->value : gcfMarlinLegacy;
    if (has_junction_deviation(printer_config))
        out[0] = "jd";
    if (f == gcfRepRapFirmware)
        out[1] = "rrf";
    using T = InputShaperType;
    const std::vector<T> types = f == gcfKlipper ? std::vector<T>{T::Default, T::ZV, T::MZV, T::ZVD, T::EI, T::TwoHumpEI, T::ThreeHumpEI}
        : f == gcfRepRapFirmware ? std::vector<T>{T::Default, T::MZV, T::ZVD, T::ZVDD, T::ZVDDD, T::EI2, T::EI3, T::DAA}
        : f == gcfMarlinFirmware ? std::vector<T>{T::ZV} : std::vector<T>{T::Default};
    const ConfigOptionDef *def = print_config_def.get("input_shaping_type");
    for (T t : types)
        out.push_back(def->enum_values[size_t(t)]);
    return to_java(env, out);
}

/*
 * Orca's Input shaping Frequency (mode 10), Damping (11) and Cornering (12) tests, checked as their dialogs do: model 0
 * Ringing Tower, 1 Fast Tower, 2 SCV-V2 (cornering); start/end the damping or cornering range (frequency: start is the
 * damping); fx0/fx1 and fy0/fy1 the frequency ranges (damping test: fx0, fy0). Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrateMotion(JNIEnv *env, jclass, jint mode, jint model, jdouble start, jdouble end,
                                                                 jdouble fx0, jdouble fx1, jdouble fy0, jdouble fy1, jstring shaper)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    Calib_Params params;
    params.mode = CalibMode(mode);
    params.test_model = model;
    params.start = start;
    params.end = end;
    params.freqStartX = fx0;
    params.freqEndX = fx1;
    params.freqStartY = fy0;
    params.freqEndY = fy1;
    params.shaper_type = shaper ? to_string(env, shaper) : std::string();
    const DynamicPrintConfig *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const bool rrf = flavor && flavor->value == gcfRepRapFirmware;
    try {
        for (double v : {start, end, fx0, fx1, fy0, fy1})
            if (!std::isfinite(v))
                throw std::runtime_error("Please input valid values");
        switch (params.mode) {
        case CalibMode::Calib_Input_shaping_freq:
            if (rrf) {
                params.freqStartY = fx0;
                params.freqEndY = fx1;
            }
            if (fx0 < 0 || fx1 > 500 || params.freqStartY < 0 || params.freqEndY > 500 || fx0 >= fx1 || params.freqStartY >= params.freqEndY)
                throw std::runtime_error("Please input valid values:\n(0 < FreqStart < FreqEnd < 500)");
            if (start < 0 || start >= 1)
                throw std::runtime_error("Please input a valid damping factor (0 < Damping/zeta factor <= 1)");
            params.test_model = model == 0 ? 0 : 1;
            break;
        case CalibMode::Calib_Input_shaping_damp:
            if (rrf)
                params.freqStartY = fx0;
            if (fx0 < 0 || fx0 > 500 || params.freqStartY < 0 || params.freqStartY > 500)
                throw std::runtime_error("Please input valid values:\n(0 < Freq < 500)");
            if (start < 0 || end > 1 || start >= end)
                throw std::runtime_error("Please input a valid damping factor (0 <= DampingStart < DampingEnd <= 1)");
            params.test_model = model == 0 ? 0 : 1;
            break;
        case CalibMode::Calib_Cornering: {
            const double max_end = has_junction_deviation(printer_config) ? 0.3 : 100.0;
            if (start < 0 || end > max_end || start >= end) {
                char buf[96];
                snprintf(buf, sizeof buf, "Please input valid values:\n(0 <= Cornering <= %.3f)", max_end);
                throw std::runtime_error(buf);
            }
            break;
        }
        default: throw std::runtime_error("Not a motion test");
        }
        calib_motion(params);
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

/*
 * Orca's flow rate test (FlowRateCalibrationDialog): type 0 Pass 1, 1 Pass 2, 2 YOLO, 3 YOLO perfectionist; pattern 0
 * Archimedean chords, 1 monotonic. Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrateFlow(JNIEnv *env, jclass, jint type, jint pattern)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    try {
        calib_flowrate(type >= 2, type % 2 + 1, pattern == 1 ? ipMonotonic : ipArchimedeanChords);
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

/*
 * Starts one of Orca's calibration tests: mode is CalibMode (Calib_Temp_Tower, Calib_Vol_speed_Tower, Calib_VFA_Tower,
 * Calib_Retraction_tower), with the dialog's start, end, step and "Auto-scale for nozzle". Throws with Orca's message on
 * values its dialog rejects. Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrate(JNIEnv *env, jclass, jint mode, jdouble start, jdouble end,
                                                           jdouble step, jboolean resize, jdoubleArray jaccels, jdoubleArray jspeeds)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    Calib_Params params;
    params.mode = CalibMode(mode);
    params.start = start;
    params.end = end;
    params.step = step;
    params.nozzle_based_resize = resize;
    for (auto [arr, out] : {std::pair{jaccels, &params.accelerations}, std::pair{jspeeds, &params.speeds}})
        if (arr != nullptr) {
            out->resize(env->GetArrayLength(arr));
            env->GetDoubleArrayRegion(arr, 0, jsize(out->size()), out->data());
        }
    try {
        // The dialogs' ToDouble/ToULong fail on blank or non-numeric text.
        if (!std::isfinite(start) || !std::isfinite(end) || (mode != int(CalibMode::Calib_Temp_Tower) && !std::isfinite(step)))
            throw std::runtime_error("Please input valid values");
        switch (params.mode) {
        case CalibMode::Calib_Temp_Tower:
            // Temp_Calibration_Dlg::on_start
            if (start > 500 || end < 155 || end > start - 5)
                throw std::runtime_error("Please input valid values:\nStart temp: <= 500\nEnd temp: >= 155\nStart temp >= End temp + 5");
            params.start = double(lround(start));
            params.end = double(lround(end));
            calib_temp(params);
            break;
        case CalibMode::Calib_Vol_speed_Tower:
            if (start <= 0 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 0\nstep >= 0\nend > start + step");
            calib_max_vol_speed(params);
            break;
        case CalibMode::Calib_VFA_Tower:
            if (start <= 10 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 10\nstep >= 0\nend > start + step");
            calib_vfa(params);
            break;
        case CalibMode::Calib_Retraction_tower:
            if (start < 0 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 0\nstep >= 0\nend > start + step");
            calib_retraction(params);
            break;
        case CalibMode::Calib_PA_Line:
        case CalibMode::Calib_PA_Pattern:
        case CalibMode::Calib_PA_Tower:
            // PA_Calibration_Dlg::on_start; "Print numbers" rides on resize.
            if (start < 0 || step < 10 * EPSILON || end < start + step)
                throw std::runtime_error("Please input valid values:\nStart PA: >= 0.0\nEnd PA: > Start PA\nPA step: >= 0.001");
            params.print_numbers = resize || params.mode == CalibMode::Calib_PA_Pattern; // always on for the pattern
            if (!params.accelerations.empty() && !params.speeds.empty() &&
                *std::min_element(params.accelerations.begin(), params.accelerations.end()) <=
                    *std::max_element(params.speeds.begin(), params.speeds.end()))
                throw std::runtime_error("Acceleration values must be greater than speed values.\nPlease verify the inputs.");
            if (params.mode == CalibMode::Calib_PA_Pattern) {
                // Orca's _calib_pa: these first, then the method's own setup.
                auto *print_config = &g_bundle->prints.get_edited_preset().config;
                print_config->set_key_value("overhang_reverse", new ConfigOptionBool(false));
                print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
                print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
                calib_pa_pattern(params);
            } else
                calib_pa(params);
            break;
        default: throw std::runtime_error("This calibration is not available yet");
        }
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

} // extern "C"
