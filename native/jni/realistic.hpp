// Orca's realistic view (GLCanvas3D: _is_realistic_view_enabled, _render_shadows), shared by Prepare (prepare.cpp) and
// Preview (preview.cpp): the settings read from the app config, and the shadow map with the plate's shadow.
#pragma once

#include <functional>
#include <optional>

#include "libslic3r/BoundingBox.hpp"
#include "libslic3r/Point.hpp"

namespace Slic3r {
class BuildVolume;
class GLShaderProgram;
namespace GUI {

enum class ShadowMode { Off, Static, Orbit };

// GLCanvas3D::_is_realistic_view_enabled: the umbrella toggle, and for Preview its own opt-in. Caller holds g_mutex.
bool realistic_view(bool preview);
// GLCanvas3D::_shadow_mode. Caller holds g_mutex.
ShadowMode shadow_mode();
// GLCanvas3D::_static_light_dir_eye: the static light in eye space, when the shadows use it.
std::optional<Vec3d> static_light_dir_eye(const Transform3d& view, bool preview);

// GLCanvas3D::_render_shadows' map: an orthographic depth map from the light, fitted to [casters] and their shadow on the
// plate ([plate] clamps it), drawn by [draw](light view, light projection, light position). False when it could not be
// made. GL thread.
using ShadowCasters = std::function<void(const Transform3d&, const Transform3d&, const Vec3d&)>;
bool build_shadow_map(const BoundingBoxf3& casters, const BoundingBoxf3& plate, const Transform3d& view, ShadowMode mode,
                      const ShadowCasters& draw);
// The light's view projection of the last map built.
const Transform3d& shadow_light_vp();
// The map's uniforms on [shader] (in use), intensity 0 when there is none: the phong and gouraud shaders' names.
void set_shadow_uniforms(GLShaderProgram& shader, bool valid);
// The texture unit the map is bound to while drawing, as Orca's 4.
void bind_shadow_map(bool bind);
// The plate's shadow: its outline darkened where the map says the light is blocked. After the plate, before the objects.
void render_plate_shadow(const BuildVolume& build_volume, const Transform3d& view, const Transform3d& projection);
// A new GL context: the old map's ids are gone.
void reset_shadow_map();

} // namespace GUI
} // namespace Slic3r
