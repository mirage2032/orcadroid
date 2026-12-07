// Arrange, Fill bed and Auto orient (Orca's ArrangeJob, FillBedJob and OrientJob in slic3r/GUI/Jobs).
#include "orcajni.hpp"

extern "C" {

// Orca's default arrange settings for the current config (init_arrange_params in ArrangeJob.cpp): auto spacing, no rotation.
static arrangement::ArrangeParams arrange_params(const DynamicPrintConfig &config)
{
    Print print;
    print.apply(g_model, config);
    const PrintConfig &pc = print.config();
    auto [skirt_offset, skirt_width] = print.object_skirt_offset();
    (void)skirt_width;

    arrangement::ArrangeParams params;
    params.clearance_height_to_rod = pc.extruder_clearance_height_to_rod.value;
    params.clearance_height_to_lid = pc.extruder_clearance_height_to_lid.value;
    params.clearance_dist_to_rod   = pc.extruder_clearance_dist_to_rod.value;
    params.clearance_radius        = pc.extruder_clearance_radius.value + skirt_offset * 2;
    params.object_skirt_offset     = skirt_offset;
    params.printable_height        = pc.printable_height.value;
    params.nozzle_height           = pc.nozzle_height.value;
    params.align_center            = pc.best_object_pos.value;
    params.is_seq_print            = pc.print_sequence.value == PrintSequence::ByObject;
    params.min_obj_distance        = 0; // "0 means auto spacing", Orca's default
    if (params.is_seq_print)
        params.bed_shrink_x = params.bed_shrink_y = BED_SHRINK_SEQ_PRINT;
    params.compacted_tower = !params.is_seq_print && wipe_tower_sparse_layers_skipped(pc);
    // shortcut: belt printers are not handled.

    return params;
}

// What arrange keeps clear, as fixed items (plate-local): the bed's excluded areas, one box per four points
// (PartPlateList::preprocess_exclude_areas), and the prime tower (ArrangeJob::prepare_wipe_tower). Only on the current
// plate ([all] false), else on every bed as Orca's Arrange all (MAX_NUM_PLATES), with the towers of the plates there are.
// shortcut: the newer bed_exclude_volume regions and the compacted tower's growth are not added.
static void add_arrange_obstacles(const DynamicPrintConfig &config, arrangement::ArrangePolygons &unselected, bool all = false)
{
    int bed_idx = 0;
    auto fixed = [&](const BoundingBoxf &b, const char *name) {
        arrangement::ArrangePolygon ap;
        ap.poly.contour = Polygon({scaled(b.min), {scaled(b.max.x()), scaled(b.min.y())}, scaled(b.max), {scaled(b.min.x()), scaled(b.max.y())}});
        ap.is_virt_object = true;
        ap.bed_idx = bed_idx;
        ap.height = 1;
        ap.name = name;
        ap.itemid = int(unselected.size());
        unselected.push_back(std::move(ap));
    };
    const int beds = all ? 36 : 1; // PartPlateList::MAX_PLATES_COUNT
    for (bed_idx = 0; bed_idx < beds; ++bed_idx) {
        const int plate = all ? bed_idx : g_current_plate;
        if (const auto *area = config.option<ConfigOptionPoints>("bed_exclude_area"))
            for (size_t i = 0; i + 3 < area->values.size(); i += 4)
                fixed(BoundingBoxf({area->values[i], area->values[i + 1], area->values[i + 2], area->values[i + 3]}), "ExcludedRegion");
        if (plate < plate_count() && has_wipe_tower(config)) {
            const TowerBox t = wipe_tower_box(config, plate);
            fixed(BoundingBoxf(Vec2d(t.x, t.y), Vec2d(t.x + t.w, t.y + t.d)), "WipeTower");
            unselected.back().is_wipe_tower = true;
        }
    }
}

// Orca's "Fill bed with copies" / "Fill bed with instances" (FillBedJob): as many copies of the object as fit around
// what is already on the current plate. Returns how many were added; one undo step.
// shortcut: Orca switches to a grid of empty cells above 100 copies; here the arranger always places them.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_fillBed(JNIEnv *env, jclass, jint obj, jboolean asInstances)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty()) {
        throw_java(env, "Bad object index");
        return 0;
    }
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        const BoundingBoxf bed = bed_box();
        const Vec2d origin = plate_origin(bed, g_current_plate);
        const Point shift = scaled<coord_t>(origin);
        ModelObject *mo = g_model.objects[obj];
        // The object's printable instances move freely (priority 1, kept); everything else on the plate stays put.
        arrangement::ArrangePolygons selected, unselected;
        std::vector<ModelInstance *> kept;
        for (ModelObject *o : g_model.objects)
            for (size_t i = 0; i < o->instances.size(); ++i) {
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(o->instances[i], config);
                ap.translation -= shift;
                if (o == mo && o->instances[i]->printable) {
                    ++ap.priority;
                    ap.itemid = int(selected.size());
                    selected.push_back(std::move(ap));
                    kept.push_back(o->instances[i]);
                } else if (plate_of(bed, *o, i) == g_current_plate) {
                    ap.bed_idx = 0;
                    ap.itemid = int(unselected.size());
                    unselected.push_back(std::move(ap));
                }
            }
        if (selected.empty())
            return 0;
        add_arrange_obstacles(config, unselected);
        // The most copies that could fit by area; the arranger keeps those that really do.
        const double sc = scaled<double>(1.) * scaled<double>(1.);
        const ExPolygons grown = offset_ex(selected.front().poly, float(params.min_obj_distance / 2));
        const double item_area = (grown.empty() ? selected.front().poly : grown.front()).area() / sc;
        double fixed_area = selected.size() * item_area;
        for (const auto &ap : unselected)
            fixed_area += ap.poly.area() / sc;
        arrangement::update_arrange_items(selected, unselected, &config, params);
        const Points bedpts = get_shrink_bedpts(&config, params);
        const int candidates = std::max(0, int((Polygon(bedpts).area() / sc - fixed_area) / item_area));
        const arrangement::ArrangePolygon tmpl = selected.front();
        for (int i = 0; i < candidates; ++i) {
            arrangement::ArrangePolygon ap = tmpl;
            ap.priority = 0;
            ap.bed_idx = 36; // PartPlateList::MAX_PLATES_COUNT, as FillBedJob: not on any plate yet
            ap.itemid = -1;
            selected.push_back(std::move(ap));
        }
        bool stop = false;
        params.stopcondition = [&stop] { return stop; };
        params.on_packed = [&stop](const arrangement::ArrangePolygon &ap) { stop = ap.bed_idx > 0 && ap.priority == 0; };
        arrangement::arrange(selected, unselected, bedpts, params);

        int added = 0;
        for (const auto &ap : selected)
            added += ap.priority == 0 && ap.bed_idx == 0;
        if (added == 0)
            return 0;
        push_undo();
        ModelInstance *source = mo->instances.front();
        const size_t old_objects = g_model.objects.size();
        for (size_t k = 0; k < selected.size(); ++k) {
            const arrangement::ArrangePolygon &ap = selected[k];
            if (ap.bed_idx != 0)
                continue;
            const Vec2d t = ap.translation.cast<double>() + scaled<double>(origin);
            if (k < kept.size()) // the object's own instances come first and keep their order
                kept[k]->apply_arrange_result(t, ap.rotation);
            else if (asInstances)
                mo->add_instance(*source)->apply_arrange_result(t, ap.rotation);
            else {
                ModelObject *copy = g_model.add_object(*mo);
                copy->name = mo->name + " " + std::to_string(g_model.objects.size() - old_objects);
                copy->clear_instances();
                copy->add_instance(*source)->apply_arrange_result(t, ap.rotation);
                copy->invalidate_bounding_box();
            }
        }
        mo->invalidate_bounding_box();
        return added;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Orca's plate menu "Arrange current plate": the instances on the current plate, arranged on it alone.
// Returns how many did not fit (left where they were).
static jint arrange_on_plate(JNIEnv *env, const std::vector<bool> *chosen);

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrangePlate(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return arrange_on_plate(env, nullptr);
}

// Orca's "Arrange selection" (Shift+A): the given objects arranged on the current plate around what else is on it.
// Returns how many did not fit.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrangeObjects(JNIEnv *env, jclass, jintArray objs)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<bool> chosen(g_model.objects.size(), false);
    std::vector<jint> idx(env->GetArrayLength(objs));
    env->GetIntArrayRegion(objs, 0, jsize(idx.size()), idx.data());
    for (jint i : idx)
        if (i >= 0 && size_t(i) < chosen.size())
            chosen[i] = true;
    return arrange_on_plate(env, &chosen);
}

// Arranges on the current plate: every instance on it (chosen == null), or the chosen objects' instances with the
// plate's other instances as fixed obstacles.
static jint arrange_on_plate(JNIEnv *env, const std::vector<bool> *chosen)
{
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        const BoundingBoxf bed = bed_box();
        const Vec2d origin = plate_origin(bed, g_current_plate);
        arrangement::ArrangePolygons selected, unselected;
        std::vector<ModelInstance *> instances;
        for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
            ModelObject *mo = g_model.objects[oi];
            const bool pick = chosen && (*chosen)[oi];
            for (size_t i = 0; i < mo->instances.size(); ++i) {
                const bool on_plate = plate_of(bed, *mo, i) == g_current_plate;
                if (!pick && !on_plate)
                    continue;
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(mo->instances[i], config);
                ap.translation -= scaled<coord_t>(origin);
                if (chosen && !pick) {
                    ap.bed_idx = 0; // fixed obstacle
                    unselected.push_back(std::move(ap));
                    continue;
                }
                ap.itemid = int(selected.size());
                selected.push_back(std::move(ap));
                instances.push_back(mo->instances[i]);
            }
        }
        if (selected.empty())
            return 0;
        add_arrange_obstacles(config, unselected);
        push_undo();
        arrangement::update_arrange_items(selected, unselected, &config, params);
        arrangement::arrange(selected, unselected, get_shrink_bedpts(&config, params), params);
        int misfits = 0;
        for (size_t i = 0; i < selected.size(); ++i) {
            const arrangement::ArrangePolygon &ap = selected[i];
            if (ap.bed_idx != 0) {
                ++misfits;
                continue;
            }
            instances[i]->apply_arrange_result(ap.translation.cast<double>() + scaled<double>(origin), ap.rotation);
            instances[i]->get_object()->invalidate_bounding_box();
        }
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return misfits;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Arranges every object on the bed, as Orca's Arrange (A) with its default settings: auto spacing,
// no rotation. Mirrors init_arrange_params() and ArrangeJob::process() in slic3r/GUI/Jobs/ArrangeJob.cpp.
// Returns how many objects could not be placed on any plate.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_arrange(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    push_undo();
    try {
        const DynamicPrintConfig config = current_config();
        arrangement::ArrangeParams params = arrange_params(config);
        arrangement::ArrangePolygons selected, unselected;
        ModelInstancePtrs instances;
        for (ModelObject *mo : g_model.objects)
            for (ModelInstance *mi : mo->instances) {
                arrangement::ArrangePolygon ap = get_instance_arrange_poly(mi, config);
                ap.itemid = int(selected.size());
                selected.push_back(std::move(ap));
                instances.push_back(mi);
            }
        add_arrange_obstacles(config, unselected, true);
        arrangement::update_arrange_items(selected, unselected, &config, params);
        const Points bed = get_shrink_bedpts(&config, params);
        arrangement::arrange(selected, unselected, bed, params);

        // Orca's Arrange all: bed k of the result is plate k, with plates added as needed.
        int misfits = 0, beds = 1;
        for (const arrangement::ArrangePolygon &ap : selected)
            beds = std::max(beds, ap.bed_idx + 1);
        if (beds > plate_count())
            set_plate_count(beds);
        const BoundingBoxf plate_bed = bed_box();
        for (size_t i = 0; i < selected.size(); ++i) {
            arrangement::ArrangePolygon &ap = selected[i];
            if (ap.bed_idx < 0) {
                ++misfits;
                continue; // could not be placed at all: leave it where it was
            }
            // Arrange works in scaled coordinates, relative to its own bed.
            const Vec2d t = ap.translation.cast<double>() + scaled<double>(plate_origin(plate_bed, ap.bed_idx));
            instances[i]->apply_arrange_result(t, ap.rotation);
            instances[i]->get_object()->invalidate_bounding_box();
        }
        for (ModelObject *mo : g_model.objects)
            mo->ensure_on_bed();
        return misfits;
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

// Auto-orients one object (obj >= 0), all (-1) or those on the current plate (-2, Orca's "Auto rotate current plate"), as Orca's Orient with its default "minimize support area".
// Mirrors OrientJob::process() and get_orient_mesh() in slic3r/GUI/Jobs/OrientJob.cpp.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_orient(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj >= int(g_model.objects.size()))
        return throw_java(env, "Bad object index");
    push_undo();
    try {
        const DynamicPrintConfig config = current_config();
        orientation::OrientMeshs selected, unselected;
        const BoundingBoxf bed = bed_box();
        for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
            ModelObject *mo = g_model.objects[oi];
            for (size_t ii = 0; ii < mo->instances.size(); ++ii) {
                ModelInstance *mi = mo->instances[ii];
                orientation::OrientMesh om;
                om.name = mo->name;
                om.mesh = mo->mesh();
                om.overhang_angle = mo->config.has("support_threshold_angle") ? mo->config.opt_int("support_threshold_angle")
                                                                              : config.opt_int("support_threshold_angle");
                if (config.has("fan_direction") && config.has("auxiliary_fan")) {
                    const FanDirection dir = config.option<ConfigOptionEnum<FanDirection>>("fan_direction")->value;
                    if (dir == FanDirection::fdUndefine || !config.opt_bool("auxiliary_fan"))
                        om.cooling_direction = {0, 0, 0};
                    else {
                        om.cooling_direction = {dir == FanDirection::fdRight ? 1.f : -1.f, 0, 0};
                        om.has_cooling_fan = true;
                    }
                }
                om.setter = [mi](const orientation::OrientMesh &p) {
                    mi->rotate(p.rotation_matrix);
                    mi->rotate(p.rotation_matrix_vertical);
                    mi->get_object()->invalidate_bounding_box();
                    mi->get_object()->ensure_on_bed();
                };
                const bool chosen = obj == -1 || int(oi) == obj || (obj == -2 && plate_of(bed, *mo, ii) == g_current_plate);
                (chosen ? selected : unselected).push_back(std::move(om));
            }
        }
        // setMinimalSupportAreaPrams() in OrientJob.cpp: Orca's default orient settings (min_area = true).
        orientation::OrientParams params;
        params.TAR_A = 0.015f; params.TAR_B = 0.177f; params.RELATIVE_F = 20; params.CONTOUR_F = 0.5f;
        params.BOTTOM_F = 2.5f; params.BOTTOM_HULL_F = 0.1f; params.TAR_C = 0.1f; params.TAR_D = 1;
        params.TAR_E = 0.0115f; params.FIRST_LAY_H = 0.2f; params.VECTOR_TOL = -0.00083f; params.NEGL_FACE_SIZE = 0.01f;
        params.ASCENT = -0.5f; params.PLAFOND_ADV = 0.0599f; params.CONTOUR_AMOUNT = 0.0182427f; params.OV_H = 2.574f;
        params.height_offset = 2.3728f; params.height_log = 0.041375f; params.height_log_k = 1.9325457f;
        params.LAF_MAX = 0.999f; params.LAF_MIN = 0.97f; params.TAR_LAF = 0.001f; params.TAR_PROJ_AREA = 0.1f;
        params.BOTTOM_MIN = 0.1f; params.BOTTOM_MAX = 2000; params.height_to_bottom_hull_ratio_MIN = 1;
        params.BOTTOM_HULL_MAX = 2000; params.APPERANCE_FACE_SUPP = 3; params.overhang_angle = 60.f;
        params.use_low_angle_face = true; params.min_volume = false; params.parallel = true;
        // orient() calls both unconditionally, as Orca's job always sets them.
        params.progressind = [](unsigned, std::string) {};
        params.stopcondition = [] { return false; };
        orientation::orient(selected, unselected, params);
        for (orientation::OrientMesh &om : selected)
            om.apply();
    } catch (const std::exception &e) {
        throw_java(env, e.what());
    }
}

} // extern "C"
