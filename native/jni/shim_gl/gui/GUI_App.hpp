// Stand-in for Orca's wx application: what its GL layer (3DScene, GLModel, GLShadersManager) asks of wxGetApp() and
// the plater. Defined by the app in jni/gl_shim.cpp, from its own model, plates and presets.
#pragma once

#include <string>
#include <vector>

#include "libslic3r/BoundingBox.hpp"
#include "libslic3r/Color.hpp"
#include "libslic3r/Point.hpp"
#include "libslic3r/PrintConfig.hpp"

// wx's own classes, as far as the GL layer looks at them: an application exists; not macOS on Arm.
struct wxApp { static void* GetInstance(); };
struct wxPlatformInfo { static wxPlatformInfo Get() { return {}; } int GetOSMajorVersion() const { return 0; } };

namespace Slic3r {
class AppConfig;
class DynamicPrintConfig;
class Model;
class PresetBundle;
class GLShaderProgram;
namespace GUI {
class Camera;

// GLCanvas3D's canvas size.
class Size
{
    int m_width{ 0 };
    int m_height{ 0 };
    float m_scale_factor{ 1.0f };

public:
    Size() = default;
    Size(int width, int height, float scale_factor = 1.0f) : m_width(width), m_height(height), m_scale_factor(scale_factor) {}
    int get_width() const { return m_width; }
    int get_height() const { return m_height; }
    float get_scale_factor() const { return m_scale_factor; }
};

// A plate, as 3DScene reads PartPlate: its outline and excluded areas in world coordinates, the filaments it uses.
// shortcut: one extruder (the app has no multi-nozzle printers' filament maps): every filament on nozzle 1.
class PartPlate
{
public:
    int index{ 0 };
    Vec3d origin{ Vec3d::Zero() };
    Pointfs shape;
    std::vector<BoundingBoxf3> exclude_areas;
    Vec3d get_origin() { return origin; }
    FilamentMapMode get_real_filament_map_mode(const DynamicConfig&, bool* = nullptr) const { return fmmManual; }
    std::vector<int> get_real_filament_maps(const DynamicConfig& config, bool* = nullptr) const;
    std::vector<int> get_effective_exclusion_filament_maps(const DynamicConfig& config, size_t filament_count, size_t) const
    { return std::vector<int>(filament_count, 1); }
    std::vector<int> get_extruders(bool conside_custom_gcode = false) const;
    const Pointfs& get_shape() const { return shape; }
    const std::vector<BoundingBoxf3>& get_exclude_areas() const { return exclude_areas; }
};

class PartPlateList
{
public:
    std::vector<PartPlate> plates;
    PartPlate* get_plate(int index);
    PartPlate* get_selected_plate();
};

class Plater
{
public:
    Camera& get_camera();
    Model& model();
    const DynamicPrintConfig* config() const;
    std::vector<ColorRGBA> get_extruders_colors() const;
    PartPlateList& get_partplate_list();
};

class GUI_App
{
public:
    AppConfig* app_config{ nullptr };
    PresetBundle* preset_bundle{ nullptr };
    Plater* plater();
    Model& model();
    GLShaderProgram* get_shader(const std::string& name);
    GLShaderProgram* get_current_shader();
    bool is_gl_version_greater_or_equal_to(unsigned int major, unsigned int minor) const;
    bool show_outline() const { return false; } // no outline on OpenGL ES (see 3DScene's render_with_outline)
};

GUI_App& wxGetApp();
Vec3d build_plate_tilt_up_direction();
} // namespace GUI
} // namespace Slic3r
