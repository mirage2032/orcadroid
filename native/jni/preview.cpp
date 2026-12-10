// G-code preview with Orca's own renderer (libvgcode) and its result converter (LibVGCodeWrapper).
// GL calls run on the app's GL thread (previewRender, previewSurfaceCreated); queries and settings may come from the
// UI thread, so everything touching the viewer holds g_preview_mutex.
#include "preview.hpp"
#include "gl_shim.hpp"
#include "orcajni.hpp"
#include "realistic.hpp"

#include "GUI_App.hpp"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/BuildVolume.hpp"

#include "slic3r/GUI/3DScene.hpp"
#include "slic3r/GUI/LibVGCode/LibVGCodeWrapper.hpp"

#include <jni.h>
#include <GLES3/gl3.h>
#include <algorithm>
#include <cmath>
#include <boost/log/trivial.hpp>

#include <cstdio>
#include <map>
#include <optional>
#include <memory>
#include <mutex>
#include <sstream>

namespace {
std::mutex g_preview_mutex;
std::unique_ptr<libvgcode::Viewer> g_viewer;
// Last slice, kept to rebuild the preview after the GL context is recreated.
std::shared_ptr<Slic3r::GCodeProcessorResult> g_result;
std::vector<std::string> g_colors;
std::vector<Slic3r::CustomGCode::Item> g_ticks; // the plate's layer G-codes now, see repaint_filament_changes()
bool g_pending = false;   // g_result not yet loaded into g_viewer
bool g_loaded = false;    // g_viewer holds data
int g_pending_move = -1;  // the moves slider's latest value, applied by the next frame (-1: none)

// The preferences the preview follows (Orca's app config), read under g_mutex at each frame before g_preview_mutex is
// taken (the slicing side takes g_mutex, then g_preview_mutex).
struct Graphics {
    bool realistic = false, gloss = false, ssao = false, dim = false, translucent = true;
    int brightness = 40;
    Slic3r::GUI::ShadowMode shadows = Slic3r::GUI::ShadowMode::Off;
    std::string default_view, last_view;
    std::optional<Slic3r::BuildVolume> bed;
};
Graphics g_graphics;
std::string g_applied_view_key; // GCodeViewer::m_applied_default_view_type_key
std::string g_error;      // last init/load failure, for the UI
// The UI thread's queries never wait for the GL thread (which holds g_preview_mutex while it converts a slice or draws):
// when it is busy they answer what they answered last time.
std::mutex g_cache_mutex;
std::vector<float> g_layer_z; // per layer, refreshed on each load

void throw_java(JNIEnv *env, const std::string &msg) { env->ThrowNew(env->FindClass("java/lang/RuntimeException"), msg.c_str()); }

// The filament each layer prints with after the filament changes (ToolChange items) in [ticks] at [z]: the last change at
// or below it (0-based), or -1 below the first.
int filament_at(const std::vector<Slic3r::CustomGCode::Item> &ticks, float z)
{
    int filament = -1;
    for (const Slic3r::CustomGCode::Item &t : ticks)
        if (t.type == Slic3r::CustomGCode::ToolChange && t.print_z <= z + 1e-4)
            filament = t.extruder - 1;
    return filament;
}

// A filament change added or removed on the layer slider since the slice is drawn before the plate is sliced again (Orca
// waits for the new G-code): the moves of each layer whose filament now differs from the sliced one take the new
// filament, in the filament schemes. shortcut: a layer that no change covers any more takes the first extrusion's
// filament (an object on another filament is drawn in it), and the purges, the wipe tower and the legend's weights stay
// as sliced until then.
void repaint_filament_changes(std::vector<libvgcode::PathVertex> &vertices)
{
    const auto &sliced = g_result->custom_gcode_per_print_z;
    if (g_ticks == sliced)
        return;
    uint8_t base = 0;
    for (const libvgcode::PathVertex &v : vertices)
        if (v.is_extrusion()) { base = v.extruder_id; break; }
    const size_t colours = std::max<size_t>(g_colors.size(), 1);
    float z = -1.f;
    int now = -1, was = -1;
    for (libvgcode::PathVertex &v : vertices) {
        if (v.position[2] != z) { z = v.position[2]; now = filament_at(g_ticks, z); was = filament_at(sliced, z); }
        if (now == was)
            continue;
        const uint8_t f = uint8_t(std::min<size_t>(now >= 0 ? size_t(now) : base, colours - 1));
        v.extruder_id = f;
        v.color_id = f;
    }
}

// GCodeViewer::view_type_config_map: the names "preview_default_view_type" takes.
const std::vector<std::pair<std::string, libvgcode::EViewType>> VIEW_TYPE_NAMES = {
    { "summary", libvgcode::EViewType::Summary }, { "feature_type", libvgcode::EViewType::FeatureType },
    { "color_print", libvgcode::EViewType::ColorPrint }, { "speed", libvgcode::EViewType::Speed },
    { "actual_speed", libvgcode::EViewType::ActualSpeed }, { "acceleration", libvgcode::EViewType::Acceleration },
    { "jerk", libvgcode::EViewType::Jerk }, { "height", libvgcode::EViewType::Height }, { "width", libvgcode::EViewType::Width },
    { "volumetric_flow_rate", libvgcode::EViewType::VolumetricFlowRate },
    { "actual_volumetric_flow_rate", libvgcode::EViewType::ActualVolumetricFlowRate },
    { "layer_time_linear", libvgcode::EViewType::LayerTimeLinear },
    { "layer_time_logarithmic", libvgcode::EViewType::LayerTimeLogarithmic },
    { "fan_speed", libvgcode::EViewType::FanSpeed }, { "temperature", libvgcode::EViewType::Temperature },
    { "pressure_advance", libvgcode::EViewType::PressureAdvance },
};

bool view_type_from_name(const std::string &name, libvgcode::EViewType &type)
{
    for (const auto &[n, t] : VIEW_TYPE_NAMES)
        if (n == name) { type = t; return true; }
    return false;
}

// GCodeViewer::apply_default_view_type: the scheme a slice opens with, only when the preference's choice changes, so one
// picked by hand stays from one slice to the next.
void apply_default_view_type()
{
    const std::string &preference = g_graphics.default_view;
    std::string key = preference;
    libvgcode::EViewType type = libvgcode::EViewType::FeatureType;
    if (preference == "last") {
        if (!view_type_from_name(g_graphics.last_view, type))
            type = libvgcode::EViewType::FeatureType;
    } else if (!view_type_from_name(preference, type)) {
        const bool multi_material = g_viewer->get_used_extruders_count() > 1;
        type = multi_material ? libvgcode::EViewType::ColorPrint : libvgcode::EViewType::FeatureType;
        key = multi_material ? "auto_multi_material" : "auto_single_material";
    }
    if (g_applied_view_key == key)
        return;
    g_applied_view_key = key;
    g_viewer->set_view_type(type);
}

libvgcode::Mat4x4 to_mat(const Slic3r::Transform3d &t)
{
    const Eigen::Matrix4f m = t.matrix().cast<float>();
    libvgcode::Mat4x4 out;
    std::copy(m.data(), m.data() + 16, out.begin());
    return out;
}

Slic3r::Transform3d to_transform(const libvgcode::Mat4x4 &m)
{
    Slic3r::Transform3d t;
    for (int k = 0; k < 16; ++k)
        t.matrix()(k % 4, k / 4) = m[k];
    return t;
}

// GL thread, g_preview_mutex held.
void ensure_loaded()
{
    if (!g_viewer) {
        g_viewer = std::make_unique<libvgcode::Viewer>();
        const char *version = reinterpret_cast<const char *>(glGetString(GL_VERSION));
        g_viewer->init(version != nullptr ? version : "OpenGL ES 3.0");
        // Orca's AppConfig defaults: the moves slider scrubs the top layer only (seq_top_layer_only = 1),
        // lower layers stay fully shown and undimmed (preview_dim_previous_layers = 0).
        if (!g_viewer->is_top_layer_only_view_range())
            g_viewer->toggle_top_layer_only_view_range();
    }
    if (g_pending && g_result) {
        g_pending = false;
        // Preview::update_layers_slider: a slice again with the same top height (after adding a pause...) keeps the layers
        // shown, each end found by its height; an end at the bottom or the top stays there. Any other print shows them all.
        const size_t old_count = g_loaded ? g_viewer->get_layers_count() : 0;
        const auto old_range = old_count > 0 ? g_viewer->get_layers_view_range() : libvgcode::Interval{0, 0};
        const float old_top = old_count > 0 ? g_viewer->get_layer_z(old_count - 1) : 0.f;
        const float z_low = old_count > 0 ? g_viewer->get_layer_z(old_range[0]) : 0.f;
        const float z_high = old_count > 0 ? g_viewer->get_layer_z(old_range[1]) : 0.f;
        const bool snap_low = old_range[0] == 0, snap_high = old_count == 0 || old_range[1] + 1 >= old_count;
        g_viewer->reset();
        libvgcode::GCodeInputData input = libvgcode::convert(*g_result, g_colors, g_colors, *g_viewer);
        repaint_filament_changes(input.vertices);
        g_viewer->load(std::move(input));
        g_loaded = true;
        apply_default_view_type();
        std::vector<float> zs(g_viewer->get_layers_count());
        for (size_t i = 0; i < zs.size(); ++i)
            zs[i] = g_viewer->get_layer_z(i);
        std::lock_guard<std::mutex> cache(g_cache_mutex);
        g_layer_z = std::move(zs);
        // Orca opens the preview on the whole print with every move of the top layer shown.
        uint32_t low = 0, high = uint32_t(g_layer_z.size() - 1);
        if (old_count > 0 && !g_layer_z.empty() && std::abs(g_layer_z.back() - old_top) <= 1e-6f) {
            // find_close_layer_idx: the layer at that height, if one is (float heights: libvgcode keeps them as floats)
            auto at = [](const std::vector<float> &zs, float z) {
                const auto it = std::min_element(zs.begin(), zs.end(), [z](float a, float b) { return std::abs(a - z) < std::abs(b - z); });
                return std::abs(*it - z) <= 1e-6f ? int(it - zs.begin()) : -1;
            };
            if (!snap_low) if (int i = at(g_layer_z, z_low); i >= 0) low = uint32_t(i);
            if (!snap_high) if (int i = at(g_layer_z, z_high); i >= 0) high = uint32_t(i);
        }
        if (!g_layer_z.empty())
            g_viewer->set_layers_view_range(low, std::max(low, high));
    }
}

libvgcode::Mat4x4 to_mat(JNIEnv *env, jfloatArray a)
{
    libvgcode::Mat4x4 m{};
    env->GetFloatArrayRegion(a, 0, 16, m.data());
    return m;
}

// libvgcode's colours are 0-255 bytes (Color, and ColorWithAlpha for filaments, whose alpha is left out).
template<size_t N> std::string hex(const std::array<uint8_t, N> &c)
{
    char buf[8];
    std::snprintf(buf, sizeof(buf), "#%02X%02X%02X", c[0], c[1], c[2]);
    return buf;
}
// Grams of filament [e] (0-based) the G-code uses, as Orca's legend: its volume (mm³) times its density (g/cm³).
double filament_grams(size_t e)
{
    const auto &v = g_result->print_statistics.total_volumes_per_extruder;
    const auto it = v.find(e);
    const auto &d = g_result->filament_densities;
    return it == v.end() || e >= d.size() ? 0. : it->second * d[e] * 0.001;
}

double total_grams()
{
    double g = 0.;
    for (const auto &[e, volume] : g_result->print_statistics.total_volumes_per_extruder)
        g += filament_grams(e);
    return g;
}
} // namespace

void preview_set_result(std::shared_ptr<Slic3r::GCodeProcessorResult> result, std::vector<std::string> filament_colors,
                        std::vector<Slic3r::CustomGCode::Item> ticks)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    g_result = std::move(result);
    g_colors = std::move(filament_colors);
    g_ticks = ticks.empty() && g_result ? g_result->custom_gcode_per_print_z : std::move(ticks);
    g_pending = true;
    g_pending_move = -1;
}

// Preview.kt numbers the colour schemes (VIEW_ICONS) and Show options (PREVIEW_OPTIONS) by these enums:
// if libvgcode renumbers them, the build stops here instead of the menus picking the wrong entry.
static_assert(int(libvgcode::EViewType::FeatureType) == 1 && int(libvgcode::EViewType::Temperature) == 12 &&
              int(libvgcode::EViewType::PressureAdvance) == 13 && int(libvgcode::EViewType::Jerk) == 15,
              "libvgcode::EViewType changed: update Preview.kt");
static_assert(int(libvgcode::EOptionType::Travels) == 0 && int(libvgcode::EOptionType::Wipes) == 1 &&
              int(libvgcode::EOptionType::Retractions) == 2 && int(libvgcode::EOptionType::Seams) == 4 &&
              int(libvgcode::EOptionType::CustomGCodes) == 8,
              "libvgcode::EOptionType changed: update Preview.kt PREVIEW_OPTIONS");

extern "C" {

// A new GL context: the old viewer's GL objects are gone with the old one.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewSurfaceCreated(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    // shortcut: leaks the old viewer's CPU copy (its destructor would delete GL names that now belong to the new context);
    // fine for rare context losses, upgrade if Android starts recreating contexts often.
    (void) g_viewer.release();
    g_loaded = false;
    g_pending = g_result != nullptr;
}

// Draws the toolpaths with the app camera's column-major view and projection matrices. GL thread.
// [stride]: runs of this many segments of a path drawn as one, 1 draws all (Viewer::set_segment_stride, OrcaDroid's libvgcode patch).
// Returns how many segments the view shows, before the stride.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_previewRender(JNIEnv *env, jclass, jfloatArray view, jfloatArray projection, jint stride)
{
    jint shown = 0;
    {
        using namespace Slic3r;
        std::lock_guard<std::mutex> lock(g_mutex);
        const AppConfig &cfg = GUI::gl_app_config();
        Graphics &g = g_graphics;
        g.realistic = GUI::realistic_view(true);
        g.gloss = cfg.get_bool(SETTING_OPENGL_REALISTIC_GLOSS);
        g.ssao = cfg.get_bool(SETTING_OPENGL_PHONG_SSAO);
        g.shadows = GUI::shadow_mode();
        g.dim = cfg.get_bool("preview_dim_previous_layers");
        g.brightness = std::clamp(std::atoi(cfg.get("preview_dim_previous_layers_brightness").c_str()), 0, 99);
        g.translucent = cfg.get_bool("preview_translucent_filaments");
        g.default_view = cfg.get("preview_default_view_type");
        g.last_view = cfg.get("preview_last_view_type");
        g.bed.reset();
        if (g.realistic && g.shadows != GUI::ShadowMode::Off) {
            GUI::PartPlate &plate = *GUI::wxGetApp().plater()->get_partplate_list().get_selected_plate();
            g.bed.emplace(plate.shape, GUI::gl_printer_config().opt_float("printable_height"), std::vector<std::vector<Vec2d>>{}, std::vector<double>{});
        }
    }
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    try {
        ensure_loaded();
        if (g_loaded && g_pending_move >= 0) {
            // A drag sends more values than frames: rebuild once, for the last (each rebuild walks every move).
            const auto &enabled = g_viewer->get_view_enabled_range();
            using V = libvgcode::Interval::value_type;
            g_viewer->set_view_visible_range(enabled[0], std::clamp(V(g_pending_move), enabled[0], enabled[1]));
        }
        g_pending_move = -1;
        if (g_loaded) {
            using namespace Slic3r;
            const Graphics &g = g_graphics;
            const libvgcode::Mat4x4 vm = to_mat(env, view), pm = to_mat(env, projection);
            const Transform3d view_t = to_transform(vm), proj_t = to_transform(pm);
            g_viewer->set_dim_previous_layers(g.dim);
            g_viewer->set_dim_previous_layers_brightness(0.01f * float(g.brightness));
            g_viewer->set_translucent_filaments(g.translucent);
            // GLCanvas3D::_render_shadows with the toolpaths as casters, up to the highest layer shown.
            bool shadows = false;
            if (g.bed) {
                const libvgcode::AABox box = g_viewer->get_extrusion_bounding_box();
                BoundingBoxf3 casters;
                if (box[0][0] <= box[1][0] && box[0][1] <= box[1][1] && box[0][2] <= box[1][2]) {
                    casters.merge(Vec3d(box[0][0], box[0][1], box[0][2]));
                    casters.merge(Vec3d(box[1][0], box[1][1], box[1][2]));
                    const auto &range = g_viewer->get_layers_view_range();
                    float max_z = 0.f;
                    for (uint32_t i = range[0]; i <= range[1] && i < g_viewer->get_layers_count(); ++i)
                        max_z = std::max(max_z, g_viewer->get_layer_z(i));
                    casters.max.z() = std::max(casters.min.z(), std::min(casters.max.z(), double(max_z)));
                }
                shadows = GUI::build_shadow_map(casters, g.bed->bounding_volume(), view_t, g.shadows,
                    [](const Transform3d &light_view, const Transform3d &light_proj, const Vec3d &eye) {
                        g_viewer->render_shadow_casters(to_mat(light_view), to_mat(light_proj),
                                                        { float(eye.x()), float(eye.y()), float(eye.z()) });
                    });
                if (shadows)
                    GUI::render_plate_shadow(*g.bed, view_t, proj_t);
            }
            // GLCanvas3D::_render_gcode.
            if (shadows) {
                GUI::bind_shadow_map(true);
                g_viewer->set_shadow_map(4, to_mat(GUI::shadow_light_vp()), 0.35f, 1.0f / 2048.0f);
            } else
                g_viewer->set_shadow_map(4, to_mat(Transform3d::Identity()), 0.0f, 0.0f);
            const bool lossy_passes = g.realistic && (g.shadows != GUI::ShadowMode::Off || g.ssao);
            g_viewer->set_tone(lossy_passes ? 1.1f : 1.0f, 1.15f);
            const Vec3d light = GUI::static_light_dir_eye(view_t, true).value_or(Vec3d(-0.4574957, 0.4574957, 0.7624929));
            g_viewer->set_light_top_dir({ float(light.x()), float(light.y()), float(light.z()) });
            g_viewer->set_gloss(g.realistic && g.gloss);
            g_viewer->set_segment_stride(size_t(std::max(1, int(stride))));
            g_viewer->render(vm, pm);
            if (shadows)
                GUI::bind_shadow_map(false);
            if (g_viewer->has_translucent_toolpaths())
                g_viewer->render_translucent(vm, pm);
            shown = jint(g_viewer->get_enabled_segments_count());
        }
        g_error.clear();
    } catch (const std::exception &e) {
        if (g_error != e.what())
            BOOST_LOG_TRIVIAL(error) << "Preview: " << e.what();
        g_error = e.what();
        g_pending = false;
    }
    return shown;
}

// "layers\tlow\thigh\tmoves first\tmoves last\tmove shown\tview type\testimated seconds\tgrams\terror"; layers 0 when nothing
// is loaded.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_previewState(JNIEnv *env, jclass)
{
    static std::string last = "0\t0\t0\t0\t0\t0\t0\t0\t0\t";
    std::unique_lock<std::mutex> lock(g_preview_mutex, std::try_to_lock);
    if (!lock.owns_lock())
        return env->NewStringUTF(last.c_str());
    std::ostringstream ss;
    if (g_viewer && g_loaded) {
        const auto &layers = g_viewer->get_layers_view_range();
        const auto &enabled = g_viewer->get_view_enabled_range();
        const auto &visible = g_viewer->get_view_visible_range();
        ss << g_viewer->get_layers_count() << '\t' << layers[0] << '\t' << layers[1] << '\t' << enabled[0] << '\t' << enabled[1]
           << '\t' << visible[1] << '\t' << int(g_viewer->get_view_type()) << '\t' << g_viewer->get_estimated_time()
           << '\t' << (g_result ? total_grams() : 0.);
    } else
        ss << "0\t0\t0\t0\t0\t0\t0\t0\t0";
    ss << '\t' << g_error;
    last = ss.str();
    return env->NewStringUTF(last.c_str());
}

// The setters below upload GL data in libvgcode: call them on the GL thread.

// Shows layers low..high (0-based, inclusive), like Orca's vertical slider.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewSetLayers(JNIEnv *, jclass, jint low, jint high)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    if (g_viewer && g_loaded && g_viewer->get_layers_count() > 0) {
        const auto last = uint32_t(g_viewer->get_layers_count() - 1);
        const auto lo = std::min(uint32_t(std::max(low, 0)), last);
        g_viewer->set_layers_view_range(lo, std::clamp(uint32_t(std::max(high, 0)), lo, last));
        g_pending_move = -1; // a new layer range shows its top layer's moves in full
    }
}

// Shows the top layer's moves up to vertex id last (between the "moves first/last" of previewState), like Orca's
// horizontal slider.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewSetMove(JNIEnv *, jclass, jint last)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    g_pending_move = std::max(last, 0);
}

// Colour scheme: libvgcode::EViewType (feature type, height, width, speed, ...).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewSetViewType(JNIEnv *, jclass, jint type)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    if (g_viewer && type >= 0 && type < int(libvgcode::EViewType::COUNT))
        g_viewer->set_view_type(libvgcode::EViewType(type));
}

// Every layer's height in mm, bottom first (empty until a slice is shown).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_previewLayerZs(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> cache(g_cache_mutex);
    jfloatArray arr = env->NewFloatArray(jsize(g_layer_z.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(g_layer_z.size()), g_layer_z.data());
    return arr;
}

// Height of layer i in mm.
JNIEXPORT jfloat JNICALL Java_app_orcadroid_Native_previewLayerZ(JNIEnv *, jclass, jint layer)
{
    std::lock_guard<std::mutex> cache(g_cache_mutex);
    return layer >= 0 && size_t(layer) < g_layer_z.size() ? g_layer_z[size_t(layer)] : 0.f;
}

// Orca's legend: a click on a feature type hides or shows it (GL thread).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewToggleRole(JNIEnv *, jclass, jint role)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    if (g_viewer && g_loaded && role >= 0 && role < int(libvgcode::EGCodeExtrusionRole::COUNT))
        g_viewer->toggle_extrusion_role_visibility(libvgcode::EGCodeExtrusionRole(role));
}

// Orca's legend options (travel, wipe, retractions, unretractions, seams, tool/colour changes, pauses, custom G-code):
// one '1' or '0' per libvgcode::EOptionType up to CustomGCodes.
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_previewOptions(JNIEnv *env, jclass)
{
    static std::string last;
    std::unique_lock<std::mutex> lock(g_preview_mutex, std::try_to_lock);
    if (!lock.owns_lock())
        return env->NewStringUTF(last.c_str());
    std::string s;
    for (int i = 0; i <= int(libvgcode::EOptionType::CustomGCodes); ++i)
        s += g_viewer && g_viewer->is_option_visible(libvgcode::EOptionType(i)) ? '1' : '0';
    last = s;
    return env->NewStringUTF(s.c_str());
}

// GL thread.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_previewToggleOption(JNIEnv *, jclass, jint option)
{
    std::lock_guard<std::mutex> lock(g_preview_mutex);
    if (g_viewer && option >= 0 && option <= int(libvgcode::EOptionType::CustomGCodes))
        g_viewer->toggle_option_visibility(libvgcode::EOptionType(option));
}

// Legend for the current colour scheme: "label\t#RRGGBB\tseconds\trole\tvisible\tgrams\tpercent" per feature type (Orca's
// used_filaments_per_role) then "Travel\t#RRGGBB\tseconds\to0\tvisible\t\tpercent\tdistance", "Filament N\t#RRGGBB\t\t\t\tgrams" per used filament in the filament scheme, or
// "value\t#RRGGBB\t" per step of a value range (height, speed, ...).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_previewLegend(JNIEnv *env, jclass)
{
    static std::vector<std::string> last;
    std::unique_lock<std::mutex> lock(g_preview_mutex, std::try_to_lock);
    std::vector<std::string> rows;
    if (!lock.owns_lock())
        rows = last;
    else if (g_viewer && g_loaded) {
        if (g_viewer->get_view_type() == libvgcode::EViewType::FeatureType) {
            // GCodeViewer::render_legend: each type's share of the total time ("0", "<0.1", "12.3").
            const float mode_time = g_result ? g_result->print_statistics.modes[0].time : 0.f;
            const float total = mode_time > 0.f ? mode_time : g_viewer->get_estimated_time();
            auto percent = [total](float time) {
                char buf[16];
                const float p = total > 0.f ? time / total : 0.f;
                if (p == 0.f) return std::string("0");
                p > 0.001f ? std::snprintf(buf, sizeof(buf), "%.1f", p * 100.f) : std::snprintf(buf, sizeof(buf), "<0.1");
                return std::string(buf);
            };
            for (libvgcode::EGCodeExtrusionRole role : g_viewer->get_extrusion_roles()) {
                const std::string name = Slic3r::ExtrusionEntity::role_to_string(libvgcode::convert(role));
                const float time = g_viewer->get_extrusion_role_estimated_time(role);
                rows.push_back(name + '\t' + hex(g_viewer->get_extrusion_role_color(role)) + '\t' + std::to_string(int(time)) + '\t' +
                               std::to_string(int(role)) + '\t' + (g_viewer->is_extrusion_role_visible(role) ? "1" : "0") + '\t');
                if (g_result) {
                    const auto &used = g_result->print_statistics.used_filaments_per_role;
                    const auto it = used.find(libvgcode::convert(role));
                    rows.back() += std::to_string(it == used.end() ? 0. : it->second.second);
                }
                rows.back() += '\t' + percent(time);
            }
            // Orca's Travel row: time, share and distance; a tap shows or hides travel moves (role "o0", the option).
            const float travel = g_viewer->get_travels_estimated_time();
            // shortcut: the distance only; Orca also shows the move count, which widens the column past the weights'.
            char usage[32] = "";
            if (g_result) {
                const float mm = g_result->print_statistics.total_travel_distance;
                mm < 1000.f ? std::snprintf(usage, sizeof(usage), "%.0fmm", mm) : std::snprintf(usage, sizeof(usage), "%.2fm", mm / 1000.f);
            }
            rows.push_back(std::string("Travel\t") + hex(g_viewer->get_option_color(libvgcode::EOptionType::Travels)) + '\t' +
                           (travel > 0.f ? std::to_string(int(travel)) : "") + "\to0\t" +
                           (g_viewer->is_option_visible(libvgcode::EOptionType::Travels) ? "1" : "0") + "\t\t" + percent(travel) + '\t' + usage);
        } else if (g_viewer->get_view_type() == libvgcode::EViewType::ColorPrint && g_result) {
            // GCodeViewer::render_legend's Filament columns: Model, Support, Flushed, Tower (each shown when any filament
            // uses it) and Total (when more than Model shows); a row per used filament, and a Total row for several.
            // Header "\x02" + names; rows "\x03" + label, colour, then a "metres|grams" cell per column.
            const auto &ps = g_result->print_statistics;
            const std::map<size_t, double> *kinds[] = {&ps.model_volumes_per_extruder, &ps.support_volumes_per_extruder,
                                                       &ps.flush_per_filament, &ps.wipe_tower_volumes_per_extruder};
            const char *names[] = {"Model", "Support", "Flushed", "Tower"};
            const auto &ids = g_viewer->get_used_extruders_ids();
            std::vector<int> shown;
            for (int k = 0; k < 4; ++k)
                for (uint8_t e : ids)
                    if (kinds[k]->count(e)) { shown.push_back(k); break; }
            const bool total = shown.size() > 1 || (shown.size() == 1 && shown[0] != 0);
            std::string header = "\x02" "Filament"; // split: "\x02F" would be one hex escape
            for (int k : shown) header += std::string("\t") + names[k];
            if (total) header += "\tTotal";
            rows.push_back(header);
            auto used = [&](double volume, size_t e) { // get_used_filament_from_volume: metres, grams
                const double d = e < g_result->filament_diameters.size() ? g_result->filament_diameters[e] : 1.75;
                const double rho = e < g_result->filament_densities.size() ? g_result->filament_densities[e] : 0.;
                return std::pair<double, double>{0.001 * volume / (M_PI * 0.25 * d * d), volume * rho * 0.001};
            };
            auto cell = [](std::pair<double, double> v) { return '\t' + std::to_string(v.first) + '|' + std::to_string(v.second); };
            std::vector<std::pair<double, double>> sums(shown.size() + 1);
            const auto &tools = g_viewer->get_tool_colors();
            for (uint8_t e : ids) {
                std::string row = "\x03" + std::to_string(e + 1) + '\t' + (e < tools.size() ? hex(tools[e]) : hex(libvgcode::DUMMY_COLOR));
                std::pair<double, double> sum{0., 0.};
                for (size_t c = 0; c < shown.size(); ++c) {
                    const auto it = kinds[shown[c]]->find(e);
                    const auto v = it == kinds[shown[c]]->end() ? std::pair<double, double>{0., 0.} : used(it->second, e);
                    row += cell(v);
                    sum.first += v.first; sum.second += v.second;
                    sums[c].first += v.first; sums[c].second += v.second;
                }
                if (total) row += cell(sum);
                sums.back().first += sum.first; sums.back().second += sum.second;
                rows.push_back(row);
            }
            if (ids.size() > 1) {
                std::string row = "\x03Total\t";
                for (size_t c = 0; c < shown.size(); ++c) row += cell(sums[c]);
                if (total) row += cell(sums.back());
                rows.push_back(row);
            }
        } else {
            // GCodeViewer::render_legend: the scheme's title (a row marked "\x01"), then the range from the top value down,
            // each with its palette colour and the scheme's decimals.
            using V = libvgcode::EViewType;
            const V type = g_viewer->get_view_type();
            const char *title = "";
            unsigned decimals = 2;
            switch (type) {
            case V::Height: title = "Layer height (mm)"; break;
            case V::Width: title = "Line width (mm)"; break;
            case V::Speed: title = "Speed (mm/s)"; decimals = 0; break;
            case V::ActualSpeed: title = "Actual Speed (mm/s)"; decimals = 0; break;
            case V::Acceleration: title = "Acceleration (mm/s²)"; decimals = 0; break;
            case V::Jerk: title = "Jerk (mm/s)"; decimals = 1; break;
            case V::FanSpeed: title = "Fan speed (%)"; decimals = 0; break;
            case V::Temperature: title = "Temperature (℃)"; decimals = 0; break;
            case V::PressureAdvance: title = "Pressure Advance"; decimals = 3; break;
            case V::VolumetricFlowRate: title = "Volumetric flow rate (mm³/s)"; break;
            case V::ActualVolumetricFlowRate: title = "Actual volumetric flow rate (mm³/s)"; break;
            case V::LayerTimeLinear: title = "Layer Time"; decimals = 1; break; // Orca passes true: one decimal
            case V::LayerTimeLogarithmic: title = "Layer Time (log)"; decimals = 1; break;
            default: break;
            }
            if (*title)
                rows.push_back(std::string("\x01") + title + '\t');
            const libvgcode::ColorRange &range = g_viewer->get_color_range(type);
            const std::vector<float> values = range.get_values();
            const auto &palette = range.get_palette();
            auto item = [&](size_t i, float v) {
                char buf[32];
                std::snprintf(buf, sizeof(buf), "%.*f", int(decimals), v);
                rows.push_back(std::string(buf) + '\t' + hex(palette[i]) + '\t');
            };
            if (values.size() == 1)
                item(0, values.front());
            else if (values.size() == 2) {
                item(palette.size() - 1, values.back());
                item(0, values.front());
            } else
                for (size_t i = std::min(palette.size(), values.size()); i-- > 0;)
                    item(i, values[i]);
        }
    }
    if (lock.owns_lock())
        last = rows;
    jobjectArray arr = env->NewObjectArray(jsize(rows.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t i = 0; i < rows.size(); ++i) {
        jstring s = env->NewStringUTF(rows[i].c_str());
        env->SetObjectArrayElement(arr, jsize(i), s);
        env->DeleteLocalRef(s);
    }
    return arr;
}

} // extern "C"
