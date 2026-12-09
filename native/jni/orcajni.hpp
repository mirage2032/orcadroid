// What the JNI files share (orcajni.cpp, presets.cpp, tools.cpp, calib.cpp): the one model and preset bundle, the
// lock around them, and helpers. Kotlin calls in from one background thread at a time; g_mutex guards the state.
#pragma once
#include "config_toggles.hpp"
#include "preview.hpp"
#include "libslic3r/Format/bbs_3mf.hpp"
#include "libslic3r/Format/STL.hpp"
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/GCode/WipeTower.hpp"
#include "libslic3r/GCode/WipeTowerEstimate.hpp"
#include "libslic3r/BuildVolume.hpp"
#include "libslic3r/CutUtils.hpp"
#include "libslic3r/Measure.hpp"
#include "libslic3r/BrimEarsPoint.hpp"
#include "libslic3r/LayOnFace.hpp"
#include "libslic3r/calib.hpp"
#include "libslic3r/Flow.hpp"
#include "libslic3r/ClipperUtils.hpp"
#include "libslic3r/TriangleMeshSlicer.hpp"
#include "libslic3r/Emboss.hpp"
#include "libslic3r/EmbossShape.hpp"
#include "libslic3r/NSVGUtils.hpp"
#include "libslic3r/TextConfiguration.hpp"
#include <boost/nowide/convert.hpp>
#include "libslic3r/MeshBoolean.hpp"
#include "libslic3r/QuadricEdgeCollapse.hpp"
#include "libslic3r/Geometry.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/TriangleSelector.hpp"
#include "libslic3r/Format/DRC.hpp"
#include <queue>
#include <set>
#include "libslic3r/ModelArrange.hpp"
#include "libslic3r/Orient.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/GCode/Thumbnails.hpp"
#include "libslic3r/PresetBundle.hpp"
#include "libslic3r/AppConfig.hpp"
#include "libslic3r/Slicing.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"
#include "libslic3r/miniz_extension.hpp"
#include <nlohmann/json.hpp>
#include <boost/nowide/fstream.hpp>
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
#include <array>
#include <deque>
#include <limits>
#include <optional>
#include <string>

using namespace Slic3r;

extern Slic3r::PresetBundle *g_toggle_bundle; // config_toggles.cpp

// ---- state (orcajni.cpp) ----
extern std::mutex g_mutex;
extern Model g_model;
// The model's change state, as Orca's ProjectDirtyStateManager reads it from the undo stack: every edit takes a new
// one, undo and redo bring the snapshot's back, so a project undone to where it was saved is clean again.
extern long g_generation;
void touch_model(); // a change outside the undo stack (plate count, plate settings, a calibration project)
extern Calib_Params g_calib;
extern bool g_batch;
extern std::mutex g_progress_mutex;
extern int g_progress;
extern std::string g_progress_text;
extern Print *g_active_print;
extern std::unique_ptr<PresetBundle> g_bundle;
// ---- Plates: Orca's PartPlateList. Everything kept per plate is in one Plate, so adding, deleting or resetting plates
// is one vector operation. Guarded by g_mutex.
struct Plate {
    // Orca's plate settings (PartPlate::m_config: curr_bed_type, print_sequence, spiral_mode; unset = as the process).
    DynamicPrintConfig config;
    std::string name;
    // Prime tower position (plate-local mm), once dragged or loaded from a project; unset = Orca's default corner.
    // Orca keeps these as the project's wipe_tower_x/y lists. In the undo snapshots, as Orca's stack records "Move
    // wipe tower".
    std::optional<Vec2d> tower;
    // The Print kept between slices, as Orca's BackgroundSlicingProcess keeps one per plate: Print::apply then
    // invalidates only the steps a change touches. Shared so a slice still running keeps it when the plate is deleted.
    std::shared_ptr<Print> print;
    // The last slice, for the preview when the plate is shown again (Orca keeps a result per PartPlate).
    std::shared_ptr<GCodeProcessorResult> result;
    std::vector<std::string> result_colours;
};
// An undo step: the model and the plates (their count, settings and prime towers' places; Orca's stack records "Move
// wipe tower" too), without their slices.
struct Snapshot { Model model; std::vector<Plate> plates; long generation; };
extern std::deque<Snapshot> g_undo, g_redo;
// The prime tower's place and size on a plate (plate-local mm).
struct TowerBox { double x = 0., y = 0., w = 0., d = 0., h = 0.; };
// Defined inside the files' extern "C" blocks, so C linkage.
extern "C" {
// ---- plates.cpp
extern std::vector<Plate> g_plates;
std::vector<Plate> plate_states(); // for the undo snapshots: the plates without their slices
void restore_plates(std::vector<Plate> &&plates); // undo/redo: the snapshot's plates (g_mutex held)
void drop_slices(); // every plate's slicing data, for another model or a new project
void set_plate_count(int count);
TowerBox wipe_tower_box(const DynamicPrintConfig &config, int plate);
bool has_wipe_tower(const DynamicPrintConfig &config);
void store_wipe_tower_positions(); // the towers into Orca's project wipe_tower_x/y, before saving and slicing
int plate_count();
extern int g_current_plate;
extern size_t g_edit_filament; // presets.cpp: the filament slot whose preset the settings edit
BoundingBoxf bed_box();
Vec2d plate_origin(const BoundingBoxf &bed, int i, int count = plate_count());
int plate_of(const BoundingBoxf &bed, const ModelObject &mo, size_t inst = 0);
void reset_wipe_towers();
size_t overrides(const ModelConfig &config);
void pa_pattern_gcode(const DynamicPrintConfig &config, int plate); // calib.cpp
void place_free(ModelObject &mo, size_t i); // moves an instance to a free spot on the current plate
}

void push_undo();
// Orca's "keep_painting" preference: painting is remapped onto a changed mesh (split, cut, simplify) instead of cleared.
extern bool g_keep_painting;
PresetCollection *collection(int type);
DynamicPrintConfig current_config();
Vec2d bed_center();

// ---- JNI and option text helpers (orcajni.cpp) ----
jobjectArray to_java(JNIEnv *env, const std::vector<std::string> &v);
std::string to_string(JNIEnv *env, jstring s);
void throw_java(JNIEnv *env, const char *msg);
bool edited_whole(const ConfigOptionDef &def);
std::string option_text(const DynamicPrintConfig &cfg, const ConfigOptionDef &def, int idx);
void set_option_text(DynamicPrintConfig &cfg, const ConfigOptionDef &def, int idx, const std::string &text);
std::string one_line(std::string s);
std::string join_clean(const std::vector<std::string> &items);

// Plater.cpp's set_config_values: every extruder's value of a vector option.
template<class T, class Opt> void set_config_values(DynamicPrintConfig *config, const std::string &key, T value)
{
    if (auto *opt = config->option<Opt>(key))
        for (auto &v : opt->values)
            v = value;
}
