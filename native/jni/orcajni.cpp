// JNI bridge: app.orcadroid.Native <-> libslic3r.
// One model + print held natively; Kotlin calls these from a single background thread.
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"

#include <jni.h>

#include <exception>
#include <mutex>
#include <string>

using namespace Slic3r;

namespace {
std::mutex g_mutex;
Model g_model;

std::string to_string(JNIEnv *env, jstring s)
{
    const char *c = env->GetStringUTFChars(s, nullptr);
    std::string out(c);
    env->ReleaseStringUTFChars(s, c);
    return out;
}

void throw_java(JNIEnv *env, const char *msg)
{
    env->ThrowNew(env->FindClass("java/lang/RuntimeException"), msg);
}
} // namespace

extern "C" {

// Must be called once before anything else: Orca writes logs/data and temp files here (Android has no /tmp).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_init(JNIEnv *env, jclass, jstring dataDir, jstring tmpDir)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    set_data_dir(to_string(env, dataDir));
    set_temporary_dir(to_string(env, tmpDir));
}

// Loads STL/OBJ/3MF, centers it on a 200x200 bed. Returns the object count.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_loadModel(JNIEnv *env, jclass, jstring path)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        g_model = Model::read_from_file(to_string(env, path), nullptr, nullptr,
                                        LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
        // shortcut: fixed bed center, until printer presets supply printable_area (Phase 3).
        g_model.center_instances_around_point(Vec2d(100., 100.));
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Slices the loaded model with Orca's default config and writes G-code to outPath.
// Returns "layers=<n> seconds=<estimated print time>".
JNIEXPORT jstring JNICALL Java_app_orcadroid_Native_slice(JNIEnv *env, jclass, jstring outPath)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    try {
        if (g_model.objects.empty())
            throw std::runtime_error("No model loaded");
        DynamicPrintConfig config = DynamicPrintConfig::full_print_config();
        // shortcut: Orca's bare defaults fail validation (relative E without G92 E0); replaced by printer presets in Phase 3.
        config.set_deserialize_strict({{"layer_change_gcode", "G92 E0"}});
        Print print;
        print.apply(g_model, config);
        std::string err = print.validate().string;
        if (!err.empty())
            throw std::runtime_error(err);
        print.set_status_silent();
        print.process();
        GCodeProcessorResult result;
        print.export_gcode(to_string(env, outPath), &result, nullptr);
        const auto &mode = result.print_statistics.modes[size_t(PrintEstimatedStatistics::ETimeMode::Normal)];
        std::string summary = "layers=" + std::to_string(print.objects().front()->layer_count()) +
                              " seconds=" + std::to_string(int(mode.time));
        return env->NewStringUTF(summary.c_str());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return nullptr;
    }
}

} // extern "C"
