// JNI bridge: app.orcadroid.Native <-> libslic3r. The core: model, undo, files, slicing, object edits.
// Plates (plates.cpp), arrange and orient (arrange.cpp), presets (presets.cpp), the editing tools (tools.cpp) and
// calibration (calib.cpp) are next to it.
#include <functional>
#include "orcajni.hpp"
#include "slic3r/Utils/ASCIIFolding.hpp"
#include "libslic3r/Tesselate.hpp"
#include "nanosvg/nanosvg.h"
#include "nanosvg/nanosvgrast.h"
std::mutex g_mutex;
Model g_model;
// Undo/redo: whole-model snapshots, like Orca's Ctrl+Z/Ctrl+Y stack. g_mutex held.
// A Model copy shares its meshes (ModelVolume holds them by shared_ptr), so a step costs the object tree, configs and
// painted facets only. shortcut: capped by count; Orca's UndoRedo caps by memory. Revisit with painting (phase H), whose
// facet data is copied per step.
constexpr size_t UNDO_LIMIT = 30;
std::deque<Snapshot> g_undo, g_redo;
// Orca's calibration state (Print::set_calib_params), set by the Calibration menu and cleared by any file load, as
// Plater::priv::load_files does. Applied to each slice.
Calib_Params g_calib;
// While set (Native.batch), edits take no snapshot of their own: a group action is one undo step.
bool g_batch = false;
long g_generation = 0;
static long g_last_generation = 0;
void touch_model() { g_generation = ++g_last_generation; }

void push_undo()
{
    if (g_batch)
        return;
    g_undo.push_back({g_model, plate_states(), g_generation});
    touch_model();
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


JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_bed(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const DynamicPrintConfig config = current_config();
    const BoundingBoxf bb(config.option<ConfigOptionPoints>("printable_area")->values);
    std::vector<float> out{float(bb.min.x()), float(bb.min.y()), float(bb.max.x()), float(bb.max.y()),
                           float(config.opt_float("printable_height"))};
    // PartPlate::generate_exclude_polygon, triangulated as init_model_from_poly: four points are a rectangle with
    // corners rounded by 1 mm, any other list the outline as given.
    if (const auto *area = config.option<ConfigOptionPoints>("bed_exclude_area"); area && area->values.size() >= 3) {
        ExPolygon poly;
        const Pointfs &pts = area->values;
        if (pts.size() == 4) {
            const double r = 1., starts[4] = {1.0 * PI, 1.5 * PI, 0.0, 0.5 * PI};
            const Vec2d toward[4] = {{r, r}, {-r, r}, {-r, -r}, {r, -r}};
            for (int i = 0; i < 4; ++i)
                for (int j = 0; j < 8; ++j) {
                    const double a = starts[i] + j * (0.5 * PI) / 7;
                    const Vec2d c = pts[i] + toward[i];
                    poly.contour.append({scale_(c.x() + std::cos(a) * r), scale_(c.y() + std::sin(a) * r)});
                }
        } else
            for (const Vec2d &p : pts)
                poly.contour.append({scale_(p.x()), scale_(p.y())});
        poly.contour.make_counter_clockwise();
        for (const Vec2f &v : triangulate_expolygon_2f(poly, NORMALS_UP))
            out.insert(out.end(), {v.x(), v.y()});
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's layer slider ticks on the current plate (Model::plates_custom_gcodes): one "type\tprint_z\textruder" per item, type
// a CustomGCode::Type (0 colour change, 1 pause, 2 tool change, 3 template, 4 custom), by height.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_layerGcodes(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (auto it = g_model.plates_custom_gcodes.find(g_current_plate); it != g_model.plates_custom_gcodes.end())
        for (const CustomGCode::Item &item : it->second.gcodes)
            out.push_back(std::to_string(int(item.type)) + '\t' + float_to_string_decimal_point(item.print_z, 3) + '\t' +
                          std::to_string(item.extruder));
    return to_java(env, out);
}

// Orca's layer slider mode on the current plate (Preview::update_layers_slider_mode, IMSlider::SetModeAndOnlyExtruder):
// with several filaments, the plate's objects all on one filament make it MultiAsSingle and allow Change Filament;
// spiral vase stops that, and printing object by object stops adding anything (dmSequentialFffPrint).
struct TickMode { CustomGCode::Mode mode; int filaments; bool can_change_filament; bool sequential; };
static TickMode tick_mode()
{
    DynamicPrintConfig config = current_config();
    config.apply(g_plates[g_current_plate].config);
    const auto *colours = config.option<ConfigOptionStrings>("filament_colour");
    TickMode m{CustomGCode::SingleExtruder, colours ? int(colours->values.size()) : 1, true,
               config.has("print_sequence") && config.opt_enum<PrintSequence>("print_sequence") == PrintSequence::ByObject};
    if (m.filaments > 1) {
        // PartPlate::get_extruders_without_support: the filaments of the parts on this plate.
        std::set<int> used;
        const BoundingBoxf bed = bed_box();
        for (const ModelObject *mo : g_model.objects)
            for (size_t i = 0; i < mo->instances.size(); ++i)
                if (plate_of(bed, *mo, i) == g_current_plate) {
                    for (const ModelVolume *mv : mo->volumes)
                        for (int e : mv->get_extruders())
                            used.insert(e);
                    break;
                }
        m.can_change_filament = used.size() <= 1;
        if (!used.empty())
            m.mode = CustomGCode::MultiAsSingle; // an only extruder
    }
    m.can_change_filament = m.can_change_filament && m.filaments > 1 && !config.opt_bool("spiral_mode");
    return m;
}

// "filaments\tcan change filament (0/1)\tsequential (0/1)": what the layer slider's menu may add on this plate.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_layerGcodeState(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return env->NewStringUTF("1\t0\t0\t0");
    const TickMode m = tick_mode();
    // IMSlider offers "Add Custom Template" only when the printer's Template Custom G-code is set.
    const bool tmpl = !current_config().opt_string("template_custom_gcode").empty();
    return env->NewStringUTF((std::to_string(m.filaments) + '\t' + (m.can_change_filament ? '1' : '0') + '\t' +
                              (m.sequential ? '1' : '0') + '\t' + (tmpl ? '1' : '0')).c_str());
}

// The layer slider's menu at the layer printed at print_z, on the current plate (IMSlider::add_code_as_tick and
// delete_tick): type 1 adds a pause, 2 changes to filament [extruder] (1-based; on a filament change already there it
// switches the filament), 3 adds the printer's Template Custom G-code (written at export), -1 deletes what is there. The plate's mode is stamped as GetTicksValues does. One undo step;
// false when nothing changed (adding where another kind of G-code is, as Orca).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_setLayerGcode(JNIEnv *, jclass, jfloat z, jint type, jint extruder)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return JNI_FALSE;
    const TickMode m = tick_mode();
    CustomGCode::Info &info = g_model.plates_custom_gcodes[g_current_plate];
    std::vector<CustomGCode::Item> &items = info.gcodes;
    auto at = std::find_if(items.begin(), items.end(), [z](const CustomGCode::Item &i) { return std::abs(i.print_z - z) < 1e-4; });
    const auto *colours = current_config().option<ConfigOptionStrings>("filament_colour");
    // TickCodeInfo::get_color_for_tick for a tool change: the filament's colour.
    const std::string colour = colours && extruder >= 1 && size_t(extruder) <= colours->values.size() ? colours->values[extruder - 1] : "";
    if (type < 0) {
        if (at == items.end())
            return JNI_FALSE;
        push_undo(); // copies the model: items stays g_model's
        items.erase(at);
    } else if (at == items.end()) {
        if (m.sequential || (type == CustomGCode::ToolChange && !m.can_change_filament) ||
            (type == CustomGCode::Template && current_config().opt_string("template_custom_gcode").empty()))
            return JNI_FALSE;
        push_undo();
        // TickCodeInfo::add_tick: a pause has no message (BBS) and the first extruder; a template has no text of its own.
        items.push_back(type == CustomGCode::ToolChange ? CustomGCode::Item{double(z), CustomGCode::ToolChange, extruder, colour, ""}
                        : type == CustomGCode::Template ? CustomGCode::Item{double(z), CustomGCode::Template, 1, "", ""}
                                                         : CustomGCode::Item{double(z), CustomGCode::PausePrint, 1, "", ""});
        std::sort(items.begin(), items.end());
    } else if (type == CustomGCode::ToolChange && (at->type == CustomGCode::ToolChange || at->type == CustomGCode::ColorChange) &&
               at->extruder != extruder) {
        push_undo(); // switch_code_for_tick
        at->type = CustomGCode::ToolChange;
        at->extruder = extruder;
        at->color = colour;
    } else
        return JNI_FALSE;
    info.mode = m.mode;
    return JNI_TRUE;
}

// The layer slider's "Add Custom G-code" / "Edit Custom G-code" at print_z on the current plate (IMSlider::add_code_as_tick
// and edit_tick with the text the user typed): adds or replaces the text there; empty text deletes it, as Orca's empty
// edit does. Refused where another kind of layer G-code is, or while printing object by object. One undo step.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_setLayerCustomGcode(JNIEnv *env, jclass, jfloat z, jstring jtext)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return JNI_FALSE;
    const std::string text = to_string(env, jtext);
    const TickMode m = tick_mode();
    CustomGCode::Info &info = g_model.plates_custom_gcodes[g_current_plate];
    std::vector<CustomGCode::Item> &items = info.gcodes;
    auto at = std::find_if(items.begin(), items.end(), [z](const CustomGCode::Item &i) { return std::abs(i.print_z - z) < 1e-4; });
    if (at != items.end() && at->type != CustomGCode::Custom)
        return JNI_FALSE;
    if (at == items.end() ? text.empty() || m.sequential : at->extra == text)
        return JNI_FALSE;
    push_undo(); // copies the model: items stays g_model's
    if (text.empty())
        items.erase(at);
    else if (at != items.end())
        at->extra = text;
    else {
        items.push_back(CustomGCode::Item{double(z), CustomGCode::Custom, 1, "", text});
        std::sort(items.begin(), items.end());
    }
    info.mode = m.mode;
    return JNI_TRUE;
}

// The custom G-code text at print_z on the current plate ("" if none).
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_layerCustomGcode(JNIEnv *env, jclass, jfloat z)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    auto it = g_model.plates_custom_gcodes.find(g_current_plate);
    if (it != g_model.plates_custom_gcodes.end())
        for (const CustomGCode::Item &i : it->second.gcodes)
            if (std::abs(i.print_z - z) < 1e-4 && i.type == CustomGCode::Custom)
                return env->NewStringUTF(i.extra.c_str());
    return env->NewStringUTF("");
}

// The printer's pause G-code (machine_pause_gcode), which a pause inserts; empty, the printer does not stop.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_pauseGcode(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF(g_bundle ? current_config().opt_string("machine_pause_gcode").c_str() : "");
}

// The plate's texture file (a maker's logo), as Plater::set_bed_shape picks it: the printer's bed_custom_texture, else
// its model's bed_texture; "" for none or a file update_logo_texture_filename would refuse. Orca's own printers show
// bed type textures instead (render_bedtype_logo). shortcut: those are not drawn.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_bedTexture(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::string out;
    if (g_bundle && !g_bundle->is_bbl_vendor()) {
        const DynamicPrintConfig config = current_config();
        const Preset &printer = g_bundle->printers.get_selected_preset();
        out = config.opt_string("bed_custom_texture");
        if (out.empty() && printer.is_system)
            out = PresetUtils::system_printer_bed_texture(printer);
        else if (out.empty() && config.has("printer_model") && !config.opt_string("printer_model").empty())
            out = g_bundle->get_texture_for_printer_model(config.opt_string("printer_model"));
        boost::system::error_code ec;
        if (!(boost::algorithm::iends_with(out, ".png") || boost::algorithm::iends_with(out, ".svg")) || !boost::filesystem::exists(out, ec))
            out.clear();
    }
    return env->NewStringUTF(out.c_str());
}

// An SVG drawn into RGBA pixels at most maxPx on its longer side, as GLTexture::load_from_svg: width, height, then the
// pixels (one int each, bytes R, G, B, A); null when it cannot be read.
JNIEXPORT jintArray JNICALL Java_app_orcadroid_Native_rasterizeSvg(JNIEnv *env, jclass, jstring path, jint maxPx)
{
    NSVGimage *image = nsvgParseFromFile(to_string(env, path).c_str(), "px", 96.0f);
    if (image == nullptr)
        return nullptr;
    const float scale = float(maxPx) / std::max(image->width, image->height);
    const int w = int(scale * image->width), h = int(scale * image->height);
    NSVGrasterizer *rast = w > 0 && h > 0 ? nsvgCreateRasterizer() : nullptr;
    if (rast == nullptr) {
        nsvgDelete(image);
        return nullptr;
    }
    std::vector<jint> out(2 + size_t(w) * size_t(h), 0);
    out[0] = w;
    out[1] = h;
    nsvgRasterizeXY(rast, image, 0, 0, float(w) / image->width, float(h) / image->height,
                    reinterpret_cast<unsigned char *>(out.data() + 2), w, h, w * 4);
    nsvgDeleteRasterizer(rast);
    nsvgDelete(image);
    jintArray arr = env->NewIntArray(jsize(out.size()));
    env->SetIntArrayRegion(arr, 0, jsize(out.size()), out.data());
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
    to.push_back({std::move(g_model), plate_states(), g_generation});
    g_model = std::move(from.back().model);
    g_generation = from.back().generation;
    restore_plates(std::move(from.back().plates));
    from.pop_back();
    return JNI_TRUE;
}

// "undo count\tredo count", for enabling the buttons.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_undoState(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return env->NewStringUTF((std::to_string(g_undo.size()) + '\t' + std::to_string(g_redo.size())).c_str());
}

// The model's change state (g_generation): equal to the one read at the last save means no unsaved model changes.
JNIEXPORT jlong JNICALL Java_app_orcadroid_Native_modelGeneration(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return g_generation;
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
                g_plates.assign(size_t(project_plates), Plate());
                for (size_t p = 0; p < plates.size(); ++p) {
                    g_plates[p].config = plates[p]->config;
                    g_plates[p].name = plates[p]->plate_name;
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
                // Plater::priv::load_files: the per-filament lists padded to the filament count, and projects older
                // than 2.0 brought to the prime tower and adhesiveness settings that came with it.
                Preset::normalize(full);
                if (version < Semver(2, 0, 0)) {
                    const size_t filaments = full.option<ConfigOptionStrings>("filament_colour", true)->values.size();
                    if (auto *prime = full.option<ConfigOptionFloats>("filament_prime_volume"); prime && !prime->values.empty() && filaments > 1)
                        prime->values.resize(filaments, prime->values.front());
                    full.option<ConfigOptionEnum<WipeTowerWallType>>("wipe_tower_wall_type", true)->value = WipeTowerWallType::wtwRectangle;
                    full.option<ConfigOptionPercent>("prime_tower_infill_gap", true)->value = 100;
                    full.option<ConfigOptionInts>("filament_adhesiveness_category", true)->values.assign(filaments, 100);
                    std::vector<std::string> &diff = full.option<ConfigOptionStrings>("different_settings_to_system", true)->values;
                    diff.resize(filaments + 2);
                    auto add_keys = [&diff](size_t i, std::initializer_list<const char *> keys) {
                        std::vector<std::string> list;
                        Slic3r::unescape_strings_cstyle(diff[i], list);
                        list.insert(list.end(), keys.begin(), keys.end());
                        diff[i] = Slic3r::escape_strings_cstyle(list);
                    };
                    add_keys(0, {"wipe_tower_wall_type", "prime_tower_infill_gap"});
                    for (size_t i = 0; i < filaments; ++i)
                        add_keys(i + 1, {"filament_adhesiveness_category"});
                }
                g_bundle->load_config_model(file, std::move(full), version);
                // The towers where the project had them (Orca saves every plate's).
                g_plates.resize(size_t(project_plates));
                reset_wipe_towers();
                g_edit_filament = 0; // the project's filament 1 is the selection
                const auto *wx = g_bundle->project_config.option<ConfigOptionFloats>("wipe_tower_x");
                const auto *wy = g_bundle->project_config.option<ConfigOptionFloats>("wipe_tower_y");
                if (wx && wy)
                    for (size_t p = 0; p < g_plates.size() && p < wx->values.size() && p < wy->values.size(); ++p)
                        g_plates[p].tower = Vec2d(wx->values[p], wy->values[p]);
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
        drop_slices(); // another model: no slicing data to keep
        g_calib = Calib_Params(); // "SoftFever: ugly fix so we can exist pa calib mode"
        if (project) {
            g_plates.resize(size_t(project_plates));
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

void place_free(ModelObject &mo, size_t i) { FreeSpots().place(mo, i); }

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

JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteAll(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_model.objects.empty())
        return;
    push_undo();
    g_model.clear_objects();
}

// Saves the plate as an Orca project, as File > Save project (Plater::export_3mf with SplitModel | ShareMesh):
// every plate with its objects, the edited settings and the user presets they use, and each plate's picture
// (Metadata/plate_N.png, rendered by the app at Orca's THUMBNAIL_SIZE_3MF, 512x512). shortcut: no no-light, top or pick
// pictures (Bambu's device page uses those).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_saveProject(JNIEnv *env, jclass, jstring path, jobjectArray images)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "Pick a printer first");
    std::vector<ThumbnailData> thumbnails(std::min<jsize>(env->GetArrayLength(images), plate_count()));
    std::vector<ThumbnailData *> thumbnail_ptrs;
    for (jsize k = 0; k < jsize(thumbnails.size()); ++k) {
        auto img = jbyteArray(env->GetObjectArrayElement(images, k));
        ThumbnailData &t = thumbnails[k];
        t.set(512, 512);
        if (env->GetArrayLength(img) == jsize(t.pixels.size()))
            env->GetByteArrayRegion(img, 0, jsize(t.pixels.size()), reinterpret_cast<jbyte *>(t.pixels.data()));
        else
            t.reset(); // no picture for this plate
        env->DeleteLocalRef(img);
        thumbnail_ptrs.push_back(&t);
    }
    PlateDataPtrs plates;
    try {
        const BoundingBoxf bed = bed_box();
        for (int p = 0; p < plate_count(); ++p) {
            auto *plate = new PlateData();
            plates.push_back(plate);
            plate->plate_index = p;
            plate->config.apply(g_plates[p].config);
            plate->plate_name = g_plates[p].name;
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
        params.thumbnail_data = thumbnail_ptrs;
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


// Slices the loaded model with the selected presets and writes G-code to outPath.
// Returns "<summary>\t<file name>", then one line per notice ("<E|S|W>\t<object>\t<text>"). The file name is Orca's: the printer's filename_format
// with nameBase as {input_filename_base} (BackgroundSlicingProcess::output_filepath_for_project), folded to ASCII.
static int g_error_object = -1; // the model object the last failed slice named, -1 for none


JNIEXPORT jint JNICALL Java_app_orcadroid_Native_sliceErrorObject(JNIEnv *, jclass) { return g_error_object; }

// The Print a slice is using, from taking it until it is done (it runs outside g_mutex); guarded by g_mutex.
static const Print *g_slicing = nullptr;

// BackgroundSlicingProcess::apply for [plate]: its model and settings onto [print] (Print::apply invalidates only the steps
// a change touches). Returns the config it sliced with. Throws when the plate cannot be sliced. g_mutex held.
static DynamicPrintConfig apply_plate(Print &print, int plate)
{
    // Every plate's tower position, in the project's wipe_tower_x/y lists the print reads at its plate index.
    store_wipe_tower_positions();
    // As Plater::priv::update_background_process: full_config(false) keeps the filament arrays one column per
    // variant and fills filament_self_index. shortcut: single extruder (Orca passes filament maps on multi).
    DynamicPrintConfig config = g_bundle ? g_bundle->full_config(false) : current_config();
    if (g_model.objects.empty())
        throw std::runtime_error("No model loaded");
    config.apply(g_plates[plate].config); // BackgroundSlicingProcess::apply: the plate's settings win
    // Orca slices the current plate: instances outside its area are left out, G-code is relative to it.
    const Vec2d o = plate_origin(bed_box(), plate);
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
    print.set_plate_index(plate); // Orca's messages name the plate ("Plate %d: ...")
    g_model.curr_plate_index = plate; // whose layer G-codes (pauses...) the print takes, as Orca's
    print.set_calib_params(g_calib);
    pa_pattern_gcode(config, plate);
    // As BackgroundSlicingProcess::process_fff: Bambu printers skip checks and take Bambu-only G-code paths.
    print.is_BBL_printer() = g_bundle && g_bundle->is_bbl_vendor();
    print.apply(g_model, config);
    return config;
}

// Whether [plate]'s kept slice is still its G-code: the current model and settings applied to its Print, as Orca's
// background process does after each change, leave the G-code export done. Orca keeps other plates' slices this way
// when one plate changes.
// [done] on the plate's kept Print after Print::apply of the current model and settings; false while it is being sliced.
static bool plate_check(int plate, const std::function<bool(const Print &)> &done)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate < 0 || plate >= plate_count() || !g_plates[plate].print || !g_plates[plate].result)
        return false;
    Print &print = *g_plates[plate].print;
    if (g_slicing == &print)
        return false; // being sliced
    bool ok = false;
    try {
        apply_plate(print, plate);
        ok = done(print);
    } catch (const std::exception &) {
    }
    g_model.curr_plate_index = g_current_plate;
    return ok;
}

JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_plateSliced(JNIEnv *, jclass, jint plate)
{
    return plate_check(plate, [](const Print &print) { return print.is_step_done(psGCodeExport); });
}

// The plate's toolpaths still hold, only its G-code is to be written again: as after a pause or filament change on the
// layer slider, which invalidate the export (and the wipe tower, Print::apply), not the layers. Orca's preview keeps
// showing them until the plate is sliced again (Preview::on_tick_changed only reloads it).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_plateToolpathsKept(JNIEnv *, jclass, jint plate)
{
    return plate_check(plate, [](const Print &print) {
        return print.is_step_done(posSlice) && print.is_step_done(posPerimeters) && print.is_step_done(posInfill) &&
               print.is_step_done(posSupportMaterial) && print.is_step_done(psSkirtBrim);
    });
}

JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_slice(JNIEnv *env, jclass, jstring outPath, jstring nameBase)
{
    g_error_object = -1;
    int plate = 0;
    std::shared_ptr<Print> slot;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        plate = g_current_plate;
        std::shared_ptr<Print> &kept = g_plates[plate].print;
        if (!kept)
            kept = std::make_shared<Print>();
        slot = kept;
        g_slicing = slot.get();
    }
    struct Slicing { ~Slicing() { std::lock_guard<std::mutex> lock(g_mutex); g_slicing = nullptr; } } slicing;
    Print &print = *slot; // outside the try: its objects name the parts in SlicingErrors
    try {
        DynamicPrintConfig config;
        {
            // Print::apply copies the model, so edits can continue while process() runs.
            std::lock_guard<std::mutex> lock(g_mutex);
            if (plate != g_current_plate)
                throw std::runtime_error("The plate changed while slicing started");
            config = apply_plate(print, plate);
        }
        // Warnings Orca shows as notifications after slicing: validate()'s, then the steps' (support necessity, ...).
        std::vector<StringObjectException> checks;
        const StringObjectException err = print.validate(&checks);
        if (!err.string.empty()) {
            // The object it is about, for the error's "Jump to" (push_validate_error_notification).
            const ModelObject *mo = nullptr;
            if (auto *po = dynamic_cast<const PrintObjectBase *>(err.object))
                mo = po->model_object();
            else if (auto *mi = dynamic_cast<const ModelInstance *>(err.object))
                mo = mi->get_object();
            else
                mo = dynamic_cast<const ModelObject *>(err.object);
            std::lock_guard<std::mutex> lock(g_mutex);
            auto it = mo ? std::find_if(g_model.objects.begin(), g_model.objects.end(), [&](const ModelObject *o) { return o->id() == mo->id(); })
                         : g_model.objects.end();
            g_error_object = it == g_model.objects.end() ? -1 : int(it - g_model.objects.begin());
            throw std::runtime_error(err.string);
        }
        // Each with Orca's notification level ('E' error, 'S' serious warning, 'W' warning) and the model object it
        // is about (Orca's "Jump to"), by ObjectID: the print's model copy keeps the IDs of g_model's objects.
        struct Notice { char level; ObjectID object; std::string text; };
        auto warnings = std::make_shared<std::vector<Notice>>();
        auto add = [warnings](char level, ObjectID object, const std::string &text) { // g_progress_mutex held after process() starts
            const std::string t = boost::trim_copy(text); // Orca's texts often end in a newline
            if (!t.empty() && std::none_of(warnings->begin(), warnings->end(), [&](const Notice &n) { return n.text == t; }))
                warnings->push_back({level, object, t});
        };
        for (const StringObjectException &w : checks) { // process_validation_warning: ValidateWarning
            ObjectID object;
            if (auto *po = dynamic_cast<const PrintObject *>(w.object))
                object = po->model_object()->id();
            else if (auto *mo = dynamic_cast<const ModelObject *>(w.object))
                object = mo->id();
            add('W', object, w.string);
        }
        print.set_status_callback([add, &print](const PrintBase::SlicingStatus &st) {
            std::lock_guard<std::mutex> l(g_progress_mutex);
            if (st.flags & (PrintBase::SlicingStatus::UPDATE_PRINT_STEP_WARNINGS | PrintBase::SlicingStatus::UPDATE_PRINT_OBJECT_STEP_WARNINGS)) {
                // Plater::on_slicing_update: serious for empty layers, else a warning; an object's steps name it.
                const bool serious = st.message_type == PrintStateBase::SlicingReplaceInitEmptyLayers ||
                                     st.message_type == PrintStateBase::SlicingEmptyGcodeLayers;
                ObjectID object;
                if (st.flags & PrintBase::SlicingStatus::UPDATE_PRINT_OBJECT_STEP_WARNINGS)
                    if (const PrintObject *po = print.get_object(st.warning_object_id))
                        object = po->model_object()->id();
                add(serious ? 'S' : 'W', object, st.text);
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
        // The steps Print::apply kept did not run again, so their warnings come from their state, as Orca's
        // notifications stay up for them (the same texts from the steps that ran are dropped by add()).
        {
            std::lock_guard<std::mutex> l(g_progress_mutex);
            for (int step = 0; step < psCount; ++step)
                for (const PrintStateBase::Warning &w : print.step_state_with_warnings(PrintStep(step)).warnings)
                    add(w.message_id == PrintStateBase::SlicingEmptyGcodeLayers ? 'S' : 'W', ObjectID(), w.message);
            for (const PrintObject *po : print.objects())
                for (int step = 0; step < posCount; ++step)
                    for (const PrintStateBase::Warning &w : po->step_state_with_warnings(PrintObjectStep(step)).warnings)
                        add(w.message_id == PrintStateBase::SlicingReplaceInitEmptyLayers ? 'S' : 'W', po->model_object()->id(), w.message);
        }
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
        // GCode::do_export returns early, leaving the result empty, when the export step is done and its file exists
        // (Orca's "previous gcode file" path), and the export that follows crashes on it. shortcut: export again instead
        // of Orca's reuse of the previous file and result (about 2 s on a Benchy when nothing changed).
        print.set_gcode_file_invalidated();
        print.export_gcode(to_string(env, outPath), result.get(), thumbnails);
        {
            // GLCanvas3D's checks of the finished G-code (ToolHeightOutside, ToolpathOutside, GCodeConflict), with its
            // wording. The processor's moves carry the plate's offset (GCodeProcessor: "position has plate offset"),
            // so they are checked against the plate's area, as Orca's build volume of the current plate.
            float top = 0.f;
            std::map<unsigned int, float> layer_z; // GCodeViewer's layers: by the moves' layer_id, at their top
            for (const GCodeProcessorResult::MoveVertex &m : result->moves)
                if (m.type == EMoveType::Extrude) {
                    top = std::max(top, m.position.z());
                    float &z = layer_z[m.layer_id];
                    z = std::max(z, m.position.z());
                }
            const double height = config.opt_float("printable_height");
            Pointfs area = config.option<ConfigOptionPoints>("printable_area")->values;
            for (Vec2d &p : area)
                p += to_2d(print.get_plate_origin());
            const bool inside = BuildVolume(area, height, {}, {}).all_paths_inside(*result, BoundingBoxf3());
            std::lock_guard<std::mutex> l(g_progress_mutex);
            if (top - height >= 1e-6) // SLICING_ERROR in Orca
                add('E', ObjectID(), "A G-code path goes beyond the max print height.");
            else if (!inside)
                add('E', ObjectID(), "A G-code path goes beyond plate boundaries.");
            else if (const auto &c = result->conflict_result) {
                // The layer as GCodeViewer gives it (libvgcode Layers::get_layer_id_at): how many layers are at or below Z.
                const size_t layer = std::count_if(layer_z.begin(), layer_z.end(), [&](const auto &l) { return l.second <= float(c->_height); });
                // A serious warning about the second object (GLCanvas3D: conflictInst / conflictObj).
                ObjectID object;
                if (auto *inst = static_cast<const PrintInstance *>(c->_obj2))
                    object = inst->model_instance ? inst->model_instance->get_object()->id()
                                                  : inst->print_object ? inst->print_object->model_object()->id() : ObjectID();
                add('S', object, (boost::format("Conflicts of G-code paths have been found at layer %d, Z = %.2lfmm. "
                                                "Please separate the conflicted objects farther (%s <-> %s).") %
                                  layer % c->_height % c->_objName1 % c->_objName2).str());
            }
            // shortcut: Orca runs these (run_post_process_scripts); Android cannot run desktop scripts, so say so.
            const auto *scripts = config.option<ConfigOptionStrings>("post_process");
            if (scripts && std::any_of(scripts->values.begin(), scripts->values.end(), [](const std::string &v) { return !v.empty(); }))
                add('W', ObjectID(), "Post-processing scripts are not run on Android: the G-code is as sliced.");
        }
        const auto &mode = result->print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)];
        size_t layers = 0; // the tallest object's: each object has its own layer stack
        for (const PrintObject *po : print.objects())
            layers = std::max(layers, po->layer_count());
        std::string summary = std::to_string(layers) + " layers, " + short_time(get_time_dhms(mode.time)) + "\t" +
                              fold_utf8_to_ascii(print.output_filename(to_string(env, nameBase)));
        {
            // One line per notice: "<level>\t<object index or -1>\t<text>".
            std::lock_guard<std::mutex> lock(g_mutex);
            std::lock_guard<std::mutex> l(g_progress_mutex); // the callback may still be writing from a worker
            for (const Notice &n : *warnings) {
                auto it = std::find_if(g_model.objects.begin(), g_model.objects.end(), [&](const ModelObject *o) { return o->id() == n.object; });
                const int obj = n.object.valid() && it != g_model.objects.end() ? int(it - g_model.objects.begin()) : -1;
                summary += std::string("\n") + n.level + "\t" + std::to_string(obj) + "\t" + boost::replace_all_copy(n.text, "\n", " ");
            }
        }
        const auto *colors = config.option<ConfigOptionStrings>("filament_colour");
        std::vector<std::string> cols = colors != nullptr ? colors->values : std::vector<std::string>{};
        {
            std::lock_guard<std::mutex> lock(g_mutex);
            // Kept only while the plate still holds this Print: deleted or reset since, the result is not its own.
            if (plate < plate_count() && g_plates[plate].print == slot) {
                g_plates[plate].result = result;
                g_plates[plate].result_colours = cols;
            }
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
    if (plate < 0 || plate >= plate_count() || !g_plates[plate].result)
        return JNI_FALSE;
    const auto ticks = g_model.plates_custom_gcodes.find(plate);
    preview_set_result(g_plates[plate].result, g_plates[plate].result_colours,
                       ticks != g_model.plates_custom_gcodes.end() ? ticks->second.gcodes : std::vector<CustomGCode::Item>{});
    return JNI_TRUE;
}

// Orca's File > Open G-code (Plater::load_gcode): a G-code file's moves for the preview, as plate 1's result, after a
// new project. Returns the estimated print time. shortcut: the settings an Orca G-code carries are not loaded (Orca
// selects them as a project's), and the file's cost is not shown.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_loadGcode(JNIEnv *env, jclass, jstring path)
{
    const std::string file = to_string(env, path);
    auto result = std::make_shared<GCodeProcessorResult>();
    try {
        GCodeProcessor processor;
        processor.init_filament_maps_and_nozzle_type_when_import_only_gcode();
        {
            std::lock_guard<std::mutex> lock(g_mutex);
            GCodeProcessor::s_IsBBLPrinter = g_bundle && g_bundle->is_bbl_vendor();
        }
        processor.process_file(file);
        *result = processor.extract_result();
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
    if (std::none_of(result->moves.begin(), result->moves.end(), [](const auto &m) { return m.type == EMoveType::Extrude; })) {
        throw_java(env, "The selected file contains no G-code moves to preview.");
        return nullptr;
    }
    const auto &mode = result->print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)];
    std::vector<std::string> cols = result->extruder_colors;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_plates[0].print.reset();
        g_plates[0].result = result;
        g_plates[0].result_colours = cols;
    }
    preview_set_result(result, std::move(cols));
    return env->NewStringUTF(short_time(get_time_dhms(mode.time)).c_str());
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


// Instance 0 state, 37 floats: [0..15] model matrix (column-major, for GL), [16..21] world bbox min/max,
// [22..24] offset, [25..27] rotation (radians, XYZ Euler), [28..30] scale along the object's own axes, [31..36] the
// box of its parts in its own frame (before the instance transform: Selection's instance local bounding box).
static jfloatArray instance_state(JNIEnv *env, ModelObject &mo)
{
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d &m = mi.get_matrix();
    const BoundingBoxf3 bb = mo.instance_bounding_box(0);
    const Vec3d off = mi.get_offset(), rot = mi.get_rotation();
    float out[37];
    BoundingBoxf3 local;
    for (const ModelVolume* v : mo.volumes)
        if (v->is_model_part())
            local.merge(v->mesh().transformed_bounding_box(v->get_matrix()));
    for (int i = 0; i < 16; ++i)
        out[i] = float(m.data()[i]); // Eigen is column-major, like GL
    for (int i = 0; i < 3; ++i) {
        out[16 + i] = float(bb.min[i]);
        out[19 + i] = float(bb.max[i]);
        out[22 + i] = float(off[i]);
        out[25 + i] = float(rot[i]);
        out[31 + i] = float(local.min[i]);
        out[34 + i] = float(local.max[i]);
    }
    for (int i = 0; i < 3; ++i)
        out[28 + i] = float(mi.get_scaling_factor()[i]);
    jfloatArray arr = env->NewFloatArray(37);
    env->SetFloatArrayRegion(arr, 0, 37, out);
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
size_t overrides(const ModelConfig &config) { return config.size() - (config.has("extruder") ? 1 : 0); }

// The object list as JSON: [{name, instances, overrides, printable, extruder, volumes: [{type, name, overrides, emboss,
// extruder}]}]; read by name in ObjectList.kt, so a new field does not shift the others.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_objectList(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    nlohmann::json out = nlohmann::json::array();
    for (const ModelObject *mo : g_model.objects) {
        nlohmann::json volumes = nlohmann::json::array();
        for (const ModelVolume *mv : mo->volumes)
            volumes.push_back({{"type", int(mv->type())}, {"name", mv->name}, {"overrides", overrides(mv->config)},
                               {"emboss", mv->is_text() || mv->is_svg()}, {"extruder", mv->config.has("extruder") ? mv->config.extruder() : 0}});
        out.push_back({{"name", mo->name},
                       {"instances", mo->instances.size()},
                       {"overrides", overrides(mo->config)},
                       {"printable", mo->printable && std::any_of(mo->instances.begin(), mo->instances.end(), [](const ModelInstance *i) { return i->printable; })},
                       {"extruder", std::max(1, mo->config.has("extruder") ? mo->config.extruder() : 1)},
                       {"volumes", std::move(volumes)}});
    }
    return env->NewStringUTF(out.dump(-1, ' ', false, nlohmann::json::error_handler_t::replace).c_str());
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
    g_plates.assign(1, Plate());
    g_current_plate = 0;
}

// Orca's File > Export > Export all objects as STL: every instance of every object, merged, as a binary STL.
// shortcut: Orca subtracts negative parts first (CSG); here only the positive parts are written.
// With obj >= 0, that object only (its object menu's Export as one STL).
// drc: Orca's "Export as DRC" (Draco, quantized to drcBits: Orca's "drc_bits" preference, 0 = lossless).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_exportStl(JNIEnv *env, jclass, jstring path, jint obj, jboolean drc, jint drcBits)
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
    if (all.empty() || !(drc ? store_drc(file.c_str(), &all, int(drcBits)) : store_stl(file.c_str(), &all, true)))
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




} // extern "C"
