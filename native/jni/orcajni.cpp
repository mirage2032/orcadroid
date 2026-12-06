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
    try {
        DynamicPrintConfig config = DynamicPrintConfig::full_print_config();
        // shortcut: Orca's bare defaults fail validation (relative E without G92 E0); replaced by printer presets in Phase 3.
        config.set_deserialize_strict({{"layer_change_gcode", "G92 E0"}});
        Print print;
        {
            // Print::apply copies the model, so edits can continue while process() runs.
            std::lock_guard<std::mutex> lock(g_mutex);
            if (g_model.objects.empty())
                throw std::runtime_error("No model loaded");
            print.apply(g_model, config);
        }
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

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_objectCount(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return jint(g_model.objects.size());
}

// Object-space triangles (all volumes merged), flat: x,y,z,nx,ny,nz per vertex, 3 vertices per triangle.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getMesh(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return nullptr;
    }
    // shortcut: unindexed copy (72 bytes/triangle); fine for typical prints, index it if multi-million-triangle models matter.
    const indexed_triangle_set its = g_model.objects[obj]->raw_mesh().its;
    std::vector<float> out;
    out.reserve(its.indices.size() * 18);
    for (const stl_triangle_vertex_indices &f : its.indices) {
        const Vec3f &a = its.vertices[f[0]], &b = its.vertices[f[1]], &c = its.vertices[f[2]];
        const Vec3f n = (b - a).cross(c - a).normalized();
        for (const Vec3f *v : {&a, &b, &c})
            out.insert(out.end(), {(*v).x(), (*v).y(), (*v).z(), n.x(), n.y(), n.z()});
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Instance 0 state, 29 floats: [0..15] model matrix (column-major, for GL), [16..21] world bbox min/max,
// [22..24] offset, [25..27] rotation (radians, XYZ Euler), [28] uniform scale.
static jfloatArray instance_state(JNIEnv *env, ModelObject &mo)
{
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d &m = mi.get_matrix();
    const BoundingBoxf3 bb = mo.instance_bounding_box(0);
    const Vec3d off = mi.get_offset(), rot = mi.get_rotation();
    float out[29];
    for (int i = 0; i < 16; ++i)
        out[i] = float(m.data()[i]); // Eigen is column-major, like GL
    for (int i = 0; i < 3; ++i) {
        out[16 + i] = float(bb.min[i]);
        out[19 + i] = float(bb.max[i]);
        out[22 + i] = float(off[i]);
        out[25 + i] = float(rot[i]);
    }
    out[28] = float(mi.get_scaling_factor().x());
    jfloatArray arr = env->NewFloatArray(29);
    env->SetFloatArrayRegion(arr, 0, 29, out);
    return arr;
}

JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getInstance(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return nullptr;
    }
    return instance_state(env, *g_model.objects[obj]);
}

// Sets position, rotation (radians) and uniform scale of instance 0, then drops it onto the bed.
// allowSink keeps an object that is partly below the bed there (Orca's sinking); otherwise it rests on the bed.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_setInstance(JNIEnv *env, jclass, jint obj, jfloat x, jfloat y, jfloat z,
                                                                    jfloat rx, jfloat ry, jfloat rz, jfloat scale,
                                                                    jboolean allowSink)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || !(scale > 0.f)) {
        throw_java(env, "Bad object index or scale");
        return nullptr;
    }
    ModelObject &mo = *g_model.objects[obj];
    ModelInstance &mi = *mo.instances.front();
    mi.set_rotation(Vec3d(rx, ry, rz));
    mi.set_scaling_factor(Vec3d(scale, scale, scale));
    mi.set_offset(Vec3d(x, y, z));
    mo.invalidate_bounding_box();
    mo.ensure_on_bed(allowSink);
    return instance_state(env, mo);
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    g_model.delete_object(size_t(obj));
}

// Copies an object, placed 10 mm further along X and Y. Returns the new object's index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_duplicateObject(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
        throw_java(env, "Bad object index");
        return -1;
    }
    ModelObject *copy = g_model.add_object(*g_model.objects[obj]);
    ModelInstance &mi = *copy->instances.front();
    mi.set_offset(mi.get_offset() + Vec3d(10., 10., 0.));
    copy->invalidate_bounding_box();
    return jint(g_model.objects.size() - 1);
}

} // extern "C"
