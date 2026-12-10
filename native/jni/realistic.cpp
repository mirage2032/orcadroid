// Orca's realistic view settings and shadows, ported from GLCanvas3D (_is_realistic_view_enabled, _shadow_mode,
// _static_light_dir_eye, _render_shadows) for OpenGL ES 3.0. See realistic.hpp.
#include "realistic.hpp"
#include "gl_shim.hpp"

#include <glad/gles2.h>

#include <algorithm>
#include <cfloat>
#include <cmath>
#include <string>

#include "3DScene.hpp"
#include "GLModel.hpp"
#include "GLShader.hpp"
#include "GLShadersManager.hpp"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/BuildVolume.hpp"

namespace Slic3r::GUI {

namespace {
const Vec3d STATIC_LIGHT_DIR = Vec3d(-0.4, -0.6, 1.0).normalized();
const Vec3d ORBIT_LIGHT_EYE = Vec3d(-0.4574957, 0.4574957, 0.7624929).normalized();
const unsigned int MAP_SIZE = 2048;
const float INTENSITY = 0.35f;

GLuint g_texture = 0;
GLuint g_fbo = 0;
Transform3d g_light_vp = Transform3d::Identity();
std::array<float, 4> g_plate_bounds{};
GLModel g_plate_mask;
std::string g_plate_mask_key;
} // namespace

bool realistic_view(bool preview)
{
    const AppConfig& cfg = gl_app_config();
    return cfg.get_bool(SETTING_OPENGL_REALISTIC_MODE) && (!preview || cfg.get_bool(SETTING_OPENGL_REALISTIC_PREVIEW));
}

ShadowMode shadow_mode()
{
    const std::string mode = gl_app_config().get(SETTING_OPENGL_REALISTIC_SHADOWS);
    return mode == "static" ? ShadowMode::Static : mode == "orbit" ? ShadowMode::Orbit : ShadowMode::Off;
}

std::optional<Vec3d> static_light_dir_eye(const Transform3d& view, bool preview)
{
    if (!realistic_view(preview) || shadow_mode() != ShadowMode::Static)
        return std::nullopt;
    return Vec3d((view.matrix().block<3, 3>(0, 0) * STATIC_LIGHT_DIR).normalized());
}

// shortcut: Orca keeps a static light's map until the casters change (_shadow_casters_signature); this redraws it each
// frame, which the app only draws when something changed anyway.
bool build_shadow_map(const BoundingBoxf3& obj_bb, const BoundingBoxf3& plate_bb, const Transform3d& view, ShadowMode mode,
                      const ShadowCasters& draw)
{
    if (!obj_bb.defined || mode == ShadowMode::Off)
        return false;
    const Matrix3d view_rot = view.matrix().block<3, 3>(0, 0);
    const Vec3d dir_to_light = mode == ShadowMode::Static ? STATIC_LIGHT_DIR : Vec3d((view_rot.transpose() * ORBIT_LIGHT_EYE).normalized());

    // Orthographic light-space basis (z points toward the light), fitted to the casters and their shadow on the plate.
    const Vec3d up = std::abs(dir_to_light.z()) > 0.99 ? Vec3d::UnitY() : Vec3d::UnitZ();
    const Vec3d z_axis = dir_to_light;
    const Vec3d x_axis = up.cross(z_axis).normalized();
    const Vec3d y_axis = z_axis.cross(x_axis).normalized();
    const Vec3d ray_dir = -dir_to_light;
    Vec3d lmin(DBL_MAX, DBL_MAX, DBL_MAX), lmax(-DBL_MAX, -DBL_MAX, -DBL_MAX);
    Vec2d reach_min(DBL_MAX, DBL_MAX), reach_max(-DBL_MAX, -DBL_MAX);
    auto enclose = [&](const Vec3d& p) {
        const Vec3d lp(x_axis.dot(p), y_axis.dot(p), z_axis.dot(p));
        lmin = lmin.cwiseMin(lp);
        lmax = lmax.cwiseMax(lp);
        reach_min = reach_min.cwiseMin(Vec2d(p.x(), p.y()));
        reach_max = reach_max.cwiseMax(Vec2d(p.x(), p.y()));
    };
    for (int i = 0; i < 8; ++i) {
        const Vec3d corner((i & 1) ? obj_bb.max.x() : obj_bb.min.x(), (i & 2) ? obj_bb.max.y() : obj_bb.min.y(),
                           (i & 4) ? obj_bb.max.z() : obj_bb.min.z());
        enclose(corner);
        if (ray_dir.z() < -1e-6) {
            Vec3d s = corner + (-corner.z() / ray_dir.z()) * ray_dir;
            s.x() = std::clamp(s.x(), plate_bb.min.x(), plate_bb.max.x());
            s.y() = std::clamp(s.y(), plate_bb.min.y(), plate_bb.max.y());
            s.z() = 0.0;
            enclose(s);
        }
    }
    const double range = lmax.z() - lmin.z();
    const double margin = std::max(1.0, 0.05 * range);
    const Vec3d eye = x_axis * 0.5 * (lmin.x() + lmax.x()) + y_axis * 0.5 * (lmin.y() + lmax.y()) + z_axis * (lmax.z() + margin);
    Matrix4d light_view = Matrix4d::Identity();
    light_view.block<1, 3>(0, 0) = x_axis.transpose();
    light_view.block<1, 3>(1, 0) = y_axis.transpose();
    light_view.block<1, 3>(2, 0) = z_axis.transpose();
    light_view(0, 3) = -x_axis.dot(eye);
    light_view(1, 3) = -y_axis.dot(eye);
    light_view(2, 3) = -z_axis.dot(eye);
    const double halfx = std::max(0.5 * (lmax.x() - lmin.x()), 1.0) * 1.02;
    const double halfy = std::max(0.5 * (lmax.y() - lmin.y()), 1.0) * 1.02;
    const double near_z = margin * 0.5, far_z = range + margin * 1.5;
    Matrix4d light_proj = Matrix4d::Identity();
    light_proj(0, 0) = 1.0 / halfx;
    light_proj(1, 1) = 1.0 / halfy;
    light_proj(2, 2) = -2.0 / (far_z - near_z);
    light_proj(2, 3) = -(far_z + near_z) / (far_z - near_z);
    g_light_vp = Transform3d(light_proj * light_view);
    const double reach_margin = 3.0 * 2.0 * std::max(halfx, halfy) / MAP_SIZE / std::max(0.1, std::abs(dir_to_light.z()));
    g_plate_bounds = { float(reach_min.x() - reach_margin), float(reach_min.y() - reach_margin),
                       float(reach_max.x() + reach_margin), float(reach_max.y() + reach_margin) };

    if (g_texture == 0) {
        // shortcut: ES 3.0 has no GL_CLAMP_TO_BORDER; the map's 2% margin leaves its edge at the cleared depth.
        glsafe(::glGenTextures(1, &g_texture));
        glsafe(::glBindTexture(GL_TEXTURE_2D, g_texture));
        glsafe(::glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_NEAREST));
        glsafe(::glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_NEAREST));
        glsafe(::glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE));
        glsafe(::glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE));
        glsafe(::glTexImage2D(GL_TEXTURE_2D, 0, GL_DEPTH_COMPONENT24, MAP_SIZE, MAP_SIZE, 0, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, nullptr));
        glsafe(::glGenFramebuffers(1, &g_fbo));
        glsafe(::glBindFramebuffer(GL_FRAMEBUFFER, g_fbo));
        glsafe(::glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, g_texture, 0));
        const GLenum none = GL_NONE;
        glsafe(::glDrawBuffers(1, &none));
        glsafe(::glReadBuffer(GL_NONE));
    }
    GLint prev_viewport[4], prev_fbo = 0;
    glsafe(::glGetIntegerv(GL_VIEWPORT, prev_viewport));
    glsafe(::glGetIntegerv(GL_FRAMEBUFFER_BINDING, &prev_fbo));
    glsafe(::glBindFramebuffer(GL_FRAMEBUFFER, g_fbo));
    const bool ok = ::glCheckFramebufferStatus(GL_FRAMEBUFFER) == GL_FRAMEBUFFER_COMPLETE;
    if (ok) {
        glsafe(::glViewport(0, 0, MAP_SIZE, MAP_SIZE));
        glsafe(::glEnable(GL_DEPTH_TEST));
        glsafe(::glDepthMask(GL_TRUE));
        glsafe(::glDepthFunc(GL_LESS));
        glsafe(::glClear(GL_DEPTH_BUFFER_BIT));
        glsafe(::glEnable(GL_POLYGON_OFFSET_FILL));
        glsafe(::glPolygonOffset(4.0f, 4.0f));
        glsafe(::glDisable(GL_CULL_FACE));
        draw(Transform3d(light_view), Transform3d(light_proj), eye);
        glsafe(::glDisable(GL_POLYGON_OFFSET_FILL));
    }
    glsafe(::glBindFramebuffer(GL_FRAMEBUFFER, GLuint(prev_fbo)));
    glsafe(::glViewport(prev_viewport[0], prev_viewport[1], prev_viewport[2], prev_viewport[3]));
    return ok;
}

const Transform3d& shadow_light_vp() { return g_light_vp; }

void set_shadow_uniforms(GLShaderProgram& shader, bool valid)
{
    if (!valid) {
        shader.set_uniform("shadow_intensity", 0.0f);
        return;
    }
    shader.set_uniform("shadow_map", 4);
    shader.set_uniform("shadow_light_vp", g_light_vp);
    shader.set_uniform("shadow_map_texel", 1.0f / float(MAP_SIZE));
    shader.set_uniform("shadow_intensity", INTENSITY);
}

void bind_shadow_map(bool bind)
{
    glsafe(::glActiveTexture(GL_TEXTURE4));
    glsafe(::glBindTexture(GL_TEXTURE_2D, bind ? g_texture : 0));
    glsafe(::glActiveTexture(GL_TEXTURE0));
}

void render_plate_shadow(const BuildVolume& build_volume, const Transform3d& view, const Transform3d& projection)
{
    GLShaderProgram* shader = gl_shaders().get_shader("printbed_shadow");
    if (shader == nullptr || !build_volume.valid())
        return;
    const BoundingBoxf3 bb = build_volume.bounding_volume();
    const bool circle = build_volume.type() == BuildVolume_Type::Circle;
    const std::string key = circle ? "c" + std::to_string(unscaled<double>(build_volume.circle().radius)) + "," +
                                         std::to_string(unscaled<double>(build_volume.circle().center.x())) + "," +
                                         std::to_string(unscaled<double>(build_volume.circle().center.y()))
                                   : "r" + std::to_string(bb.min.x()) + "," + std::to_string(bb.min.y()) + "," +
                                         std::to_string(bb.max.x()) + "," + std::to_string(bb.max.y());
    if (key != g_plate_mask_key) {
        g_plate_mask_key = key;
        g_plate_mask.reset();
        GLModel::Geometry mask;
        mask.format = { GLModel::Geometry::EPrimitiveType::Triangles, GLModel::Geometry::EVertexLayout::P3 };
        if (circle) {
            const Vec2f c = unscaled<float>(build_volume.circle().center);
            const float r = unscaled<float>(build_volume.circle().radius);
            const int segments = 64;
            mask.add_vertex(Vec3f(c.x(), c.y(), 0.0f));
            for (int i = 0; i < segments; ++i) {
                const float a = 2.0f * float(PI) * float(i) / float(segments);
                mask.add_vertex(Vec3f(c.x() + r * std::cos(a), c.y() + r * std::sin(a), 0.0f));
            }
            for (int i = 0; i < segments; ++i)
                mask.add_triangle(0, 1 + i, 1 + (i + 1) % segments);
        } else {
            // shortcut: a custom (polygon) bed is shadowed over its bounding box, as Orca's rectangle.
            mask.add_vertex(Vec3f(float(bb.min.x()), float(bb.min.y()), 0.0f));
            mask.add_vertex(Vec3f(float(bb.max.x()), float(bb.min.y()), 0.0f));
            mask.add_vertex(Vec3f(float(bb.max.x()), float(bb.max.y()), 0.0f));
            mask.add_vertex(Vec3f(float(bb.min.x()), float(bb.max.y()), 0.0f));
            mask.add_triangle(0, 1, 2);
            mask.add_triangle(0, 2, 3);
        }
        g_plate_mask.init_from(std::move(mask));
    }
    glsafe(::glEnable(GL_DEPTH_TEST));
    glsafe(::glDepthMask(GL_FALSE));
    glsafe(::glDepthFunc(GL_LEQUAL));
    glsafe(::glEnable(GL_BLEND));
    glsafe(::glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA));
    glsafe(::glEnable(GL_POLYGON_OFFSET_FILL));
    glsafe(::glPolygonOffset(-1.0f, -1.0f));
    bind_shadow_map(true);
    shader->start_using();
    shader->set_uniform("view_model_matrix", view);
    shader->set_uniform("projection_matrix", projection);
    shader->set_uniform("shadow_map", 4);
    shader->set_uniform("shadow_light_vp", g_light_vp);
    shader->set_uniform("shadow_intensity", INTENSITY);
    shader->set_uniform("shadow_map_texel", 1.0f / float(MAP_SIZE));
    shader->set_uniform("shadow_bounds", g_plate_bounds);
    g_plate_mask.render();
    shader->stop_using();
    bind_shadow_map(false);
    glsafe(::glDisable(GL_POLYGON_OFFSET_FILL));
    glsafe(::glDisable(GL_BLEND));
    glsafe(::glDepthFunc(GL_LESS));
    glsafe(::glDepthMask(GL_TRUE));
}

void reset_shadow_map()
{
    g_texture = 0;
    g_fbo = 0;
    g_plate_mask.reset();
    g_plate_mask_key.clear();
}

} // namespace Slic3r::GUI
