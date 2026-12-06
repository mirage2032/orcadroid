// JNI bridge: app.orcadroid.Native <-> libslic3r.
// One model + print held natively; Kotlin calls these from a single background thread.
#include "config_toggles.hpp"
#include "preview.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"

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
#include <string>

using namespace Slic3r;

extern Slic3r::PresetBundle *g_toggle_bundle; // config_toggles.cpp

namespace {
std::mutex g_mutex;
Model g_model;
// Slicing progress, written by Orca's status callback (any thread), polled by the UI.
std::mutex g_progress_mutex;
int g_progress = 0;
std::string g_progress_text;
// The Print being processed, for cancelSlice(); guarded by g_progress_mutex.
Print *g_active_print = nullptr;

// Profiles of the chosen vendor plus OrcaFilamentLibrary; null until loadVendor().
std::unique_ptr<PresetBundle> g_bundle;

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

extern "C" {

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

// Loads one vendor's profiles (with the shared filament library) in place of the previous vendor.
// Returns its printer names.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_loadVendor(JNIEnv *env, jclass, jstring vendor)
{
    try {
        const boost::filesystem::path dir = boost::filesystem::path(resources_dir()) / PRESET_PROFILES_DIR;
        auto bundle = std::make_unique<PresetBundle>();
        std::string errors = bundle->load_vendors({{PresetBundle::ORCA_FILAMENT_LIBRARY, dir}, {to_string(env, vendor), dir}},
                                                  ForwardCompatibilitySubstitutionRule::EnableSilent, false).second;
        if (bundle->printers.size() <= bundle->printers.num_default_presets())
            throw std::runtime_error("No printers loaded: " + errors);
        // The user's own presets (Orca's folder when not logged in). Ones based on another vendor's profiles fail to
        // resolve their parent here and are skipped; they appear when that vendor is loaded.
        try {
            bundle->load_user_presets(DEFAULT_USER_FOLDER_NAME, ForwardCompatibilitySubstitutionRule::EnableSilent);
        } catch (const std::exception &e) {
            BOOST_LOG_TRIVIAL(warning) << "User presets: " << e.what();
        }
        std::vector<std::string> names;
        for (const Preset &p : bundle->printers)
            if (p.is_system)
                names.push_back(p.name);
        std::lock_guard<std::mutex> lock(g_mutex);
        g_bundle = std::move(bundle);
        return to_java(env, names);
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

// Selects a preset; type 0 = printer, 1 = filament, 2 = process. A printer change re-picks compatible
// filament and process presets. Returns false if the name is unknown.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_selectPreset(JNIEnv *env, jclass, jint type, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    const std::string n = to_string(env, name);
    const Preset *found = c == nullptr ? nullptr : c->find_preset(n, false);
    if (found == nullptr || found->is_default) // Orca's bare built-in defaults are not printer profiles
        return JNI_FALSE;
    c->select_preset_by_name(n, true);
    if (type == 1)
        g_bundle->filament_presets = {n};
    g_bundle->update_compatible(PresetSelectCompatibleType::Always);
    if (type == 0) {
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
    if (type != 1)
        g_bundle->filament_presets = {g_bundle->filaments.get_selected_preset_name()};
    return JNI_TRUE;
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
        out.push_back(p.name + "\t" + (a.empty() ? "Other" : a) + "\t" + (b.empty() ? "Other" : b));
    }
    return to_java(env, out);
}

// Bed of the current config: printable_area bounding box min x, min y, max x, max y, then printable_height.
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

// Loads STL/OBJ/3MF, centered on the bed. Returns the object count.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_loadModel(JNIEnv *env, jclass, jstring path)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        g_model = Model::read_from_file(to_string(env, path), nullptr, nullptr,
                                        LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
        g_model.center_instances_around_point(bed_center());
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Slices the loaded model with the selected presets and writes G-code to outPath.
// Returns "layers=<n> seconds=<estimated print time>".
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_slice(JNIEnv *env, jclass, jstring outPath)
{
    try {
        Print print;
        DynamicPrintConfig config;
        {
            // Print::apply copies the model, so edits can continue while process() runs.
            std::lock_guard<std::mutex> lock(g_mutex);
            config = current_config();
            if (g_model.objects.empty())
                throw std::runtime_error("No model loaded");
            print.apply(g_model, config);
        }
        std::string err = print.validate().string;
        if (!err.empty())
            throw std::runtime_error(err);
        print.set_status_callback([](const PrintBase::SlicingStatus &st) {
            if (st.percent < 0)
                return; // warning-only updates
            std::lock_guard<std::mutex> l(g_progress_mutex);
            g_progress = st.percent;
            g_progress_text = st.text;
        });
        struct Active { // registers the print for cancelSlice() while it runs
            explicit Active(Print *p) { std::lock_guard<std::mutex> l(g_progress_mutex); g_active_print = p; g_progress = 0; g_progress_text.clear(); }
            ~Active() { std::lock_guard<std::mutex> l(g_progress_mutex); g_active_print = nullptr; }
        } active(&print);
        print.process();
        auto result = std::make_shared<GCodeProcessorResult>(); // kept by the preview
        print.export_gcode(to_string(env, outPath), result.get(), nullptr);
        const auto &mode = result->print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)];
        std::string summary = "layers=" + std::to_string(print.objects().front()->layer_count()) +
                              " seconds=" + std::to_string(int(mode.time));
        const auto *colors = config.option<ConfigOptionStrings>("filament_colour");
        preview_set_result(result, colors != nullptr ? colors->values : std::vector<std::string>{});
        return env->NewStringUTF(summary.c_str());
    } catch (const CanceledException &) {
        throw_java(env, "Canceled");
        return nullptr;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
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
    const indexed_triangle_set its = g_model.objects[obj]->raw_mesh().its;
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

// Instance 0 state, 29 floats: [0..15] model matrix (column-major, for GL), [16..21] world bbox min/max,
// [22..24] offset, [25..27] rotation (radians, XYZ Euler), [28] uniform scale.
static jfloatArray instance_state(JNIEnv *env, ModelObject &mo)
{
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d &m = mi.get_matrix();
    const BoundingBoxf3 bb = mo.instance_bounding_box(0);
    const Vec3d off = mi.get_offset(), rot = mi.get_rotation();
    float out[29];
    for (int i = 0; i < 16; ++i)
        out[i] = float(m.data()[i]); // Eigen is column-major, like GL
    for (int i = 0; i < 3; ++i) {
        out[16 + i] = float(bb.min[i]);
        out[19 + i] = float(bb.max[i]);
        out[22 + i] = float(off[i]);
        out[25 + i] = float(rot[i]);
    }
    out[28] = float(mi.get_scaling_factor().x());
    jfloatArray arr = env->NewFloatArray(29);
    env->SetFloatArrayRegion(arr, 0, 29, out);
    return arr;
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

// Sets position, rotation (radians) and uniform scale of instance 0, then drops it onto the bed.
// allowSink keeps an object that is partly below the bed there (Orca's sinking); otherwise it rests on the bed.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_setInstance(JNIEnv *env, jclass, jint obj, jfloat x, jfloat y, jfloat z,
                                                                    jfloat rx, jfloat ry, jfloat rz, jfloat scale,
                                                                    jboolean allowSink)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || !(scale > 0.f)) {
        throw_java(env, "Bad object index or scale");
        return nullptr;
    }
    ModelObject &mo = *g_model.objects[obj];
    ModelInstance &mi = *mo.instances.front();
    mi.set_rotation(Vec3d(rx, ry, rz));
    mi.set_scaling_factor(Vec3d(scale, scale, scale));
    mi.set_offset(Vec3d(x, y, z));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed(allowSink);
    return instance_state(env, mo);
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    g_model.delete_object(size_t(obj));
}

// Copies an object, placed 10 mm further along X and Y. Returns the new object's index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_duplicateObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return -1;
    }
    ModelObject *copy = g_model.add_object(*g_model.objects[obj]);
    ModelInstance &mi = *copy->instances.front();
    mi.set_offset(mi.get_offset() + Vec3d(10., 10., 0.));
    copy->invalidate_bounding_box();
    return jint(g_model.objects.size() - 1);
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
        g_bundle->save_changes_for_preset(n, t, {});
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
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_isUserPreset(JNIEnv *, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    PresetCollection *c = collection(type);
    return c != nullptr && c->get_selected_preset().is_user();
}

// Orca's greyed-out / hidden rules for the edited process preset: one "key\x1efield on\x1eline shown\x1ereason" per key
// the rules switched off (later calls win, as in Orca). Like Orca, the rules may also fix a few dependent values.
// shortcut: process only; filament/printer rules live in Tab.cpp toggle_options, port them next.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_settingToggles(JNIEnv *env, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (!g_bundle || type != 2)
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
        g_toggle_bundle = g_bundle.get();
        GUI::ConfigManipulation(record(false), record(true)).toggle_print_fff_options(&g_bundle->prints.get_edited_preset().config, 0, true);
    } catch (const std::exception &e) {
        BOOST_LOG_TRIVIAL(error) << "toggle_print_fff_options: " << e.what();
    }
    g_toggle_bundle = nullptr;
    for (const auto &[key, st] : states)
        if (!st.field || !st.line)
            out.push_back(key + '\x1e' + (st.field ? "1" : "0") + '\x1e' + (st.line ? "1" : "0") + '\x1e' + one_line(st.reason));
    return to_java(env, out);
}

} // extern "C"
