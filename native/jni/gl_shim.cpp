// What Orca's GL layer (orca_gl in native/CMakeLists.txt: 3DScene, GLModel, GLShadersManager) asks of the wx GUI around
// it, declared by the stand-ins in shim_gl/gui: the app's model, plates, presets and camera, and Orca's shaders.
#include "gl_shim.hpp"

#include "orcajni.hpp"

#include "Camera.hpp"
#include "GLShadersManager.hpp"
#include "GUI_App.hpp"
#include "libslic3r/AppConfig.hpp"

void* wxApp::GetInstance() { return &Slic3r::GUI::wxGetApp(); }

namespace Slic3r::GUI {

static GUI_App g_app;
static Plater g_plater;
static PartPlateList g_plate_list;

GLShadersManager& gl_shaders() { static GLShadersManager shaders; return shaders; }
Camera& gl_camera() { static Camera camera; return camera; }
// Orca's defaults (AppConfig::set_defaults) under the app's values, which it sets with Native.appConfigSet.
AppConfig& gl_app_config() { static AppConfig config; return config; }
std::vector<ColorRGBA>& gl_extruder_colors() { static std::vector<ColorRGBA> colors; return colors; }
const DynamicPrintConfig& gl_printer_config() { return wxGetApp().preset_bundle->printers.get_edited_preset().config; }

GUI_App& wxGetApp()
{
    // Orca always has a bundle (3DScene reads it unchecked); before a printer is chosen, its defaults (a 200 mm bed).
    static PresetBundle defaults;
    g_app.app_config = &gl_app_config();
    g_app.preset_bundle = g_bundle ? g_bundle.get() : &defaults;
    return g_app;
}

Plater* GUI_App::plater() { return &g_plater; }
Model& GUI_App::model() { return g_model; }
GLShaderProgram* GUI_App::get_shader(const std::string& name) { return gl_shaders().get_shader(name); }
GLShaderProgram* GUI_App::get_current_shader() { return gl_shaders().get_current_shader(); }
// OpenGL ES 3.0, the version the app asks for (and libvgcode's loader covers).
bool GUI_App::is_gl_version_greater_or_equal_to(unsigned int major, unsigned int minor) const { return major < 3 || (major == 3 && minor == 0); }

Camera& Plater::get_camera() { return gl_camera(); }
Model& Plater::model() { return g_model; }
// Only the printer's keys are read (check_outside_state: bed exclude volumes), every frame: the preset's own, not a copy
// of the full config.
const DynamicPrintConfig* Plater::config() const { return &gl_printer_config(); }
std::vector<ColorRGBA> Plater::get_extruders_colors() const { return gl_extruder_colors(); }

// The app's plates as PartPlate holds them: the bed's outline moved to each plate's place on the grid.
PartPlateList& Plater::get_partplate_list()
{
    const DynamicPrintConfig& printer = gl_printer_config();
    const Pointfs& area = printer.option<ConfigOptionPoints>("printable_area")->values;
    const BoundingBoxf bed(area);
    const auto* exclude = printer.option<ConfigOptionPoints>("bed_exclude_area");
    const double height = printer.opt_float("printable_height");
    g_plate_list.plates.resize(plate_count());
    for (int i = 0; i < plate_count(); ++i) {
        PartPlate& plate = g_plate_list.plates[i];
        const Vec2d origin = plate_origin(bed, i, plate_count());
        plate.index = i;
        plate.origin = Vec3d(origin.x(), origin.y(), 0.0);
        plate.shape.clear();
        for (const Vec2d& p : area)
            plate.shape.push_back(p + origin);
        plate.exclude_areas.clear();
        // PartPlate::calc_bounding_boxes: a box for every four points of bed_exclude_area.
        const Pointfs none;
        const Pointfs& points = exclude ? exclude->values : none;
        for (size_t k = 0; k + 3 < points.size(); k += 4) {
            BoundingBoxf3 box;
            for (size_t j = k; j < k + 4; ++j)
                box.merge(Vec3d(points[j].x() + origin.x(), points[j].y() + origin.y(), 0.0));
            box.min.z() = -0.04; // GROUND_Z
            box.max.z() = height;
            plate.exclude_areas.push_back(box);
        }
    }
    return g_plate_list;
}

PartPlate* PartPlateList::get_plate(int index) { return &plates[std::clamp(index, 0, int(plates.size()) - 1)]; }
PartPlate* PartPlateList::get_selected_plate() { return get_plate(g_current_plate); }

// shortcut: every filament (Orca: those the plate's objects and custom G-codes use); it only sizes 3DScene's prime tower.
std::vector<int> PartPlate::get_extruders(bool) const
{
    std::vector<int> ids(gl_extruder_colors().size());
    std::iota(ids.begin(), ids.end(), 1);
    return ids;
}
std::vector<int> PartPlate::get_real_filament_maps(const DynamicConfig& config, bool*) const
{
    const auto* colours = config.option<ConfigOptionStrings>("filament_colour");
    return std::vector<int>(colours ? colours->values.size() : 0, 1);
}

Vec3d build_plate_tilt_up_direction() { return Vec3d::UnitZ(); }

} // namespace Slic3r::GUI
