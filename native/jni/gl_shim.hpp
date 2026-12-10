// The app's side of the stand-ins for Orca's wx GUI (shim_gl/gui/GUI_App.hpp), as Prepare's renderer sets them up.
#pragma once

#include <vector>

#include "libslic3r/Color.hpp"

namespace Slic3r {
class AppConfig;
class DynamicPrintConfig;
class GLShadersManager;
namespace GUI {
class Camera;
// Orca's shaders (resources/shaders/ES), as GUI_App's OpenGLManager holds them. GL thread.
GLShadersManager& gl_shaders();
// The preferences Orca's GL code reads (wxGetApp().app_config): the graphics ones the app sets. GL thread.
AppConfig& gl_app_config();
// The camera the GL layer reads, set from the app's each frame.
Camera& gl_camera();
// Filament colours (Plater::get_extruders_colors), set when the volumes are loaded.
std::vector<ColorRGBA>& gl_extruder_colors();
// The printer's settings: the edited printer preset (Orca's default one before any printer is chosen). Caller holds g_mutex.
const DynamicPrintConfig& gl_printer_config();
} // namespace GUI
} // namespace Slic3r
