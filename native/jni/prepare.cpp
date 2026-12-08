// Prepare's objects through Orca's own GL layer: the model's volumes as GLVolumes in Orca's gouraud shader, loaded,
// coloured and drawn as GLCanvas3D does (reload_scene, update_volumes_colors_by_extruder, _render_objects): filament
// colours, the selection brightened, modifiers translucent, parts outside the plate darker, sinking contours. The app
// keeps the camera, touch input, bed, prime tower and gizmos (ModelRenderer.kt).
#include "orcajni.hpp"
#include "gl_shim.hpp"

#include <android/log.h>
#include <glad/gles2.h>

#include "3DScene.hpp"
#include "Camera.hpp"
#include "GLShadersManager.hpp"
#include "GUI_App.hpp"
#include "libslic3r/BuildVolume.hpp"

using namespace Slic3r;

namespace {
GLVolumeCollection g_volumes;
bool g_shaders_loaded = false;
// What the volumes were loaded from: the model's change state, its object count and the filament colours.
long g_loaded_generation = -1;
size_t g_loaded_objects = 0;
std::vector<std::string> g_loaded_colours;

// The model's objects, every instance, as GLCanvas3D::reload_scene; coloured by filament as
// GLVolumeCollection::update_colors_by_extruder. Caller holds g_mutex.
void load_volumes(const std::vector<std::string>& colours)
{
    g_volumes.clear();
    for (size_t i = 0; i < g_model.objects.size(); ++i) {
        const ModelObject& mo = *g_model.objects[i];
        std::vector<int> instances(mo.instances.size());
        std::iota(instances.begin(), instances.end(), 0);
        // No raycaster: the app picks with its own (Native.pick).
        for (int v : g_volumes.load_object(&mo, int(i), instances, "", true, false)) {
            GLVolume& volume = *g_volumes.volumes[v];
            volume.printable = mo.instances[volume.instance_idx()]->printable;
        }
    }
    DynamicPrintConfig config;
    config.set_key_value("filament_colour", new ConfigOptionStrings(colours));
    g_volumes.update_colors_by_extruder(&config);
    auto& rgba = GUI::gl_extruder_colors();
    rgba.assign(colours.size(), ColorRGBA::ORANGE());
    for (size_t i = 0; i < colours.size(); ++i)
        decode_color(colours[i], rgba[i]);
    g_loaded_generation = g_generation;
    g_loaded_objects = g_model.objects.size();
    g_loaded_colours = colours;
}

Transform3d to_transform(const float* m)
{
    Transform3d t;
    for (int k = 0; k < 16; ++k)
        t.matrix()(k % 4, k / 4) = m[k];
    return t;
}
} // namespace

extern "C" {

// A new GL context: the old one's buffers and programs went with it. Call before the app makes any GL object,
// so deleting the stale ids frees nothing of the new context's.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_prepareSurfaceCreated(JNIEnv*, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    gladLoaderLoadGLES2();
    g_volumes.clear();
    GUI::gl_shaders().shutdown();
    g_shaders_loaded = false;
    g_loaded_generation = -1;
}

// Draws the objects from [view] and [projection] (column-major). [states]: each object's instance 0 matrix as the
// app shows it (16 floats each, ahead of the model while dragged); [flags]: per object, 1 selected, 2 drawn by the
// app instead (a mesh preview); [cut]: the cut gizmo's plane on the selection (normal x, y, z,
// offset) or null. False when nothing could be drawn this way (no presets or shaders yet).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_prepareRender(JNIEnv* env, jclass, jfloatArray view, jfloatArray projection,
                                                                  jfloatArray states, jintArray flags, jfloatArray cut)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return false;
    if (!g_shaders_loaded) {
        // Orca's ES set lacks wireframe and dashed_lines (only used by its wireframe and edge views): reported, not fatal.
        const auto [ok, error] = GUI::gl_shaders().init();
        if (!ok)
            __android_log_print(ANDROID_LOG_WARN, "orcadroid", "Orca shaders not loaded: %s", error.c_str());
        g_shaders_loaded = true;
    }
    GLShaderProgram* shader = GUI::gl_shaders().get_shader("gouraud");
    if (shader == nullptr)
        return false;

    const auto* colours = g_bundle->project_config.option<ConfigOptionStrings>("filament_colour");
    const std::vector<std::string> filament_colours = colours ? colours->values : std::vector<std::string>();
    if (g_generation != g_loaded_generation || g_model.objects.size() != g_loaded_objects || filament_colours != g_loaded_colours)
        load_volumes(filament_colours);

    std::vector<float> v(16), p(16);
    env->GetFloatArrayRegion(view, 0, 16, v.data());
    env->GetFloatArrayRegion(projection, 0, 16, p.data());
    GUI::Camera& camera = GUI::gl_camera();
    camera.view = to_transform(v.data());
    camera.projection = to_transform(p.data());
    std::vector<float> s(env->GetArrayLength(states));
    env->GetFloatArrayRegion(states, 0, jsize(s.size()), s.data());
    std::vector<jint> f(env->GetArrayLength(flags));
    env->GetIntArrayRegion(flags, 0, jsize(f.size()), f.data());
    std::vector<float> c(cut ? env->GetArrayLength(cut) : 0);
    if (cut)
        env->GetFloatArrayRegion(cut, 0, jsize(c.size()), c.data());

    // The app's live poses and selection.
    for (GLVolume* volume : g_volumes.volumes) {
        const size_t obj = size_t(volume->object_idx());
        const bool shown = obj < f.size();
        volume->selected = shown && (f[obj] & 1) && volume->instance_idx() == 0;
        volume->is_active = shown && !(f[obj] & 2);
        if (shown && volume->instance_idx() == 0 && 16 * (obj + 1) <= s.size())
            volume->set_instance_transformation(Geometry::Transformation(to_transform(&s[16 * obj])));
    }

    // GLCanvas3D::_render_objects: the current plate's volume, nothing clipped, outside state checked.
    const DynamicPrintConfig& printer = g_bundle->printers.get_edited_preset().config;
    const double height = printer.opt_float("printable_height");
    GUI::PartPlate& plate = *GUI::wxGetApp().plater()->get_partplate_list().get_selected_plate();
    const BuildVolume build_volume(plate.shape, height, {}, {});
    const auto bed = build_volume.bounding_volume().inflated(BuildVolume::SceneEpsilon);
    g_volumes.set_print_volume({ 0, { float(bed.min.x()), float(bed.min.y()), float(bed.max.x()), float(bed.max.y()) },
                                 { 0.0f, float(height) } });
    g_volumes.set_z_range(-FLT_MAX, FLT_MAX);
    g_volumes.set_clipping_plane({ 0.0, 0.0, 1.0, DBL_MAX });
    g_volumes.set_show_sinking_contours(true);
    g_volumes.check_outside_state(build_volume, nullptr, nullptr);

    shader->start_using();
    shader->set_uniform("shadow_intensity", 0.0f);
    shader->set_uniform("use_static_light", false);
    shader->set_uniform("translucent_gloss", false);
    const GUI::Size size;
    const Transform3d& vm = camera.view;
    const Transform3d& pm = camera.projection;
    const bool cutting = c.size() >= 4;
    auto clipped = [cutting](const GLVolume& volume) { return cutting && volume.selected; };
    glsafe(::glEnable(GL_DEPTH_TEST));
    g_volumes.render(GLVolumeCollection::ERenderType::Opaque, true, vm, pm, size,
                     [&](const GLVolume& volume) { return volume.composite_id.volume_id >= 0 && !clipped(volume); });
    if (cutting) {
        // GLGizmoCut3D: the selection coloured by side of the plane, upper cyan, lower magenta.
        g_volumes.set_use_color_clip_plane(true);
        g_volumes.set_color_clip_plane(Vec3d(c[0], c[1], c[2]), c[3]);
        g_volumes.set_color_clip_plane_colors({ ColorRGBA::CYAN(), ColorRGBA::MAGENTA() });
        g_volumes.render(GLVolumeCollection::ERenderType::Opaque, true, vm, pm, size, clipped);
        g_volumes.set_use_color_clip_plane(false);
    }
    g_volumes.render(GLVolumeCollection::ERenderType::Transparent, false, vm, pm, size);
    shader->stop_using();
    // The app's own drawing expects no culling, blending or bound buffers.
    glsafe(::glDisable(GL_CULL_FACE));
    glsafe(::glDisable(GL_BLEND));
    glsafe(::glBindVertexArray(0));
    glsafe(::glBindBuffer(GL_ARRAY_BUFFER, 0));
    glsafe(::glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0));
    return true;
}

} // extern "C"
