// Plates (Orca's PartPlateList and PartPlate): the plate grid, adding, deleting and plate settings, and each plate's prime
// tower. Everything kept per plate is one Plate (orcajni.hpp).
#include "orcajni.hpp"

#include <iterator>

extern "C" {

std::vector<Plate> g_plates(1);
int plate_count() { return int(g_plates.size()); }
std::vector<Plate> plate_states()
{
    std::vector<Plate> out;
    for (const Plate &p : g_plates)
        out.push_back({p.config, p.name, p.tower, nullptr, nullptr, {}});
    return out;
}

void restore_plates(std::vector<Plate> &&plates)
{
    if (plates.size() == g_plates.size()) {
        // Same plates: only the towers are undo steps (plate settings are not, as Orca's), the slices stay for Print::apply.
        for (size_t p = 0; p < plates.size(); ++p)
            g_plates[p].tower = plates[p].tower;
        return;
    }
    // A plate added, duplicated or deleted since: the plates as they were, sliced again when asked.
    g_plates = std::move(plates);
    g_current_plate = std::min(g_current_plate, plate_count() - 1);
}
// The slicing data of every plate is dropped (another model, or a new project).
void drop_slices()
{
    for (Plate &p : g_plates) {
        p.print.reset();
        p.result.reset();
        p.result_colours.clear();
    }
}

// Plate layout: plate i sits in a grid of compute_colum_count(count) columns, a plate width plus a fifth apart
// (LOGICAL_PART_PLATE_GAP), rows going towards -Y. An instance belongs to the plate under its bounding box centre.
// shortcut: plate count and the current plate are not in the undo snapshots.
void reset_wipe_towers() { for (Plate &p : g_plates) p.tower.reset(); }
int g_current_plate = 0;

static int plate_columns(int count)
{
    const float value = std::sqrt(float(count)), round_value = std::round(value);
    return value > round_value ? int(round_value) + 1 : int(round_value);
}

BoundingBoxf bed_box() { return BoundingBoxf(current_config().option<ConfigOptionPoints>("printable_area")->values); }

Vec2d plate_origin(const BoundingBoxf &bed, int i, int count)
{
    const int cols = plate_columns(count);
    return Vec2d((i % cols) * bed.size().x() * 1.2, -(i / cols) * bed.size().y() * 1.2);
}

int plate_of(const BoundingBoxf &bed, const ModelObject &mo, size_t inst)
{
    const Vec3d c = mo.instance_bounding_box(inst).center();
    for (int p = 0; p < plate_count(); ++p) {
        const Vec2d o = plate_origin(bed, p);
        if (c.x() >= bed.min.x() + o.x() && c.x() <= bed.max.x() + o.x() && c.y() >= bed.min.y() + o.y() && c.y() <= bed.max.y() + o.y())
            return p;
    }
    return -1;
}

// Changes the plate count; objects keep their plate when the grid reflows (PartPlate::set_pos moves them).
void set_plate_count(int count)
{
    const BoundingBoxf bed = bed_box();
    std::vector<std::pair<ModelInstance *, int>> on;
    for (ModelObject *mo : g_model.objects)
        for (size_t i = 0; i < mo->instances.size(); ++i)
            on.emplace_back(mo->instances[i], plate_of(bed, *mo, i));
    const int old = plate_count();
    for (auto &[mi, p] : on)
        if (p >= 0) {
            const Vec2d d = plate_origin(bed, p, count) - plate_origin(bed, p, old);
            mi->set_offset(mi->get_offset() + Vec3d(d.x(), d.y(), 0.));
            mi->get_object()->invalidate_bounding_box();
        }
    g_plates.resize(size_t(count));
    g_current_plate = std::min(g_current_plate, count - 1);
}

// "count, current, then min x, min y, max x, max y of each plate" (mm).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_plates(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const BoundingBoxf bed = bed_box();
    std::vector<float> out{float(plate_count()), float(g_current_plate)};
    for (int p = 0; p < plate_count(); ++p) {
        const Vec2d o = plate_origin(bed, p);
        out.insert(out.end(), {float(bed.min.x() + o.x()), float(bed.min.y() + o.y()), float(bed.max.x() + o.x()), float(bed.max.y() + o.y())});
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// GLCanvas3D's ObjectClashed check, live in Prepare: names of the objects laid over their plate's boundary or taller
// than the printer (ModelInstancePVS_Partly_Outside against the plate under them). Objects off every plate are fine.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_clashes(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> names;
    const DynamicPrintConfig config = current_config();
    const BoundingBoxf bed = bed_box();
    for (int p = 0; p < plate_count(); ++p) {
        const Vec2d o = plate_origin(bed, p);
        Pointfs shape = config.option<ConfigOptionPoints>("printable_area")->values;
        for (Vec2d &pt : shape)
            pt += o;
        g_model.update_print_volume_state(BuildVolume(shape, config.opt_float("printable_height"), {}, {}));
        for (const ModelObject *mo : g_model.objects)
            for (size_t i = 0; i < mo->instances.size(); ++i)
                if (mo->instances[i]->print_volume_state == ModelInstancePVS_Partly_Outside && plate_of(bed, *mo, i) == p &&
                    std::find(names.begin(), names.end(), mo->name) == names.end())
                    names.push_back(mo->name);
    }
    return to_java(env, names);
}

// Orca's "Add plate": a new empty plate after the last; it becomes the current one.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_addPlate(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    set_plate_count(plate_count() + 1);
    g_current_plate = plate_count() - 1;
    touch_model();
}

// Orca's Edit > Duplicate Current Plate (PartPlateList::duplicate_plate): a new last plate with a copy of every object on
// [plate], at the same place on it. shortcut: copies only the instances on the plate (Orca copies the whole object and
// shifts all its instances, so copies of instances on other plates land beside them); one undo step (Orca takes none).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_duplicatePlate(JNIEnv *env, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate < 0 || plate >= plate_count())
        return throw_java(env, "Cannot duplicate this plate");
    push_undo();
    set_plate_count(plate_count() + 1);
    const BoundingBoxf bed = bed_box();
    const int to = plate_count() - 1;
    const Vec2d d = plate_origin(bed, to) - plate_origin(bed, plate);
    const size_t n = g_model.objects.size();
    for (size_t o = 0; o < n; ++o) {
        ModelObject *mo = g_model.objects[o];
        std::vector<size_t> on;
        for (size_t i = 0; i < mo->instances.size(); ++i)
            if (plate_of(bed, *mo, i) == plate)
                on.push_back(i);
        if (on.empty())
            continue;
        ModelObject *copy = g_model.add_object(*mo);
        for (size_t i = copy->instances.size(); i-- > 0;)
            if (std::find(on.begin(), on.end(), i) == on.end())
                copy->delete_instance(i);
        for (ModelInstance *mi : copy->instances)
            mi->set_offset(mi->get_offset() + Vec3d(d.x(), d.y(), 0.));
        copy->invalidate_bounding_box();
    }
}

// Orca's "Delete plate": removes the plate with its objects; later plates move up. The last plate cannot go.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deletePlate(JNIEnv *env, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate_count() <= 1 || plate < 0 || plate >= plate_count())
        return throw_java(env, "Cannot delete this plate");
    push_undo();
    const BoundingBoxf bed = bed_box();
    // Per instance, as PartPlate::remove_instance: instances on the plate go (an object left without any goes too), those
    // on later plates take the place of the plate before.
    for (size_t o = g_model.objects.size(); o-- > 0;) {
        ModelObject *mo = g_model.objects[o];
        std::vector<int> on;
        for (size_t i = 0; i < mo->instances.size(); ++i)
            on.push_back(plate_of(bed, *mo, i));
        for (size_t i = mo->instances.size(); i-- > 0;)
            if (on[i] == plate)
                mo->delete_instance(i);
            else if (on[i] > plate) {
                const Vec2d d = plate_origin(bed, on[i] - 1, plate_count() - 1) - plate_origin(bed, on[i]);
                mo->instances[i]->set_offset(mo->instances[i]->get_offset() + Vec3d(d.x(), d.y(), 0.));
            }
        if (mo->instances.empty())
            g_model.delete_object(o);
        else
            mo->invalidate_bounding_box();
    }
    g_plates.erase(g_plates.begin() + plate); // later plates move up with their settings, tower and slices
    g_current_plate = std::min(g_current_plate, plate_count() - 1);
}

// Orca's Plate Settings dialog: name, then these as config text ("" = same as global, or Auto for the filament orders:
// PartPlate::set_first_layer_print_sequence / set_other_layers_print_sequence leave them unset).
static const char *const PLATE_KEYS[] = {"curr_bed_type", "print_sequence", "spiral_mode", "first_layer_print_sequence",
                                         "other_layers_print_sequence", "other_layers_print_sequence_nums"};

JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_plateSettings(JNIEnv *env, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out(1 + std::size(PLATE_KEYS));
    if (plate >= 0 && plate < plate_count()) {
        const DynamicPrintConfig &c = g_plates[plate].config;
        out[0] = g_plates[plate].name;
        int i = 1;
        for (const char *k : PLATE_KEYS)
            out[i++] = c.has(k) ? c.opt_serialize(k) : std::string();
    }
    return to_java(env, out);
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_setPlateSettings(JNIEnv *env, jclass, jint plate, jobjectArray values)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate < 0 || plate >= plate_count() || env->GetArrayLength(values) < jsize(1 + std::size(PLATE_KEYS)))
        return throw_java(env, "Bad plate");
    auto get = [&](int i) { auto *j = static_cast<jstring>(env->GetObjectArrayElement(values, i)); std::string v = to_string(env, j); env->DeleteLocalRef(j); return v; };
    try {
        DynamicPrintConfig c = g_plates[plate].config;
        int i = 1;
        for (const char *k : PLATE_KEYS) {
            const std::string v = get(i++);
            if (v.empty())
                c.erase(k);
            else
                c.set_deserialize_strict(k, v);
        }
        g_plates[plate].config = std::move(c);
        g_plates[plate].name = get(0);
        touch_model();
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_selectPlate(JNIEnv *, jclass, jint plate)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (plate >= 0 && plate < plate_count())
        g_current_plate = plate;
}

// Plate under object obj's first instance, or -1 when it is off every plate.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_objectPlate(JNIEnv *, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return -1;
    return plate_of(bed_box(), *g_model.objects[obj]);
}

// PartPlateList::set_default_wipe_tower_pos_for_plate (GUI code there): the prime tower at Orca's default corner (back
// right; back left for i3 printers), pulled inside the bed by the estimated tower and its brim plus 15 mm, until the
// user drags it (Plate::tower).

// The prime tower of [plate] (plate-local): where it was put, else Orca's default corner; sized as Orca estimates it.
TowerBox wipe_tower_box(const DynamicPrintConfig &config, int plate)
{
    const BoundingBoxf bed = bed_box();
    double max_height = 0., layer_height = config.opt_float("layer_height");
    for (size_t o = 0; o < g_model.objects.size(); ++o) {
        const ModelObject &mo = *g_model.objects[o];
        for (size_t i = 0; i < mo.instances.size(); ++i)
            if (plate_of(bed, mo, i) == plate) {
                max_height = std::max(max_height, mo.instance_convex_hull_bounding_box(i, true).size().z());
                if (const ConfigOption *lh = mo.config.option("layer_height"))
                    layer_height = std::min(layer_height, lh->getFloat());
            }
    }
    // As Orca's init_pos: sized for two filaments.
    const WipeTowerFootprint fp = estimate_wipe_tower_footprint(config, resolve_wipe_tower_type(config), {0u, 1u}, layer_height, max_height);
    TowerBox box;
    box.w = fp.width > 0. ? fp.width : config.opt_float("prime_tower_width");
    box.d = fp.depth > 0. ? fp.depth : box.w;
    box.h = max_height;
    if (plate >= 0 && plate < plate_count() && g_plates[plate].tower) {
        box.x = g_plates[plate].tower->x();
        box.y = g_plates[plate].tower->y();
        return box;
    }
    const auto *structure = config.option<ConfigOptionEnum<PrinterStructure>>("printer_structure");
    double x = structure != nullptr && structure->value == PrinterStructure::psI3 ? 0. : 165.;
    double y = 250.;
    const double margin = WIPE_TOWER_AUTO_MARGIN + fp.brim_width;
    const double max_x = bed.size().x(), max_y = bed.size().y();
    if (x + margin + box.w > max_x) x = max_x - box.w - margin; else if (x < margin) x = margin;
    if (y + margin + box.d > max_y) y = max_y - box.d - margin; else if (y < margin) y = margin;
    Polygons shape{Polygon::new_scale(config.option<ConfigOptionPoints>("printable_area")->values)};
    const Vec2f move = WipeTower::move_box_inside_polygon(BoundingBox(Point::new_scale(x, y), Point::new_scale(x + box.w, y + box.d)),
                                                          shape, scaled<coord_t>(margin));
    box.x = x + move.x();
    box.y = y + move.y();
    return box;
}

// Whether the current settings print a prime tower (several filaments and the tower enabled).
bool has_wipe_tower(const DynamicPrintConfig &config)
{
    return g_bundle && g_bundle->filament_presets.size() > 1 && config.has("enable_prime_tower") && config.opt_bool("enable_prime_tower");
}

// PartPlate::get_extruders(true): the filaments plate p prints with (parts and their paint, layer ranges, feature
// and support filaments, tool changes), each id past the last slot printed with filament 1.
static std::set<int> plate_filaments(const DynamicPrintConfig &config, const BoundingBoxf &bed, int p)
{
    const auto *colours = config.option<ConfigOptionStrings>("filament_colour");
    const int count = colours ? int(colours->values.size()) : 1;
    auto printed = [count](int id) { return id <= count ? id : 1; };
    static const char *features[] = {"outer_wall_filament_id", "inner_wall_filament_id", "sparse_infill_filament_id",
                                     "internal_solid_filament_id", "top_surface_filament_id", "bottom_surface_filament_id"};
    auto opt_int = [](const ModelConfig &c, const char *k) { const ConfigOption *o = c.option(k); return o ? o->getInt() : 0; };
    std::set<int> used;
    for (const ModelObject *mo : g_model.objects) {
        bool on = false;
        for (size_t i = 0; i < mo->instances.size() && !on; ++i)
            on = plate_of(bed, *mo, i) == p;
        if (!on)
            continue;
        for (const ModelVolume *mv : mo->volumes) {
            for (int e : mv->get_extruders())
                used.insert(e == mv->extruder_id() ? printed(e) : e);
            if (mv->is_model_part() || mv->is_modifier())
                for (const char *k : features)
                    if (int e = opt_int(mv->config, k); e > 0) used.insert(printed(e));
        }
        for (const auto &[range, rc] : mo->layer_config_ranges) {
            if (int e = opt_int(rc, "extruder"); e > 0) used.insert(printed(e));
            for (const char *k : features)
                if (int e = opt_int(rc, k); e > 0) used.insert(printed(e));
        }
        // The object's own choice, else the print's (Orca's walls fall back to each other).
        auto pick = [&](const char *k, const char *alt) {
            int e = opt_int(mo->config, k);
            if (e == 0 && alt) e = opt_int(mo->config, alt);
            if (e != 0) return printed(e);
            e = config.has(k) ? config.opt_int(k) : 0;
            if (e == 0 && alt && config.has(alt)) e = config.opt_int(alt);
            return e <= count ? e : 1;
        };
        const ConfigOption *sup = mo->config.option("enable_support"), *raft = mo->config.option("raft_layers");
        const bool support = sup || raft ? (sup && sup->getBool()) || (raft && raft->getInt() > 0)
                                         : config.opt_bool("enable_support") || config.opt_int("raft_layers") > 0;
        if (support)
            for (const char *k : {"support_interface_filament", "support_filament"})
                if (int e = pick(k, nullptr); e > 0) used.insert(e);
        for (int f = 0; f < 6; ++f)
            if (int e = pick(features[f], f == 0 ? features[1] : f == 1 ? features[0] : nullptr); e > 0) used.insert(e);
    }
    if (auto it = g_model.plates_custom_gcodes.find(p); it != g_model.plates_custom_gcodes.end())
        for (const CustomGCode::Item &item : it->second.gcodes)
            if (item.type == CustomGCode::ToolChange && item.extruder <= count)
                used.insert(item.extruder);
    return used;
}

// Whether plate p prints a prime tower, as reload_scene shows one: libslic3r's rule for the filaments it uses and,
// printed by object, its printable instances. shortcut: mixed filaments are not counted.
bool plate_prints_tower(const DynamicPrintConfig &config, const BoundingBoxf &bed, int p)
{
    int printable = 0;
    bool any = false;
    for (const ModelObject *mo : g_model.objects)
        for (size_t i = 0; i < mo->instances.size(); ++i)
            if (plate_of(bed, *mo, i) == p) {
                any = true;
                printable += mo->printable && mo->instances[i]->printable;
            }
    if (!any)
        return false;
    const auto *seq = config.option<ConfigOptionEnum<PrintSequence>>("print_sequence");
    return prime_tower_is_printed(config, seq ? seq->value : PrintSequence::ByLayer, int(plate_filaments(config, bed, p).size()), printable, false);
}

// The prime towers in world mm, as GLCanvas3D::reload_scene shows them: one per plate holding objects, each
// plate index, x, y (front-left corner), width, depth, height; empty when the settings print none.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_wipeTowers(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (g_bundle) {
        const BoundingBoxf bed = bed_box();
        const DynamicPrintConfig base = current_config();
        for (int p = 0; p < plate_count(); ++p) {
            DynamicPrintConfig config = base;
            config.apply(g_plates[p].config);
            if (!has_wipe_tower(config))
                continue;
            if (!plate_prints_tower(config, bed, p))
                continue;
            const TowerBox b = wipe_tower_box(config, p);
            const Vec2d o = plate_origin(bed, p);
            out.insert(out.end(), {float(p), float(b.x + o.x()), float(b.y + o.y()), float(b.w), float(b.d), float(std::max(b.h, 1.))});
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's prime tower drag: puts the current plate's tower at world (x, y) (its front-left corner), kept on the bed.
// One undo step, as Orca's "Move wipe tower".
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setWipeTower(JNIEnv *, jclass, jfloat x, jfloat y)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return;
    push_undo();
    DynamicPrintConfig config = current_config();
    config.apply(g_plates[g_current_plate].config);
    const TowerBox b = wipe_tower_box(config, g_current_plate);
    const BoundingBoxf bed = bed_box();
    const Vec2d o = plate_origin(bed, g_current_plate);
    g_plates[g_current_plate].tower = Vec2d(std::clamp(double(x) - o.x(), bed.min.x(), std::max(bed.min.x(), bed.max.x() - b.w)),
                                         std::clamp(double(y) - o.y(), bed.min.y(), std::max(bed.min.y(), bed.max.y() - b.d)));
}

// Orca's project wipe_tower_x/y lists, one entry per plate, from the towers' current places (for saving and slicing).
void store_wipe_tower_positions()
{
    if (!g_bundle)
        return;
    DynamicPrintConfig config = current_config();
    std::vector<double> xs, ys;
    for (int p = 0; p < plate_count(); ++p) {
        DynamicPrintConfig plate_config = config;
        plate_config.apply(g_plates[p].config);
        const TowerBox b = wipe_tower_box(plate_config, p);
        xs.push_back(b.x);
        ys.push_back(b.y);
    }
    g_bundle->project_config.set_key_value("wipe_tower_x", new ConfigOptionFloats(xs));
    g_bundle->project_config.set_key_value("wipe_tower_y", new ConfigOptionFloats(ys));
}

} // extern "C"
