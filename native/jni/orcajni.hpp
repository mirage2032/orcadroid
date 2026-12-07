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
// An undo step: the model and the prime towers' places (Orca's stack records "Move wipe tower" too).
struct Snapshot { Model model; std::vector<std::optional<Vec2d>> towers; };
extern std::deque<Snapshot> g_undo, g_redo;
extern Calib_Params g_calib;
extern bool g_batch;
extern std::mutex g_progress_mutex;
extern int g_progress;
extern std::string g_progress_text;
extern Print *g_active_print;
extern std::unique_ptr<PresetBundle> g_bundle;
// Defined inside the files' extern "C" blocks, so C linkage.
extern "C" {
extern int g_plate_count;
extern int g_current_plate;
extern size_t g_edit_filament; // presets.cpp: the filament slot whose preset the settings edit
BoundingBoxf bed_box();
Vec2d plate_origin(const BoundingBoxf &bed, int i, int count = g_plate_count);
int plate_of(const BoundingBoxf &bed, const ModelObject &mo, size_t inst = 0);
void reset_wipe_towers();
size_t overrides(const ModelConfig &config);
void pa_pattern_gcode(const DynamicPrintConfig &config); // calib.cpp
void place_free(ModelObject &mo, size_t i); // moves an instance to a free spot on the current plate
}

void push_undo();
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
