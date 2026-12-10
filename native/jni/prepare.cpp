// Prepare's objects through Orca's own GL layer: the model's volumes as GLVolumes in Orca's gouraud shader, loaded,
// coloured and drawn as GLCanvas3D does (reload_scene, update_volumes_colors_by_extruder, _render_objects): filament
// colours, the selection brightened, modifiers translucent, parts outside the plate darker, sinking contours; and under
// them the printer's bed model and the world axes (Bed3D). The app keeps the camera, touch input, the plate's grid and
// texture, the prime tower, gizmos and mesh previews (ModelRenderer.kt).
#include "orcajni.hpp"
#include "gl_shim.hpp"
#include "realistic.hpp"

#include <android/log.h>
#include <cfloat>
#include <optional>
#include <glad/gles2.h>

#include "3DScene.hpp"
#include "Camera.hpp"
#include "GLModel.hpp"
#include "GLShadersManager.hpp"
#include "GUI_App.hpp"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/BuildVolume.hpp"
#include "libslic3r/PresetBundle.hpp"

#include <boost/algorithm/string/predicate.hpp>
#include <boost/filesystem/operations.hpp>

using namespace Slic3r;

namespace {
GLVolumeCollection g_volumes;
bool g_shaders_loaded = false;
// What the volumes were loaded from: the model's change state, its object count and the filament colours.
long g_loaded_generation = -1;
size_t g_loaded_objects = 0;
std::vector<std::string> g_loaded_colours;
// The printer's bed model (Bed3D::m_model).
GUI::GLModel g_bed;
// What bed_model_file() was last asked for (preset, custom model, bed shape), and what it found then ("" for none, or a
// model that failed to load).
std::string g_bed_key;
std::string g_bed_file;

// Bed3D::set_shape's model file: the printer's bed_custom_model, else (Bed3D::detect_type) the first preset up its
// parents with the same printable area that names a model. "" for none. Caller holds g_mutex.
std::string bed_model_file()
{
    const PresetCollection& printers = g_bundle->printers;
    const DynamicPrintConfig& edited = printers.get_edited_preset().config;
    std::string out = edited.opt_string("bed_custom_model");
    const auto* area = edited.option<ConfigOptionPoints>("printable_area");
    for (const Preset* p = &printers.get_selected_preset(); out.empty() && p != nullptr && area; p = printers.get_preset_parent(*p)) {
        const auto* own = p->config.option<ConfigOptionPoints>("printable_area");
        if (own == nullptr || own->values != area->values)
            continue;
        if (p->is_system)
            out = PresetUtils::system_printer_bed_model(*p);
        else if (p->config.has("printer_model") && !p->config.opt_string("printer_model").empty())
            out = g_bundle->get_stl_model_for_printer_model(p->config.opt_string("printer_model"));
    }
    boost::system::error_code ec;
    return boost::algorithm::iends_with(out, ".stl") && boost::filesystem::exists(out, ec) ? out : std::string();
}

// Bed3D::Axes::render: the world axes from the origin, cylinders a tenth of the plate's longer side long, in the flat
// shader (Orca shows them unless show_axes is turned off).
GUI::GLModel g_axis;
float g_axis_length = 0.0f;
void render_axes(const BuildVolume& build_volume, const Transform3d& view, const Transform3d& projection)
{
    GLShaderProgram* shader = GUI::gl_shaders().get_shader("flat");
    if (shader == nullptr || !build_volume.valid())
        return;
    const float length = 0.1f * float(build_volume.bounding_volume().max_size());
    if (length != g_axis_length) {
        g_axis.reset();
        g_axis.init_from(GUI::smooth_cylinder(16, length / 75.f, length));
        g_axis_length = length;
    }
    shader->start_using();
    shader->set_uniform("projection_matrix", projection);
    const Vec3d origin(0.0, 0.0, -0.04); // GROUND_Z
    const std::pair<ColorRGBA, Vec3d> axes[] = { { ColorRGBA::X(), { 0.0, 0.5 * M_PI, 0.0 } },
                                                 { ColorRGBA::Y(), { -0.5 * M_PI, 0.0, 0.0 } },
                                                 { ColorRGBA::Z(), Vec3d::Zero() } };
    for (const auto& [colour, rotation] : axes) {
        g_axis.set_color(colour);
        shader->set_uniform("view_model_matrix", view * Geometry::assemble_transform(origin, rotation));
        g_axis.render();
    }
    shader->stop_using();
}

// Bed3D::render_model: the bed model under the plate (its centre under the plate's, 0.45 mm down), in the hotbed shader.
void render_bed_model(const BuildVolume& build_volume, const Transform3d& view, const Transform3d& projection, bool dark)
{
    if (!g_bundle)
        return;
    // Looked up, and loaded, again only when what decides it changes (the preset, its custom model or its bed shape).
    const Preset& printer = g_bundle->printers.get_edited_preset();
    const std::string key = printer.name + '\n' + printer.config.opt_serialize("bed_custom_model") + '\n' +
                            printer.config.opt_serialize("printable_area");
    if (key != g_bed_key) {
        g_bed_key = key;
        g_bed_file = bed_model_file();
        g_bed.reset();
        if (!g_bed_file.empty() && !g_bed.init_from_file(g_bed_file))
            g_bed_file.clear();
    }
    GLShaderProgram* shader = GUI::gl_shaders().get_shader("hotbed");
    if (g_bed_file.empty() || shader == nullptr)
        return;
    // Bed3D::DEFAULT_MODEL_COLOR_DARK / DEFAULT_MODEL_COLOR, by the app's theme as Orca's m_is_dark
    g_bed.set_color(dark ? ColorRGBA{ 0.255f, 0.255f, 0.283f, 1.0f } : ColorRGBA{ 0.3255f, 0.337f, 0.337f, 1.0f });
    Vec3d offset = build_volume.bounding_volume().center();
    offset.z() = -0.41 - 0.04; // GROUND_Z
    // Bed3D::update_model_offset: Bambu's bed models (bbl-3dp-*.stl) have their origin at the bed's front left corner,
    // not its centre: shifted back by half the bed shape's third point.
    if (g_bed_file.find("bbl-3dp-") != std::string::npos)
        if (const auto* area = GUI::gl_printer_config().option<ConfigOptionPoints>("printable_area"); area && area->values.size() > 2)
            offset -= Vec3d(area->values[2].x() / 2.0, area->values[2].y() / 2.0, 0.0);
    const Transform3d model = Geometry::assemble_transform(offset);
    shader->start_using();
    shader->set_uniform("emission_factor", 0.0f);
    shader->set_uniform("volume_world_matrix", model);
    shader->set_uniform("view_model_matrix", view * model);
    shader->set_uniform("projection_matrix", projection);
    shader->set_uniform("view_normal_matrix", Matrix3d(view.matrix().block(0, 0, 3, 3) * model.matrix().block(0, 0, 3, 3).inverse().transpose()));
    shader->set_uniform("print_volume.type", -1); // no extruder areas
    g_bed.render();
    shader->stop_using();
}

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

// Orca's shaders (resources/shaders/ES), loaded once per GL context as GUI_App's OpenGLManager does. Caller holds g_mutex.
void load_shaders()
{
    if (g_shaders_loaded)
        return;
    g_shaders_loaded = true;
    // shortcut: Orca's ES set lacks wireframe and dashed_lines (only used by its wireframe and edge views): reported, not
    // fatal. So there's no simplify wireframe view and gizmo lines are solid, not dashed; porting the two shaders to ES
    // (no geometry shader there) would bring them back.
    const auto [ok, error] = GUI::gl_shaders().init();
    if (!ok)
        __android_log_print(ANDROID_LOG_WARN, "orcadroid", "Orca shaders not loaded: %s", error.c_str());
    // The app draws its own buffers with these (Native.shaderProgram), at fixed attribute slots: bound and relinked
    // before Orca has looked any location up (GLShaderProgram caches them on first use).
    for (const char* name : { "gouraud", "gouraud_light", "flat", "printbed", "thumbnail" })
        if (GLShaderProgram* shader = GUI::gl_shaders().get_shader(name)) {
            glsafe(::glBindAttribLocation(shader->get_id(), 0, "v_position"));
            glsafe(::glBindAttribLocation(shader->get_id(), 1, "v_normal"));
            glsafe(::glBindAttribLocation(shader->get_id(), 2, "v_tex_coord"));
            glsafe(::glLinkProgram(shader->get_id()));
        }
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
    g_bed.reset();
    g_bed_key.clear();
    g_axis.reset();
    g_axis_length = 0.0f;
    GUI::gl_shaders().shutdown();
    g_shaders_loaded = false;
    g_loaded_generation = -1;
    GUI::reset_shadow_map();
}

// Sets one of Orca's app config keys that its GL code reads (realistic view, smooth normals, the preview's options).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_appConfigSet(JNIEnv* env, jclass, jstring key, jstring value)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string k = to_string(env, key), v = to_string(env, value);
    if (GUI::gl_app_config().get(k) == v)
        return;
    GUI::gl_app_config().set(k, v);
    // GLModel::init_from reads it as the volumes load: "Requires manual scene reload" in Orca, here at the next frame.
    if (k == SETTING_OPENGL_PHONG_SMOOTH_NORMALS)
        g_loaded_generation = -1;
}

// GLCanvas3D::_render_bed: the printer's bed model and the axes, before the plate (grid, logo) goes over them: a bed
// model's top can stand above z = 0 (Qidi's 0.35 mm). From [view] and [projection] (column-major).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_prepareBed(JNIEnv* env, jclass, jfloatArray view, jfloatArray projection, jboolean dark,
                                                              jboolean bottom)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    load_shaders();
    float v[16], p[16];
    env->GetFloatArrayRegion(view, 0, 16, v);
    env->GetFloatArrayRegion(projection, 0, 16, p);
    const Transform3d vm = to_transform(v), pm = to_transform(p);
    GUI::PartPlate& plate = *GUI::wxGetApp().plater()->get_partplate_list().get_selected_plate();
    const BuildVolume build_volume(plate.shape, GUI::gl_printer_config().opt_float("printable_height"), {}, {});
    glsafe(::glEnable(GL_DEPTH_TEST));
    render_axes(build_volume, vm, pm);
    if (!bottom) // Bed3D::render_system: from below the bed (!is_looking_downward) the model is not drawn
        render_bed_model(build_volume, vm, pm, dark);
}

// Draws the objects from [view] and [projection] (column-major). [states]: each object's instance 0 matrix as the
// app shows it (16 floats each, ahead of the model while dragged); [flags]: per object, 1 selected, 2 instance 0 drawn
// by the app instead (a mesh preview); [cut]: the cut gizmo's plane on the selection (normal x, y, z, offset) or null.
// Before a printer is chosen, on Orca's default bed. False when Orca's shaders could not be loaded.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_prepareRender(JNIEnv* env, jclass, jfloatArray view, jfloatArray projection,
                                                                  jfloatArray states, jintArray flags, jfloatArray cut, jboolean dark)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    load_shaders();
    // GLCanvas3D::_render_objects: Orca's phong shader in realistic view with Phong shading on, else gouraud.
    const AppConfig& cfg = GUI::gl_app_config();
    const bool realistic = GUI::realistic_view(false);
    GLShaderProgram* shader = realistic && cfg.get_bool(SETTING_OPENGL_REALISTIC_PHONG) ? GUI::gl_shaders().get_shader("phong") : nullptr;
    if (shader == nullptr)
        shader = GUI::gl_shaders().get_shader("gouraud");
    if (shader == nullptr)
        return false;

    // The project's filament colours (Orca's default one before a printer is chosen).
    const auto* colours = GUI::wxGetApp().preset_bundle->project_config.option<ConfigOptionStrings>("filament_colour");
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
        volume->is_active = shown && !((f[obj] & 2) && volume->instance_idx() == 0);
        if (shown && volume->instance_idx() == 0 && 16 * (obj + 1) <= s.size())
            volume->set_instance_transformation(Geometry::Transformation(to_transform(&s[16 * obj])));
    }

    // GLCanvas3D::_render_objects: the current plate's volume, nothing clipped, outside state checked.
    const double height = GUI::gl_printer_config().opt_float("printable_height");
    GUI::PartPlate& plate = *GUI::wxGetApp().plater()->get_partplate_list().get_selected_plate();
    const BuildVolume build_volume(plate.shape, height, {}, {});
    const auto bed = build_volume.bounding_volume().inflated(BuildVolume::SceneEpsilon);
    g_volumes.set_print_volume({ 0, { float(bed.min.x()), float(bed.min.y()), float(bed.max.x()), float(bed.max.y()) },
                                 { 0.0f, float(height) } });
    g_volumes.set_z_range(-FLT_MAX, FLT_MAX);
    g_volumes.set_clipping_plane({ 0.0, 0.0, 1.0, DBL_MAX });
    g_volumes.set_show_sinking_contours(true);
    g_volumes.check_outside_state(build_volume, nullptr, nullptr);

    const Transform3d& vm = camera.view;
    const Transform3d& pm = camera.projection;
    // GLCanvas3D::_render_shadows: the printable objects cast onto the plate, each other and themselves.
    bool shadows = false;
    if (realistic) {
        BoundingBoxf3 casters;
        for (const GLVolume* volume : g_volumes.volumes)
            if (volume->is_active && volume->printable && !volume->is_modifier && !volume->is_wipe_tower)
                casters.merge(volume->transformed_bounding_box());
        GLShaderProgram* flat_clip = GUI::gl_shaders().get_shader("flat_clip");
        shadows = flat_clip != nullptr && GUI::build_shadow_map(casters, build_volume.bounding_volume(), vm, GUI::shadow_mode(),
            [&](const Transform3d& light_view, const Transform3d& light_proj, const Vec3d&) {
                flat_clip->start_using();
                flat_clip->set_uniform("projection_matrix", light_proj);
                flat_clip->set_uniform("clipping_plane", std::array<double, 4>{ 0.0, 0.0, 1.0, DBL_MAX });
                flat_clip->set_uniform("z_range", std::array<float, 2>{ -FLT_MAX, FLT_MAX });
                for (GLVolume* volume : g_volumes.volumes) {
                    if (!volume->is_active || !volume->printable || volume->is_modifier || volume->is_wipe_tower)
                        continue;
                    const Transform3d world = volume->world_matrix();
                    flat_clip->set_uniform("volume_world_matrix", world);
                    flat_clip->set_uniform("view_model_matrix", light_view * world);
                    volume->model.render(flat_clip);
                }
                flat_clip->stop_using();
            });
        if (shadows)
            GUI::render_plate_shadow(build_volume, vm, pm);
    }

    glsafe(::glEnable(GL_DEPTH_TEST));
    shader->start_using();
    shader->set_uniform("enable_ssao", cfg.get_bool(SETTING_OPENGL_PHONG_SSAO));
    shader->set_uniform("lighting_model", 0);
    shader->set_uniform("translucent_gloss", realistic);
    if (shadows)
        GUI::bind_shadow_map(true);
    GUI::set_shadow_uniforms(*shader, shadows);
    const std::optional<Vec3d> static_light = GUI::static_light_dir_eye(vm, false);
    shader->set_uniform("use_static_light", static_light.has_value());
    if (static_light)
        shader->set_uniform("static_light_dir", *static_light);
    shader->set_uniform("z_far", 10000.0f); // shortcut: phong's outline depth only (no outline on ES): any far plane
    shader->set_uniform("z_near", 1.0f);
    const GUI::Size size;
    const bool cutting = c.size() >= 4;
    auto clipped = [cutting](const GLVolume& volume) { return cutting && volume.selected; };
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
    if (shadows)
        GUI::bind_shadow_map(false);
    // The app's own drawing expects no culling, blending or bound buffers.
    glsafe(::glDisable(GL_CULL_FACE));
    glsafe(::glDisable(GL_BLEND));
    glsafe(::glBindVertexArray(0));
    glsafe(::glBindBuffer(GL_ARRAY_BUFFER, 0));
    glsafe(::glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, 0));
    return true;
}

// The GL program of Orca's shader [name] (one of load_shaders' five), for the app's own drawing; 0 if it did not load.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_shaderProgram(JNIEnv* env, jclass, jstring name)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    load_shaders();
    const GLShaderProgram* shader = GUI::gl_shaders().get_shader(to_string(env, name));
    return shader ? jint(shader->get_id()) : 0;
}

// The shapes of Orca's gizmo handles, from its own builders, as triangles of x y z, normal (the app's vertex layout),
// each in a unit frame: [shape] 1 ring of radius 1 around +Z (smooth_torus), 2 sphere of radius 1 (GLGizmoCut3D's grabber), 3 cone of radius 1 from 0 to 1
// along +Z (GLGizmoCut3D's rotation grabbers), 4 cube of side 1 centred on 0 (GLGizmoBase's grabber).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_gizmoMesh(JNIEnv* env, jclass, jint shape)
{
    std::vector<float> out;
    auto vertex = [&out](const Vec3f& p, const Vec3f& n) { out.insert(out.end(), { p.x(), p.y(), p.z(), n.x(), n.y(), n.z() }); };
    if (shape == 1) {
        const GUI::GLModel::Geometry g = GUI::smooth_torus(64, 8, 1.0f, 0.02f);
        for (size_t i = 0; i < g.indices_count(); ++i) {
            const unsigned int id = g.extract_index(i);
            vertex(g.extract_position_3(id), g.extract_normal_3(id));
        }
    } else {
        indexed_triangle_set its = shape == 2 ? its_make_sphere(1.0, PI / 12.0)
                                 : shape == 3 ? its_make_cone(1.0, 1.0, PI / 12.0)
                                              : its_make_cube(1.0, 1.0, 1.0);
        if (shape == 4)
            for (Vec3f& v : its.vertices)
                v -= Vec3f::Constant(0.5f);
        // Flat shaded, as GLModel::init_from(its).
        for (const stl_triangle_vertex_indices& f : its.indices) {
            const Vec3f &a = its.vertices[f[0]], &b = its.vertices[f[1]], &c = its.vertices[f[2]];
            const Vec3f n = (b - a).cross(c - a).normalized();
            vertex(a, n); vertex(b, n); vertex(c, n);
        }
    }
    jfloatArray result = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(result, 0, jsize(out.size()), out.data());
    return result;
}

} // extern "C"
