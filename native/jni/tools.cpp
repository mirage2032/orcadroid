// The editing tools (Orca's Gizmos): simplify, boolean, primitives, cut, picking, painting, measure, text and SVG
// emboss, brim ears.
#include "orcajni.hpp"

extern "C" {

// ---- Simplify (Orca's GLGizmoSimplify): its_quadric_edge_collapse on the object's first part, previewed before Apply.
struct Simplified { ObjectID object; int vol = -1; indexed_triangle_set its; };
static std::optional<Simplified> g_simplified;

static void append_triangles(std::vector<float> &out, const indexed_triangle_set &its, const Transform3f &m)
{
    for (const stl_triangle_vertex_indices &f : its.indices) {
        const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], c = m * its.vertices[f[2]];
        const Vec3f n = (b - a).cross(c - a).normalized();
        for (const Vec3f *v : {&a, &b, &c})
            out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z()});
    }
}

// Simplifies object obj's first part into a preview: by quadric error (maxError >= 0, Orca's detail levels) or down to
// wantedCount triangles (Orca's decimate ratio). Returns triangles before and after, then the object's mesh as getMesh
// gives it with the simplified part in. Runs without the model lock; call it off the UI thread.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_simplify(JNIEnv *env, jclass, jint obj, jfloat maxError, jint wantedCount)
{
    Simplified s;
    std::vector<std::pair<indexed_triangle_set, Transform3f>> parts;
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        if (obj < 0 || size_t(obj) >= g_model.objects.size()) {
            throw_java(env, "Bad object index");
            return nullptr;
        }
        const ModelObject &mo = *g_model.objects[obj];
        s.object = mo.id();
        for (size_t v = 0; v < mo.volumes.size(); ++v)
            if (mo.volumes[v]->is_model_part()) {
                if (s.vol < 0) {
                    s.vol = int(v);
                    s.its = mo.volumes[v]->mesh().its;
                }
                parts.emplace_back(mo.volumes[v]->mesh().its, mo.volumes[v]->get_matrix().cast<float>());
            }
    }
    if (s.vol < 0)
        return env->NewFloatArray(0);
    const size_t before = s.its.indices.size();
    float max_error = maxError >= 0.f ? maxError : std::numeric_limits<float>::max();
    its_quadric_edge_collapse(s.its, maxError >= 0.f ? 0 : uint32_t(std::max(wantedCount, 0)), &max_error);
    std::vector<float> out{float(before), float(s.its.indices.size())};
    for (size_t i = 0; i < parts.size(); ++i)
        append_triangles(out, i == 0 ? s.its : parts[i].first, parts[i].second);
    {
        std::lock_guard<std::mutex> lock(g_mutex);
        g_simplified = std::move(s);
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's Apply: the last preview of object obj becomes its part's mesh (GLGizmoSimplify::apply_simplify).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_simplifyApply(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || !g_simplified || g_simplified->object != g_model.objects[obj]->id())
        return throw_java(env, "Nothing to apply");
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *mv = mo.volumes[g_simplified->vol];
    // apply_simplify: painting remapped with keep_painting, else the object's painting cleared (clear_before_change_mesh),
    // since facet indices of the old mesh mean nothing on the new one.
    const auto saved = g_keep_painting ? mv->save_painting() : std::nullopt;
    if (!g_keep_painting)
        for (ModelVolume *v : mo.volumes)
            v->reset_extra_facets();
    mv->set_mesh(std::move(g_simplified->its));
    mv->restore_painting(saved);
    g_simplified.reset();
    mv->calculate_convex_hull();
    mv->invalidate_convex_hull_2d();
    mv->set_new_unique_id();
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
}

// ---- Mesh boolean (Orca's GLGizmoMeshBoolean): two volumes of one object through mcut; op 0 union, 1 difference
// (source minus tool), 2 intersection. The result replaces the source volume; the tool is deleted when deleteTool
// (always for union, as in Orca).
// shortcut: the result is unpainted; Orca remaps both inputs' painting onto it with keep_painting.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_meshBoolean(JNIEnv *env, jclass, jint obj, jint src, jint tool, jint op, jboolean deleteTool)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject &mo = *g_model.objects[obj];
    if (src < 0 || tool < 0 || src == tool || size_t(std::max(src, tool)) >= mo.volumes.size())
        return throw_java(env, "Pick two different parts");
    static const char *ops[] = {"UNION", "A_NOT_B", "INTERSECTION"};
    static const char *suffix[] = {"union", "difference", "intersection"};
    if (op < 0 || op > 2)
        return throw_java(env, "Bad operation");
    const ModelVolume &sv = *mo.volumes[src], &tv = *mo.volumes[tool];
    TriangleMesh a = sv.mesh(), b = tv.mesh();
    a.transform(sv.get_matrix());
    b.transform(tv.get_matrix());
    std::vector<TriangleMesh> results;
    try {
        MeshBoolean::mcut::make_boolean(a, b, results, ops[op]);
    } catch (const std::exception &e) {
        return throw_java(env, (std::string("Boolean failed: ") + e.what()).c_str());
    }
    if (results.empty() || results.front().empty())
        // Orca's warning text for an empty result.
        return throw_java(env, "Unable to perform boolean operation on model meshes. Only positive parts will be kept. You may fix the meshes and try again.");
    push_undo();
    const bool sinking = mo.instance_bounding_box(0).min.z() < SINKING_Z_THRESHOLD;
    ModelVolume *nv = mo.add_volume(std::move(results.front()));
    // shortcut: Orca also sets the source's offset here, which shifts the result when the centres differ; the
    // centred mesh's own offset keeps it in place.
    nv->name = sv.name + " - " + suffix[op];
    nv->set_new_unique_id();
    nv->config.apply(sv.config);
    nv->set_type(sv.type());
    nv->set_material_id(sv.material_id());
    std::swap(mo.volumes[src], mo.volumes.back());
    mo.delete_volume(mo.volumes.size() - 1);
    if (deleteTool || op == 0)
        mo.delete_volume(size_t(tool));
    mo.invalidate_bounding_box();
    // Orca leaves this commented out, but its object-list delete puts the object back on the bed; without it a tool
    // that reached below the part leaves the result floating ("empty first layer").
    if (!sinking)
        mo.ensure_on_bed();
}

// Orca's colours for the volumes that are not printed as they are (GLVolume::MODEL_MIDIFIER_COL and friends).
static std::array<float, 4> volume_color(ModelVolumeType t)
{
    switch (t) {
    case ModelVolumeType::NEGATIVE_VOLUME: return {0.3f, 0.3f, 0.3f, 0.4f};
    case ModelVolumeType::SUPPORT_ENFORCER: return {0.3f, 0.3f, 1.0f, 0.4f};
    case ModelVolumeType::SUPPORT_BLOCKER: return {1.0f, 0.3f, 0.3f, 0.4f};
    default: return {1.0f, 1.0f, 0.0f, 0.6f}; // modifiers (seam modifiers: shortcut, one colour for all six)
    }
}

// Modifiers, negative parts and support blockers/enforcers of object obj, drawn translucent over it as Orca does:
// unindexed triangles in object coordinates, 10 floats per vertex (position, normal, RGBA).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getVolumeOverlay(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (const ModelVolume *mv : g_model.objects[obj]->volumes) {
            if (mv->is_model_part())
                continue;
            const Transform3f m = mv->get_matrix().cast<float>();
            const std::array<float, 4> c = volume_color(mv->type());
            const indexed_triangle_set &its = mv->mesh().its;
            for (const stl_triangle_vertex_indices &f : its.indices) {
                const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                const Vec3f n = (b - a).cross(d - a).normalized();
                for (const Vec3f *v : {&a, &b, &d})
                    out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), c[0], c[1], c[2], c[3]});
            }
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Triangles of some of an object's volumes (object coordinates, like getVolumeOverlay), each volume in its RGBA from
// [colors] (4 floats per listed volume): the parts Orca's Mesh Boolean gizmo highlights.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_volumeHighlight(JNIEnv *env, jclass, jint obj, jintArray vols, jfloatArray colors)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const jsize n = env->GetArrayLength(vols);
    std::vector<jint> v(n);
    std::vector<jfloat> col(4 * n);
    env->GetIntArrayRegion(vols, 0, n, v.data());
    if (env->GetArrayLength(colors) >= 4 * n)
        env->GetFloatArrayRegion(colors, 0, 4 * n, col.data());
    if (obj >= 0 && size_t(obj) < g_model.objects.size())
        for (jsize k = 0; k < n; ++k) {
            const ModelObject &mo = *g_model.objects[obj];
            if (v[k] < 0 || size_t(v[k]) >= mo.volumes.size())
                continue;
            const ModelVolume &mv = *mo.volumes[v[k]];
            const Transform3f m = mv.get_matrix().cast<float>();
            const indexed_triangle_set &its = mv.mesh().its;
            for (const stl_triangle_vertex_indices &f : its.indices) {
                const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                const Vec3f nn = (b - a).cross(d - a).normalized();
                for (const Vec3f *p : {&a, &b, &d})
                    out.insert(out.end(), {p->x(), p->y(), p->z(), nn.x(), nn.y(), nn.z(), col[4 * k], col[4 * k + 1], col[4 * k + 2], col[4 * k + 3]});
            }
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ObjectList's create_mesh with primitive_size_fields' defaults (10 % of the bed's larger side,
// get_size_proportional_to_max_bed_size(0.1)); empty for an unknown shape.
static TriangleMesh primitive_mesh(const std::string &name)
{
    const BoundingBoxf bed(current_config().option<ConfigOptionPoints>("printable_area")->values);
    const double side = 0.1 * std::max(bed.size().x(), bed.size().y());
    auto step = [](double r) { return std::clamp(2. * std::acos(1. - std::min(1., 0.002 / r)), 2. * PI / 720., 2. * PI / 16.); };
    if (name == "Cube")
        return TriangleMesh(its_make_cube(side, side, side));
    if (name == "Cylinder")
        return TriangleMesh(its_make_cylinder(0.5 * side, side, step(0.5 * side)));
    if (name == "Disc")
        return TriangleMesh(its_make_cylinder(0.5 * side, 0.2, step(0.5 * side)));
    if (name == "Sphere")
        return TriangleMesh(its_make_sphere(0.5 * side, step(0.5 * side)));
    if (name == "Cone")
        return TriangleMesh(its_make_cone(0.5 * side, side, step(0.5 * side)));
    if (name == "Torus") {
        const double tube = 0.5 * 0.25 * side, radius = 0.5 * 0.75 * side + tube;
        return TriangleMesh(its_make_torus(radius, tube, step(radius + tube), step(tube)));
    }
    return {};
}

// Orca's "Add Primitive" on an empty spot (ObjectList::load_shape_object, default size, no size dialog): a new object
// of that shape in a free spot of the current plate. Returns its index.
// shortcut: Orca also turns non-cube shapes for cooling (orient_for_cooling with fan_direction); not done here.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addPrimitive(JNIEnv *env, jclass, jstring shape)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const std::string name = to_string(env, shape);
    TriangleMesh mesh = primitive_mesh(name);
    if (mesh.empty()) {
        throw_java(env, "Unknown shape");
        return -1;
    }
    push_undo();
    const BoundingBoxf3 bb = mesh.bounding_box();
    ModelObject *mo = g_model.add_object();
    mo->name = name;
    mo->add_instance();
    mo->add_volume(std::move(mesh))->name = name;
    mo->config.set_key_value("extruder", new ConfigOptionInt(1));
    mo->invalidate_bounding_box();
    mo->translate(-bb.center());
    mo->ensure_on_bed();
    place_free(*mo, 0);
    return jint(g_model.objects.size() - 1);
}

// Orca's "Add Part / Negative Part / Modifier / Support Blocker / Support Enforcer" > shape, as
// ObjectList::load_generic_subobject with the primitive's default size (no size dialog): placed against the
// object's right side, on its bottom. Returns the new volume's index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addVolume(JNIEnv *env, jclass, jint obj, jint type, jstring shape)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || type < 0 || type > int(ModelVolumeType::SUPPORT_ENFORCER)) {
        throw_java(env, "Bad object or volume type");
        return -1;
    }
    const std::string name = to_string(env, shape);
    ModelObject &mo = *g_model.objects[obj];
    const BoundingBoxf3 ibb = mo.instance_bounding_box(0);
    TriangleMesh mesh = primitive_mesh(name);
    if (mesh.empty()) {
        throw_java(env, "Unknown shape");
        return -1;
    }
    push_undo();
    ModelVolume *nv = mo.add_volume(std::move(mesh), ModelVolumeType(type));
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d inv = mi.get_transformation().get_matrix_no_offset().inverse();
    nv->set_transformation(Geometry::Transformation(inv));
    const BoundingBoxf3 mesh_bb = nv->mesh().bounding_box();
    const Vec3d offset = Vec3d(ibb.max.x(), ibb.min.y(), ibb.min.z()) + 0.5 * mesh_bb.size() - mi.get_offset();
    nv->set_offset(inv * offset);
    nv->name = "Generic-" + name;
    int extruder = 0;
    if (nv->is_model_part() && mo.config.has("extruder"))
        extruder = mo.config.opt_int("extruder");
    nv->config.set_key_value("extruder", new ConfigOptionInt(extruder));
    nv->source.is_from_builtin_objects = true;
    // Orca keeps parts first, then negative parts, modifiers and support volumes (sort_volumes on "order_volumes").
    mo.sort_volumes(true);
    mo.invalidate_bounding_box();
    if (nv->is_model_part())
        mo.ensure_on_bed();
    const auto it = std::find(mo.volumes.begin(), mo.volumes.end(), nv);
    return jint(it - mo.volumes.begin());
}

// GLGizmoCut3D's update_object_cut_id (a free function in the gizmo file, copied): the pieces of a full cut stay
// linked as one cut object, counting dowels as pieces.
static void update_object_cut_id(CutObjectBase &cut_id, ModelObjectCutAttributes attributes, const int dowels_count)
{
    using A = ModelObjectCutAttribute;
    if (!attributes.has(A::KeepUpper) || !attributes.has(A::KeepLower) || attributes.has(A::InvalidateCutInfo))
        return;
    if (cut_id.id().invalid())
        cut_id.init();
    int cut_obj_cnt = -1;
    if (attributes.has(A::KeepUpper)) cut_obj_cnt++;
    if (attributes.has(A::KeepLower)) cut_obj_cnt++;
    if (attributes.has(A::CreateDowels)) cut_obj_cnt += dowels_count;
    if (cut_obj_cnt > 0)
        cut_id.increase_check_sum(size_t(cut_obj_cnt));
}

// GLGizmoCut3D::get_connector_mesh: a unit connector of the given kind (Snap uses the gizmo's proportions).
static indexed_triangle_set connector_mesh(const CutConnectorAttributes &a)
{
    const int sectors = a.shape == CutConnectorShape::Triangle ? 3 : a.shape == CutConnectorShape::Square ? 4 :
                        a.shape == CutConnectorShape::Hexagon  ? 6 : 360;
    if (a.type == CutConnectorType::Snap)
        return its_make_snap(1.0, 1.0, 0.3f, 0.15f);
    if (a.style == CutConnectorStyle::Prism)
        return its_make_cylinder(1.0, 1.0, 2 * PI / sectors);
    if (a.type == CutConnectorType::Plug)
        return its_make_frustum(1.0, 1.0, 2 * PI / sectors);
    return its_make_frustum_dowel(1.0, 1.0, sectors);
}

// GLGizmoCut3D::apply_connectors_in_model + apply_cut_connectors: each connector becomes a negative volume that Cut
// turns into a plug on one half and a hole in the other (or a separate dowel). Returns the dowel count.
static int apply_connectors(ModelObject &mo, const Vec3d &cut_normal)
{
    int dowels = 0;
    size_t id = mo.cut_id.connectors_cnt();
    for (CutConnector &c : mo.cut_connectors) {
        if (c.attribs.type == CutConnectorType::Dowel) {
            if (c.attribs.style == CutConnectorStyle::Prism)
                c.height *= 2;
            ++dowels;
        } else
            c.pos += cut_normal * 0.5 * double(c.height); // the plug's centre is half its height above the plane
        ModelVolume *v = mo.add_volume(TriangleMesh(connector_mesh(c.attribs)), ModelVolumeType::NEGATIVE_VOLUME);
        v->set_transformation(Geometry::translation_transform(c.pos) * c.rotation_m *
                              Geometry::rotation_transform(-c.z_angle * Vec3d::UnitZ()) *
                              Geometry::scale_transform(Vec3d(c.radius, c.radius, c.height)));
        v->cut_info = {c.attribs.type, c.radius_tolerance, c.height_tolerance};
        v->name = "Connector-" + std::to_string(++id);
    }
    mo.cut_id.increase_connectors_cnt(mo.cut_connectors.size());
    mo.cut_connectors.clear();
    return dowels;
}

/*
 * Orca's cut (GLGizmoCut3D::perform_cut) by the plane through world point c, turned rx, ry, rz. flags: CUT_* bits.
 * connectors: world x, y, z per connector on the plane; conn = size, depth, size tolerance, depth tolerance (mm, as the
 * gizmo's fields), rotation degrees; kind = type, style, shape (Orca's enums). groove (tongue and groove mode, else
 * empty) = depth, width, flap angle°, groove angle°, count, gap. Returns the number of resulting objects.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_cutObject(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy, jfloat cz,
                                                           jfloat rx, jfloat ry, jfloat rz, jint flags, jfloatArray jconnectors,
                                                           jfloatArray jconn, jintArray jkind, jfloatArray jgroove)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return throw_java(env, "Bad object index"), 0;
    std::vector<float> connectors(env->GetArrayLength(jconnectors)), groove(env->GetArrayLength(jgroove));
    env->GetFloatArrayRegion(jconnectors, 0, jsize(connectors.size()), connectors.data());
    env->GetFloatArrayRegion(jgroove, 0, jsize(groove.size()), groove.data());
    float conn[5];
    jint kind[3];
    env->GetFloatArrayRegion(jconn, 0, 5, conn);
    env->GetIntArrayRegion(jkind, 0, 3, kind);
    const bool with_groove = groove.size() >= 6, has_connectors = !with_groove && connectors.size() >= 3;
    if (!has_connectors && (flags & 3) == 0)
        return throw_java(env, "Keep the upper part, the lower part or both"), 0;
    try {
        push_undo();
        ModelObject *mo = g_model.objects[obj];
        const Vec3d offset = mo->instances.front()->get_offset();
        const Transform3d rotation = Geometry::rotation_transform(Vec3d(rx, ry, rz));
        // Orca's connectors are in instance coordinates without the offset, like the cut matrix.
        for (size_t i = 0; has_connectors && i + 2 < connectors.size(); i += 3)
            mo->cut_connectors.emplace_back(Vec3d(connectors[i], connectors[i + 1], connectors[i + 2]) - offset, rotation,
                                            conn[0] * 0.5f, conn[1], conn[2] * 0.5f, conn[3], float(conn[4] * PI / 180.),
                                            CutConnectorAttributes(CutConnectorType(kind[0]), CutConnectorStyle(kind[1]),
                                                                   CutConnectorShape(kind[2])));
        const int dowels = has_connectors ? apply_connectors(*mo, rotation * Vec3d::UnitZ()) : 0;
        using A = ModelObjectCutAttribute;
        // With connectors Orca keeps both halves as objects, whatever the checkboxes say.
        ModelObjectCutAttributes attributes = only_if(has_connectors || (flags & 1), A::KeepUpper) |
                                              only_if(has_connectors || (flags & 2), A::KeepLower) |
                                              only_if(!has_connectors && (flags & 4), A::KeepAsParts) |
                                              only_if(flags & 8, A::PlaceOnCutUpper) | only_if(flags & 16, A::PlaceOnCutLower) |
                                              only_if(flags & 32, A::FlipUpper) | only_if(flags & 64, A::FlipLower) |
                                              only_if(dowels > 0, A::CreateDowels) |
                                              only_if(!has_connectors && !with_groove && mo->cut_id.id().invalid(), A::InvalidateCutInfo) |
                                              only_if(g_keep_painting, A::KeepPaint);
        update_object_cut_id(mo->cut_id, attributes, dowels);
        const Transform3d m = Geometry::translation_transform(Vec3d(cx, cy, cz) - offset) * rotation;
        Cut cut(mo, 0, m, attributes);
        const ModelObjectPtrs *pieces;
        if (with_groove) {
            Cut::Groove g;
            g.depth = g.depth_init = groove[0];
            g.width = g.width_init = groove[1];
            g.flaps_angle = g.flaps_angle_init = float(groove[2] * PI / 180.);
            g.angle = g.angle_init = float(groove[3] * PI / 180.);
            // GLGizmoCut3D::m_radius: the radius of the object's bounding box.
            pieces = &cut.perform_with_groove(g, rotation, std::max(1, int(groove[4])), groove[5],
                                              float(mo->instance_bounding_box(0).radius()));
        } else
            pieces = &cut.perform_with_plane();
        // shortcut: Orca offers to repair open edges left by the cut (CGAL); not done here.
        // apply_cut_object_to_model(): the pieces replace the object (copies: the Cut owns its results).
        for (const ModelObject *p : *pieces)
            g_model.add_object(*p)->ensure_on_bed();
        g_model.delete_object(size_t(obj));
        return jint(pieces->size());
    } catch (const std::exception &e) {
        // The connectors were already added to the object: put back the model as it was before the cut.
        g_model = std::move(g_undo.back().model);
        g_generation = g_undo.back().generation;
        g_undo.pop_back();
        throw_java(env, e.what());
        return 0;
    }
}

// Dovetail preview, as Orca's cut gizmo shows the tongue and groove before cutting: the groove cut of a copy of obj
// (cutObject's plane and groove arguments, both halves kept as they are). Returns [upper float count, upper triangles...,
// lower triangles...], each vertex x y z nx ny nz in obj's object coordinates (before its instance transformation).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_groovePreview(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy, jfloat cz,
                                                                     jfloat rx, jfloat ry, jfloat rz, jfloatArray jgroove)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out{0.f};
    std::vector<float> groove(env->GetArrayLength(jgroove));
    env->GetFloatArrayRegion(jgroove, 0, jsize(groove.size()), groove.data());
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty() || groove.size() < 6)
        return env->NewFloatArray(0);
    try {
        Model scratch;
        ModelObject *mo = scratch.add_object(*g_model.objects[obj]);
        const Transform3d to_object = mo->instances.front()->get_matrix().inverse();
        const Vec3d offset = mo->instances.front()->get_offset();
        const Transform3d rotation = Geometry::rotation_transform(Vec3d(rx, ry, rz));
        const Vec3d normal = rotation * Vec3d::UnitZ();
        using A = ModelObjectCutAttribute;
        Cut cut(mo, 0, Geometry::translation_transform(Vec3d(cx, cy, cz) - offset) * rotation, A::KeepUpper | A::KeepLower);
        Cut::Groove g;
        g.depth = g.depth_init = groove[0];
        g.width = g.width_init = groove[1];
        g.flaps_angle = g.flaps_angle_init = float(groove[2] * PI / 180.);
        g.angle = g.angle_init = float(groove[3] * PI / 180.);
        const ModelObjectPtrs &pieces = cut.perform_with_groove(g, rotation, std::max(1, int(groove[4])), groove[5],
                                                                float(mo->instance_bounding_box(0).radius()));
        std::vector<float> halves[2]; // upper, lower
        for (const ModelObject *p : pieces) {
            const Transform3d inst = p->instances.front()->get_matrix();
            const bool upper = normal.dot(p->instance_bounding_box(0).center() - Vec3d(cx, cy, cz)) > 0.;
            for (const ModelVolume *mv : p->volumes) {
                if (!mv->is_model_part())
                    continue;
                const Transform3f m = (to_object * inst * mv->get_matrix()).cast<float>();
                const indexed_triangle_set &its = mv->mesh().its;
                for (const stl_triangle_vertex_indices &f : its.indices) {
                    const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                    const Vec3f n = (b - a).cross(d - a).normalized();
                    for (const Vec3f *v : {&a, &b, &d})
                        halves[upper ? 0 : 1].insert(halves[upper ? 0 : 1].end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z()});
                }
            }
        }
        out[0] = float(halves[0].size());
        out.insert(out.end(), halves[0].begin(), halves[0].end());
        out.insert(out.end(), halves[1].begin(), halves[1].end());
    } catch (const std::exception &) {
        return env->NewFloatArray(0); // no preview for a plane the groove does not fit; the cut itself reports why
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// The world point where the ray meets the cut plane (through c, turned rx, ry, rz), if it lies inside obj's cross-section
// there (Orca ignores clicks outside the cut contours); else empty.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_cutPlanePoint(JNIEnv *env, jclass, jint obj, jfloat cx, jfloat cy,
                                                                     jfloat cz, jfloat rx, jfloat ry, jfloat rz, jfloat ox, jfloat oy,
                                                                     jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    jfloatArray none = env->NewFloatArray(0);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || g_model.objects[obj]->instances.empty())
        return none;
    const Transform3d rot = Geometry::rotation_transform(Vec3d(rx, ry, rz));
    const Vec3d n = rot * Vec3d::UnitZ(), c(cx, cy, cz), o(ox, oy, oz), d(dx, dy, dz);
    const double den = n.dot(d);
    if (std::abs(den) < 1e-9)
        return none;
    const Vec3d p = o + (n.dot(c - o) / den) * d;
    // Inside the section when a ray along the plane from p crosses the object's parts an odd number of times.
    const Vec3d dir = rot * Vec3d(0.8017, 0.5977, 0.).normalized(); // an odd direction, to miss edges and vertices
    const ModelObject &mo = *g_model.objects[obj];
    int crossings = 0;
    for (const ModelVolume *v : mo.volumes) {
        if (!v->is_model_part())
            continue;
        const Transform3d inv = (mo.instances.front()->get_matrix() * v->get_matrix()).inverse();
        const Vec3d lo = inv * p, ld = inv.linear() * dir;
        const indexed_triangle_set &its = v->mesh().its;
        for (const stl_triangle_vertex_indices &f : its.indices) {
            const Vec3d a = its.vertices[f[0]].cast<double>(), e1 = its.vertices[f[1]].cast<double>() - a,
                        e2 = its.vertices[f[2]].cast<double>() - a, q = ld.cross(e2);
            const double det = e1.dot(q);
            if (std::abs(det) < 1e-12)
                continue;
            const Vec3d s = lo - a;
            const double u = s.dot(q) / det;
            if (u < 0. || u > 1.)
                continue;
            const Vec3d r = s.cross(e1);
            const double w = ld.dot(r) / det;
            if (w < 0. || u + w > 1.)
                continue;
            if (e2.dot(r) / det > 0.)
                ++crossings;
        }
    }
    if (crossings % 2 == 0)
        return none;
    const float out[3] = {float(p.x()), float(p.y()), float(p.z())};
    jfloatArray arr = env->NewFloatArray(3);
    env->SetFloatArrayRegion(arr, 0, 3, out);
    return arr;
}

// Volume vol's position in world coordinates (instance 0), as Orca's part manipulation panel shows it.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_getVolumePosition(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float out[3] = {0, 0, 0};
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const Vec3d p = mo.instances.front()->get_matrix() * mo.volumes[vol]->get_offset();
        for (int i = 0; i < 3; ++i)
            out[i] = float(p[i]);
    }
    jfloatArray arr = env->NewFloatArray(3);
    env->SetFloatArrayRegion(arr, 0, 3, out);
    return arr;
}

// Moves volume vol to a world position; a moved part puts the object back on the bed.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_setVolumePosition(JNIEnv *env, jclass, jint obj, jint vol, jfloat x, jfloat y, jfloat z)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size())
        return throw_java(env, "Bad object or volume index");
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    mo.volumes[vol]->set_offset(mo.instances.front()->get_matrix().inverse() * Vec3d(x, y, z));
    mo.invalidate_bounding_box();
    if (mo.volumes[vol]->is_model_part())
        mo.ensure_on_bed();
}

// Deletes volume vol; the object's last part cannot go, as in Orca (delete the object instead).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_deleteVolume(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject &mo = *g_model.objects[obj];
    if (vol < 0 || size_t(vol) >= mo.volumes.size())
        return throw_java(env, "Bad volume index");
    const bool part = mo.volumes[vol]->is_model_part();
    if (part && std::count_if(mo.volumes.begin(), mo.volumes.end(), [](const ModelVolume *v) { return v->is_model_part(); }) == 1)
        return throw_java(env, "An object needs at least one part");
    push_undo();
    mo.delete_volume(size_t(vol));
    mo.invalidate_bounding_box();
    if (part)
        mo.ensure_on_bed();
}

// Orca's "Replace with 3D file" (Plater::priv::replace_volume_with_stl): the volume's mesh comes from [path], keeping
// its settings, type, filament, transformation and the object's place; a file of more than one volume is refused, with
// Orca's message. Painting is remapped onto the new mesh with Orca's "keep_painting" preference, else carried over facet
// by facet (Orca's default). One undo step.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_replaceVolume(JNIEnv *env, jclass, jint obj, jint vol, jstring jpath, jboolean keepPainting)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    ModelObject *old_object = g_model.objects[obj];
    if (vol < 0 || size_t(vol) >= old_object->volumes.size())
        return throw_java(env, "Bad volume index");
    Model new_model;
    try {
        new_model = Model::read_from_file(to_string(env, jpath), nullptr, nullptr, LoadStrategy::AddDefaultInstances | LoadStrategy::LoadModel);
        for (ModelObject *mo : new_model.objects) {
            mo->center_around_origin();
            mo->ensure_on_bed();
        }
    } catch (const std::exception &e) {
        return throw_java(env, e.what());
    }
    if (new_model.objects.empty() || new_model.objects.size() > 1 || new_model.objects.front()->volumes.size() > 1)
        return throw_java(env, "Unable to replace with more than one volume");
    push_undo();
    ModelVolume *old_volume = old_object->volumes[vol];
    const bool sinking = old_object->min_z() < SINKING_Z_THRESHOLD;
    old_object->add_volume(*new_model.objects.front()->volumes.front());
    ModelVolume *new_volume = old_object->volumes.back();
    new_volume->set_new_unique_id();
    new_volume->config.apply(old_volume->config);
    new_volume->set_type(old_volume->type());
    new_volume->set_material_id(old_volume->material_id());
    new_volume->set_transformation(old_volume->get_transformation());
    new_volume->translate(new_volume->get_transformation().get_matrix_no_offset() * (new_volume->source.mesh_offset - old_volume->source.mesh_offset));
    if (old_volume->source.is_converted_from_inches)
        new_volume->convert_from_imperial_units();
    else if (old_volume->source.is_converted_from_meters)
        new_volume->convert_from_meters();
    if (keepPainting) {
        if (auto saved = old_volume->save_painting()) {
            saved->mesh.transform(Geometry::translation_transform(new_volume->mesh().get_init_shift()));
            new_volume->restore_painting(saved);
        }
    } else {
        new_volume->supported_facets.assign(old_volume->supported_facets);
        new_volume->seam_facets.assign(old_volume->seam_facets);
        new_volume->mmu_segmentation_facets.assign(old_volume->mmu_segmentation_facets);
        new_volume->fuzzy_skin_facets.assign(old_volume->fuzzy_skin_facets);
    }
    std::swap(old_object->volumes[vol], old_object->volumes.back());
    old_object->delete_volume(old_object->volumes.size() - 1);
    if (!sinking)
        old_object->ensure_on_bed();
    old_object->sort_volumes(true);
    if (old_object->volumes.size() == 1) // a single part names its object, as Orca
        old_object->name = old_object->volumes.front()->name;
    old_object->invalidate_bounding_box();
}

// Orca's "Change type" (ObjectList::change_part_type): the volume becomes a ModelVolumeType; the last solid part cannot
// change, nor text / SVG volumes into support volumes. Volumes are re-sorted by type, as Orca; returns the new index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_setVolumeType(JNIEnv *env, jclass, jint obj, jint vol, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), vol;
    ModelObject &mo = *g_model.objects[obj];
    if (vol < 0 || size_t(vol) >= mo.volumes.size() || type < 0 || type > int(ModelVolumeType::SUPPORT_ENFORCER))
        return throw_java(env, "Bad volume or type"), vol;
    ModelVolume *v = mo.volumes[vol];
    if (int(v->type()) == type)
        return vol;
    if (v->is_model_part() && std::count_if(mo.volumes.begin(), mo.volumes.end(), [](const ModelVolume *m) { return m->is_model_part(); }) == 1)
        return throw_java(env, "The type of the last solid object part cannot be changed."), vol;
    if ((v->is_svg() || v->is_text()) && type >= int(ModelVolumeType::SUPPORT_BLOCKER))
        return throw_java(env, "Text and SVG parts cannot be support blockers or enforcers"), vol;
    push_undo();
    v->set_type(ModelVolumeType(type));
    mo.sort_volumes(true);
    mo.invalidate_bounding_box();
    mo.ensure_on_bed();
    return jint(std::find(mo.volumes.begin(), mo.volumes.end(), v) - mo.volumes.begin());
}

// Nearest hit of the world ray o + t*d on the printable parts of the objects (Orca picks by mesh, not by bounding box).
struct RayHit { int obj = -1, vol = -1; size_t face = 0; double t = std::numeric_limits<double>::max(); };

// skip: an (object, volume) to see through, e.g. the text being moved.
static RayHit ray_hit(const Vec3d &o, const Vec3d &d, std::pair<int, int> skip = {-1, -1})
{
    RayHit best;
    for (size_t oi = 0; oi < g_model.objects.size(); ++oi) {
        const ModelObject &mo = *g_model.objects[oi];
        if (mo.instances.empty())
            continue;
        // Cheap reject on the world bounding box first.
        const BoundingBoxf3 bb = mo.instance_bounding_box(0);
        double t0 = 0., t1 = std::numeric_limits<double>::max();
        bool miss = false;
        for (int k = 0; k < 3 && !miss; ++k) {
            if (std::abs(d[k]) < 1e-12) { miss = o[k] < bb.min[k] || o[k] > bb.max[k]; continue; }
            double a = (bb.min[k] - o[k]) / d[k], b = (bb.max[k] - o[k]) / d[k];
            if (a > b) std::swap(a, b);
            t0 = std::max(t0, a); t1 = std::min(t1, b);
            miss = t0 > t1 || t0 > best.t;
        }
        if (miss)
            continue;
        for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
            const ModelVolume *mv = mo.volumes[vi];
            if (!mv->is_model_part() || (int(oi) == skip.first && int(vi) == skip.second))
                continue;
            // The ray in the mesh's own coordinates; t stays the same parameter along it.
            const Transform3d inv = (mo.instances.front()->get_matrix() * mv->get_matrix()).inverse();
            const Vec3d lo = inv * o, ld = inv.linear() * d;
            const indexed_triangle_set &its = mv->mesh().its;
            for (size_t fi = 0; fi < its.indices.size(); ++fi) {
                const stl_triangle_vertex_indices &f = its.indices[fi];
                // Moller-Trumbore, both faces.
                const Vec3d a = its.vertices[f[0]].cast<double>(), e1 = its.vertices[f[1]].cast<double>() - a,
                            e2 = its.vertices[f[2]].cast<double>() - a;
                const Vec3d p = ld.cross(e2);
                const double det = e1.dot(p);
                if (std::abs(det) < 1e-12)
                    continue;
                const Vec3d s = lo - a;
                const double u = s.dot(p) / det;
                if (u < 0. || u > 1.)
                    continue;
                const Vec3d q = s.cross(e1);
                const double v = ld.dot(q) / det;
                if (v < 0. || u + v > 1.)
                    continue;
                const double t = e2.dot(q) / det;
                if (t > 0. && t < best.t)
                    best = {int(oi), int(vi), fi, t};
            }
        }
    }
    return best;
}

// ---- Orca's painting gizmos (GLGizmoFdmSupports, GLGizmoSeam, GLGizmoFuzzySkin): a TriangleSelector per model part of
// the object, painted by a circle or sphere cursor and written back to the part's facets when the stroke ends.
// type: 0 support (enforcer 1 / blocker 2), 1 seam (enforce 1 / block 2), 2 fuzzy skin (1), 3 colour (GLGizmoMmuSegmentation:
// state = filament number, 0 = the object's filament).
static FacetsAnnotation &paint_facets(ModelVolume &mv, int type)
{
    return type == 1 ? mv.seam_facets : type == 2 ? mv.fuzzy_skin_facets : type == 3 ? mv.mmu_segmentation_facets : mv.supported_facets;
}

struct PaintStroke {
    int obj = -1, type = 0;
    std::vector<std::pair<int, std::unique_ptr<TriangleSelector>>> selectors; // volume index, its selector
    int last_vol = -1;
    Vec3f last_hit; // mesh coordinates of the previous dab, for the capsule between dabs (Orca's DoublePointCursor)
};
static PaintStroke g_paint;

// GLGizmoPainterBase::update_from_model_object, at each stroke's start: selectors from the parts' current facets.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintBegin(JNIEnv *env, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    g_paint = PaintStroke();
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index");
    push_undo(); // Orca: one snapshot per stroke
    g_paint.obj = obj;
    g_paint.type = type;
    ModelObject &mo = *g_model.objects[obj];
    for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
        ModelVolume &mv = *mo.volumes[vi];
        if (!mv.is_model_part())
            continue;
        auto sel = std::make_unique<TriangleSelector>(mv.mesh());
        sel->deserialize(paint_facets(mv, type).get_data(), true);
        g_paint.selectors.emplace_back(int(vi), std::move(sel));
    }
}

// One dab of the brush where the ray meets the object: state 0 erases. radius in mm, sphere or circle cursor, eye the
// camera position; overhang > 0 paints only overhangs up to that angle (Orca's "Highlight overhang areas" painting).
// fill >= 0: Orca's Smart fill instead, the faces joined to the hit one within that angle (seed fill). Returns false when
// the ray misses the object.
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_paintAt(JNIEnv *, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy,
                                                             jfloat dz, jfloat ex, jfloat ey, jfloat ez, jfloat radius, jint state,
                                                             jboolean sphere, jfloat overhang, jfloat fill)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_paint.obj < 0 || size_t(g_paint.obj) >= g_model.objects.size())
        return JNI_FALSE;
    const RayHit hit = ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz));
    if (hit.obj != g_paint.obj) {
        g_paint.last_vol = -1;
        return JNI_FALSE;
    }
    auto it = std::find_if(g_paint.selectors.begin(), g_paint.selectors.end(), [&](const auto &p) { return p.first == hit.vol; });
    if (it == g_paint.selectors.end())
        return JNI_FALSE;
    const ModelObject &mo = *g_model.objects[g_paint.obj];
    const ModelVolume &mv = *mo.volumes[hit.vol];
    const ModelInstance &mi = *mo.instances.front();
    const Transform3d trafo = mi.get_matrix() * mv.get_matrix();
    const Transform3d trafo_no_translate = mi.get_transformation().get_matrix_no_offset() * mv.get_matrix_no_offset();
    const Transform3d inv = trafo.inverse();
    const Vec3f local_hit = (inv * (Vec3d(ox, oy, oz) + hit.t * Vec3d(dx, dy, dz))).cast<float>();
    const Vec3f camera = (inv * Vec3d(ex, ey, ez)).cast<float>();
    const auto type = sphere ? TriangleSelector::CursorType::SPHERE : TriangleSelector::CursorType::CIRCLE;
    const TriangleSelector::ClippingPlane clp;
    if (fill >= 0.f) {
        it->second->seed_fill_select_triangles(local_hit, int(hit.face), trafo_no_translate, clp, fill, overhang, Vec3f::UnitZ(), true);
        it->second->seed_fill_apply_on_triangles(EnforcerBlockerType(state));
        return JNI_TRUE;
    }
    std::unique_ptr<TriangleSelector::Cursor> cursor =
        g_paint.last_vol == hit.vol && (g_paint.last_hit - local_hit).norm() > 1e-4f
            ? TriangleSelector::DoublePointCursor::cursor_factory(g_paint.last_hit, local_hit, camera, radius, type, trafo, clp)
            : TriangleSelector::SinglePointCursor::cursor_factory(local_hit, camera, radius, type, trafo, clp);
    it->second->select_patch(int(hit.face), std::move(cursor), EnforcerBlockerType(state), trafo_no_translate, true, overhang);
    g_paint.last_vol = hit.vol;
    g_paint.last_hit = local_hit;
    return JNI_TRUE;
}

// GLGizmoFdmSupports::update_model_object: the stroke into the parts' facets.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintEnd(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (g_paint.obj >= 0 && size_t(g_paint.obj) < g_model.objects.size()) {
        ModelObject &mo = *g_model.objects[g_paint.obj];
        for (auto &[vi, sel] : g_paint.selectors)
            if (size_t(vi) < mo.volumes.size())
                paint_facets(*mo.volumes[vi], g_paint.type).set(*sel);
    }
    g_paint = PaintStroke();
}

// Orca's "Erase all painting" of one kind on the object.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintClear(JNIEnv *, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return;
    push_undo();
    for (ModelVolume *mv : g_model.objects[obj]->volumes)
        paint_facets(*mv, type).reset();
}

// Orca's Gap fill (TriangleSelectorPatch::update_triangles_per_patch + update_selector_triangles, GUI code there): every
// connected patch of one state smaller than gap_area mm² takes the state of a neighbouring patch.
struct GapFiller : TriangleSelector {
    using TriangleSelector::TriangleSelector;
    void gap_fill(float gap_area)
    {
        auto [neighbors, neighbors_propagated] = precompute_all_neighbors();
        std::vector<bool> visited(m_triangles.size(), false);
        for (size_t start = 0; start < m_triangles.size(); ++start) {
            if (visited[start] || !m_triangles[start].valid() || m_triangles[start].is_split())
                continue;
            const EnforcerBlockerType state = m_triangles[start].get_state();
            std::vector<int> facets;
            std::set<EnforcerBlockerType> neighbor_types;
            double area = 0.;
            std::queue<int> queue;
            queue.push(int(start));
            while (!queue.empty()) {
                const int f = queue.front();
                queue.pop();
                if (visited[f])
                    continue;
                visited[f] = true;
                facets.push_back(f);
                const auto &v = m_triangles[f].verts_idxs;
                area += (m_vertices[v[0]].v - m_vertices[v[1]].v).cross(m_vertices[v[0]].v - m_vertices[v[2]].v).norm() / 2.;
                std::vector<int> touching;
                append_touching_subtriangles(neighbors[f](0), v[1], v[0], touching);
                append_touching_subtriangles(neighbors[f](1), v[2], v[1], touching);
                append_touching_subtriangles(neighbors[f](2), v[0], v[2], touching);
                for (int n : neighbors_propagated[f])
                    if (n != -1 && !m_triangles[n].is_split())
                        touching.push_back(n);
                for (int t : touching) {
                    if (t < 0)
                        continue;
                    if (m_triangles[t].get_state() != state)
                        neighbor_types.insert(m_triangles[t].get_state());
                    else if (!visited[t])
                        queue.push(t);
                }
            }
            // Orca colours a fragment by the first (lowest) neighbouring state and applies that.
            if (area < gap_area && !neighbor_types.empty())
                for (int f : facets)
                    m_triangles[f].set_state(*neighbor_types.begin());
        }
    }
};

// Applies Gap fill to the object's painting of one kind (one undo step, as Orca's "Perform" button).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_paintGapFill(JNIEnv *, jclass, jint obj, jint type, jfloat area)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return;
    push_undo();
    for (ModelVolume *mv : g_model.objects[obj]->volumes) {
        if (!mv->is_model_part())
            continue;
        GapFiller sel(mv->mesh());
        sel.deserialize(paint_facets(*mv, type).get_data(), true);
        sel.gap_fill(area);
        paint_facets(*mv, type).set(sel);
    }
}

// The painted triangles of one kind, in object coordinates with 10 floats per vertex (as getVolumeOverlay), in Orca's
// colours: support enforcers green / blockers red, seam enforce blue / block red, fuzzy skin orange. During a stroke the
// live selectors are drawn.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_paintOverlay(JNIEnv *env, jclass, jint obj, jint type)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const bool live = g_paint.obj == obj && g_paint.type == type;
        for (size_t vi = 0; vi < mo.volumes.size(); ++vi) {
            const ModelVolume &mv = *mo.volumes[vi];
            if (!mv.is_model_part())
                continue;
            const TriangleSelector *sel = nullptr;
            if (live)
                for (auto &p : g_paint.selectors)
                    if (p.first == int(vi))
                        sel = p.second.get();
            const Transform3f m = mv.get_matrix().cast<float>();
            // Colour painting: every filament's state, opaque in that filament's colour.
            const auto *fcols = g_bundle ? g_bundle->project_config.option<ConfigOptionStrings>("filament_colour") : nullptr;
            const int states = type == 3 ? int(fcols != nullptr ? fcols->values.size() : 1) : 2;
            for (int state = 1; state <= states; ++state) {
                if (type == 2 && state == 2)
                    continue;
                std::array<float, 4> fc{0.95f, 0.55f, 0.15f, 1.f};
                if (type == 3) {
                    unsigned rgb = 0;
                    if (fcols != nullptr && size_t(state - 1) < fcols->values.size() && sscanf(fcols->values[state - 1].c_str(), "#%6x", &rgb) == 1)
                        fc = {((rgb >> 16) & 255) / 255.f, ((rgb >> 8) & 255) / 255.f, (rgb & 255) / 255.f, 1.f};
                }
                const std::array<float, 4> c = type == 3 ? fc : type == 2 ? std::array<float, 4>{1.f, 0.55f, 0.f, 0.85f}
                    : state == 1 ? (type == 1 ? std::array<float, 4>{0.27f, 0.27f, 1.f, 0.85f} : std::array<float, 4>{0.2f, 0.85f, 0.2f, 0.85f})
                                 : std::array<float, 4>{1.f, 0.2f, 0.2f, 0.85f};
                const indexed_triangle_set its = sel ? sel->get_facets(EnforcerBlockerType(state))
                                                     : paint_facets(const_cast<ModelVolume &>(mv), type).get_facets(mv, EnforcerBlockerType(state));
                for (const stl_triangle_vertex_indices &f : its.indices) {
                    const Vec3f a = m * its.vertices[f[0]], b = m * its.vertices[f[1]], d = m * its.vertices[f[2]];
                    const Vec3f n = (b - a).cross(d - a).normalized();
                    for (const Vec3f *v : {&a, &b, &d})
                        out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), c[0], c[1], c[2], c[3]});
                }
            }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_pick(JNIEnv *, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    return ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz)).obj;
}

// Object and volume the world ray hits first ({-1, -1} for none); only printable parts are hit.
JNIEXPORT jintArray JNICALL Java_app_orcadroid_Native_pickVolume(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const RayHit hit = ray_hit(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz));
    const jint out[2] = {hit.obj, hit.vol};
    jintArray arr = env->NewIntArray(2);
    env->SetIntArrayRegion(arr, 0, 2, out);
    return arr;
}

// ---- Measure (Orca's GLGizmoMeasure): Measuring runs on a volume's mesh with the linear part of its world transform
// applied (register_single_mesh_pick); features come back in world coordinates.
// shortcut: one cache entry per volume and transform, never trimmed; fine for a session's handful of measured parts.
static std::map<std::pair<size_t, std::string>, std::unique_ptr<Measure::Measuring>> g_measuring;

// Feature as floats: type, pt1 (3), pt2 (3), value, has pt3, pt3 (3), then for planes the plane's triangles
// (count of floats, x y z per vertex, world coordinates) for highlighting.
static std::vector<float> feature_floats(const Measure::SurfaceFeature &f)
{
    const Vec3d p1 = f.get_pt1(), p2 = f.get_pt2();
    const std::optional<Vec3d> &p3 = f.get_pt3();
    return {float(int(f.get_type())), float(p1.x()), float(p1.y()), float(p1.z()), float(p2.x()), float(p2.y()), float(p2.z()),
            float(f.get_value()), p3 ? 1.f : 0.f, p3 ? float(p3->x()) : 0.f, p3 ? float(p3->y()) : 0.f, p3 ? float(p3->z()) : 0.f};
}

static Measure::SurfaceFeature feature_at(const float *f)
{
    std::optional<Vec3d> p3;
    if (f[8] != 0.f)
        p3 = Vec3d(f[9], f[10], f[11]);
    return Measure::SurfaceFeature(Measure::SurfaceFeatureType(int(f[0])), Vec3d(f[1], f[2], f[3]), Vec3d(f[4], f[5], f[6]), p3, f[7]);
}

// A plane carries, after its triangles, its edges and circles in world coordinates (count, then 12 floats each): Orca's
// get_measurement reads them (world_plane_features) to measure a plane against an edge or circle.
static Measure::SurfaceFeature feature_from(JNIEnv *env, jfloatArray a)
{
    std::vector<float> f(size_t(env->GetArrayLength(a)));
    env->GetFloatArrayRegion(a, 0, jsize(f.size()), f.data());
    Measure::SurfaceFeature sf = feature_at(f.data());
    if (sf.get_type() == Measure::SurfaceFeatureType::Plane) {
        sf.world_plane_features = std::make_shared<std::vector<Measure::SurfaceFeature>>();
        const size_t at = f.size() > 12 ? 13 + size_t(f[12]) : f.size();
        if (at < f.size())
            for (size_t k = at + 1; k + 12 <= std::min(f.size(), at + 1 + size_t(f[at])); k += 12)
                sf.world_plane_features->push_back(feature_at(&f[k]));
    }
    return sf;
}

// The hit volume's Measuring (cached) with its transforms: world, and base (world's linear part, already in the mesh).
struct MeasureHit
{
    Measure::Measuring *m = nullptr;
    Transform3d world, base;
};
static MeasureHit measuring_for(const RayHit &hit)
{
    const ModelObject &mo = *g_model.objects[hit.obj];
    const ModelVolume &mv = *mo.volumes[hit.vol];
    MeasureHit r;
    r.world = mo.instances.front()->get_matrix() * mv.get_matrix();
    r.base = Transform3d::Identity();
    r.base.linear() = r.world.linear();
    std::ostringstream key;
    key << r.base.linear();
    auto &m = g_measuring[{mv.id().id, key.str()}];
    if (!m) {
        indexed_triangle_set its = mv.mesh().its;
        for (Vec3f &v : its.vertices)
            v = (r.base * v.cast<double>()).cast<float>();
        if (r.base.linear().determinant() < 0.)
            its_flip_triangles(its);
        m = std::make_unique<Measure::Measuring>(its);
    }
    r.m = m.get();
    return r;
}

// Touch snapping (Orca snaps within 0.025..0.5 mm of the mouse, too fine for a finger): the snap targets of the flat face
// under the world ray, in world coordinates, as feature_floats (12 each): a point per corner (edge end), then its edges
// and circles. The app picks the one nearest the finger on screen.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measureCandidates(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz,
                                                                          jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj >= 0) {
        const MeasureHit mh = measuring_for(hit);
        const Transform3d to_world = mh.world * mh.base.inverse();
        const Vec3d local_hit = mh.world.inverse() * (o + hit.t * d);
        if (std::optional<Measure::SurfaceFeature> plane = mh.m->get_feature(hit.face, mh.base * local_hit, Transform3d::Identity(), true);
            plane && plane->get_type() == Measure::SurfaceFeatureType::Plane) {
            std::vector<Measure::SurfaceFeature> corners, rest;
            for (Measure::SurfaceFeature f : mh.m->get_plane_features(unsigned(std::get<0>(plane->get_plane())))) {
                f.translate(to_world);
                if (f.get_type() == Measure::SurfaceFeatureType::Edge)
                    for (const Vec3d &p : {f.get_pt1(), f.get_pt2()})
                        if (std::none_of(corners.begin(), corners.end(), [&p](const auto &c) { return (c.get_pt1() - p).norm() < 1e-4; }))
                            corners.emplace_back(p);
                if (f.get_type() == Measure::SurfaceFeatureType::Edge || f.get_type() == Measure::SurfaceFeatureType::Circle)
                    rest.push_back(f);
            }
            for (const auto *list : {&corners, &rest})
                for (const Measure::SurfaceFeature &f : *list) {
                    const std::vector<float> v = feature_floats(f);
                    out.insert(out.end(), v.begin(), v.end());
                }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// The feature (point, edge, circle or plane) under the world ray, as Orca's measure tool highlights it; empty if none.
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measureFeature(JNIEnv *env, jclass, jfloat ox, jfloat oy, jfloat oz, jfloat dx,
                                                                       jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj >= 0) {
        const MeasureHit mh = measuring_for(hit);
        Measure::Measuring *m = mh.m;
        const Transform3d &world = mh.world, &base = mh.base;
        const Vec3d local_hit = world.inverse() * (o + hit.t * d);
        if (std::optional<Measure::SurfaceFeature> f = m->get_feature(hit.face, base * local_hit, world * base.inverse(), false)) {
            out = feature_floats(*f);
            if (f->get_type() == Measure::SurfaceFeatureType::Plane) {
                const indexed_triangle_set &its = m->get_its();
                const Transform3d to_world = world * base.inverse();
                std::vector<float> tris;
                for (int t : m->get_plane_triangle_indices(std::get<0>(f->get_plane())))
                    for (int k = 0; k < 3; ++k) {
                        const Vec3d v = to_world * its.vertices[its.indices[t][k]].cast<double>();
                        tris.insert(tris.end(), {float(v.x()), float(v.y()), float(v.z())});
                    }
                out.push_back(float(tris.size()));
                out.insert(out.end(), tris.begin(), tris.end());
                std::vector<float> edges;
                for (Measure::SurfaceFeature e : m->get_plane_features(unsigned(std::get<0>(f->get_plane())))) {
                    e.translate(to_world);
                    const std::vector<float> v = feature_floats(e);
                    edges.insert(edges.end(), v.begin(), v.end());
                }
                out.push_back(float(edges.size()));
                out.insert(out.end(), edges.begin(), edges.end());
            }
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Measure::get_measurement(a, b) as Orca's panel shows it: has angle, angle (rad); has distance, distance, from (3), to (3);
// has xyz, dx, dy, dz. The distance is the strict one, else the infinite one (lines extended).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_measure(JNIEnv *env, jclass, jfloatArray a, jfloatArray b)
{
    const Measure::MeasurementResult r = Measure::get_measurement(feature_from(env, a), feature_from(env, b), true);
    std::vector<float> out(14, 0.f);
    if (r.angle) { out[0] = 1.f; out[1] = float(r.angle->angle); }
    const std::optional<Measure::DistAndPoints> &dist = r.distance_strict ? r.distance_strict : r.distance_infinite;
    if (dist) {
        out[2] = 1.f; out[3] = float(dist->dist);
        for (int k = 0; k < 3; ++k) { out[4 + k] = float(dist->from[k]); out[7 + k] = float(dist->to[k]); }
    }
    if (r.distance_xyz) { out[10] = 1.f; for (int k = 0; k < 3; ++k) out[11 + k] = float((*r.distance_xyz)[k]); }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// ---- Text emboss (Orca's GLGizmoEmboss + EmbossJob): text from a TrueType file becomes a part, negative part or
// modifier lying on the tapped surface of the object, built as EmbossJob's try_create_mesh does (one shape, no
// per-glyph projection), placed by create_transformation_onto_surface like Orca's "add text" on a right click.
// shortcut: no "use surface", per-glyph placement, distance from surface, saved styles or keep-up lock yet.
static std::map<std::string, Emboss::FontFileWithCache> g_fonts;

// Text options as the Kotlin side sends them (Orca's emboss style: GLGizmoEmboss's inputs, in its units).
struct TextArgs {
    std::string text, font;
    float size, depth, boldness, skew, angle_deg; // angle: clockwise degrees, as Orca's Rotation slider
    int char_gap, line_gap, align, type;           // align: FontProp::HorizontalAlign
};

static TextArgs text_args(JNIEnv *env, jstring text, jstring font, jfloatArray f, jintArray i)
{
    float fv[5];
    int iv[4];
    env->GetFloatArrayRegion(f, 0, 5, fv);
    env->GetIntArrayRegion(i, 0, 4, iv);
    return {to_string(env, text), to_string(env, font), fv[0], fv[1], fv[2], fv[3], fv[4], iv[0], iv[1], iv[2], iv[3]};
}

// EmbossJob's try_create_mesh projection: SAFE_SURFACE_OFFSET 0.015 mm; a raised part starts just under the
// surface, an engraving reaches down.
static TriangleMesh emboss_mesh(const ExPolygons &shapes, const EmbossShape &shape, int type)
{
    const double depth = shape.projection.depth;
    const double offset = type == int(ModelVolumeType::MODEL_PART) ? -0.015 : 0.015 - depth;
    Emboss::ProjectTransform project(std::make_unique<Emboss::ProjectZ>(depth / shape.scale),
                                     Eigen::Translation<double, 3>(0., 0., offset) * Eigen::Scaling(shape.scale));
    return TriangleMesh(Emboss::polygons2model(shapes, project));
}

// The text's mesh in its own coordinates, as EmbossJob's try_create_mesh makes it (one shape, no per-glyph
// projection), plus the style and shape Orca stores on the volume. Empty mesh and an error message on failure.
static TriangleMesh text_mesh(const TextArgs &t, EmbossStyle &style, EmbossShape &shape, std::string &error)
{
    if (t.text.empty())
        return error = "Type some text first", TriangleMesh();
    Emboss::FontFileWithCache &font = g_fonts[t.font];
    if (!font.has_value()) {
        font = Emboss::FontFileWithCache(Emboss::create_font_file(t.font.c_str()));
        if (!font.has_value())
            return error = "Can't load the font", TriangleMesh();
    }
    style.name = boost::filesystem::path(t.font).stem().string();
    style.path = t.font;
    style.type = EmbossStyle::Type::file_path;
    FontProp &fp = style.prop;
    fp.size_in_mm = std::clamp(t.size, 0.1f, 1000.f); // GLGizmoEmboss limits
    // Orca leaves an option unset at its zero default (that is how it stores them in 3MF).
    auto opt = [](auto v) { return v == 0 ? std::nullopt : std::make_optional(v); };
    fp.char_gap = opt(std::clamp(t.char_gap, -20000, 20000));
    fp.line_gap = opt(std::clamp(t.line_gap, -20000, 20000));
    fp.boldness = opt(std::clamp(t.boldness, -5e5f, 5e5f));
    fp.skew = opt(std::clamp(t.skew, -100.f, 100.f));
    fp.align.first = FontProp::HorizontalAlign(std::clamp(t.align, 0, 2));
    shape = EmbossShape();
    shape.projection.depth = std::clamp(double(t.depth), 0.01, 1e4);
    shape.scale = Emboss::get_text_shape_scale(fp, *font.font_file);
    shape.shapes_with_ids = Emboss::text2vshapes(font, boost::nowide::widen(t.text), fp);
    const ExPolygons shapes = union_with_delta(shape, Emboss::UNION_DELTA, Emboss::UNION_MAX_ITERATIN);
    if (shapes.empty())
        return error = "The font has no shapes for this text", TriangleMesh();
    TriangleMesh mesh = emboss_mesh(shapes, shape, t.type);
    if (mesh.empty())
        error = "The text gave an empty shape";
    return mesh;
}

static void write_text(ModelVolume &v, const TextArgs &t, const EmbossStyle &style, const EmbossShape &shape)
{
    v.name = t.text;
    std::replace(v.name.begin(), v.name.end(), '\n', ' ');
    v.emboss_shape = shape;
    v.text_configuration = TextConfiguration{style, t.text};
}

// Orca's text rotation (SurfaceDrag calc_angle): the text's up direction about its normal, CCW radians; 0 if it
// lies too flat to tell.
static double text_angle(const Transform3d &world) { return Emboss::calc_up(world, 0.9).value_or(0.f); }

static void set_text_angle(ModelVolume &v, const ModelObject &mo, double angle_deg)
{
    const double want = -angle_deg * M_PI / 180.; // the slider is clockwise degrees, stored CCW radians
    const double diff = want - text_angle(mo.instances.front()->get_matrix() * v.get_matrix());
    if (std::abs(diff) > 1e-6)
        v.set_transformation(v.get_matrix() * Eigen::AngleAxisd(diff, Vec3d::UnitZ())); // do_local_z_rotate
}

// World placement onto the surface the ray hits (EmbossJob: create_transformation_onto_surface, UP_LIMIT 0.9).
static std::optional<Transform3d> surface_at(const Vec3d &o, const Vec3d &d, int obj, std::pair<int, int> skip = {-1, -1})
{
    const RayHit hit = ray_hit(o, d, skip);
    if (hit.obj != obj)
        return std::nullopt;
    const ModelObject &mo = *g_model.objects[obj];
    const ModelVolume &hv = *mo.volumes[hit.vol];
    const Transform3d world = mo.instances.front()->get_matrix() * hv.get_matrix();
    const indexed_triangle_set &its = hv.mesh().its;
    const stl_triangle_vertex_indices &tri = its.indices[hit.face];
    const Vec3d a = world * its.vertices[tri[0]].cast<double>(), b = world * its.vertices[tri[1]].cast<double>(),
                c = world * its.vertices[tri[2]].cast<double>();
    return Emboss::create_transformation_onto_surface(o + hit.t * d, (b - a).cross(c - a).normalized(), 0.9);
}

// Orca's surface drag, by tap: text volume vol moves to where the world ray meets the object (not the text itself),
// keeping its rotation.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_moveText(JNIEnv *env, jclass, jint obj, jint vol, jfloat ox, jfloat oy, jfloat oz,
                                                          jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size() ||
        !g_model.objects[obj]->volumes[vol]->emboss_shape)
        return throw_java(env, "Not a text or SVG part");
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj, {obj, vol});
    if (!surface)
        return throw_java(env, "Tap on the selected object where the text goes");
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    const double angle_deg = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
    push_undo();
    v.set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(v, mo, angle_deg);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// Text emboss: a new text volume of type on the surface of obj the world ray hits; returns its index.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addText(JNIEnv *env, jclass, jint obj, jstring jtext, jstring jfont, jfloatArray f,
                                                         jintArray i, jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const TextArgs t = text_args(env, jtext, jfont, f, i);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), -1;
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj);
    if (!surface)
        return throw_java(env, "Tap on the selected object where the text goes"), -1;
    EmbossStyle style;
    EmbossShape shape;
    std::string error;
    TriangleMesh mesh = text_mesh(t, style, shape, error);
    if (mesh.empty())
        return throw_java(env, error.c_str()), -1;
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *v = mo.add_volume(std::move(mesh), ModelVolumeType(t.type), false);
    v->calculate_convex_hull();
    v->config.set_key_value("extruder", new ConfigOptionInt(0));
    v->source.is_from_builtin_objects = true;
    v->set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(*v, mo, t.angle_deg);
    write_text(*v, t, style, shape);
    mo.invalidate_bounding_box();
    if (t.type == int(ModelVolumeType::MODEL_PART))
        mo.ensure_on_bed();
    return jint(mo.volumes.size() - 1);
}

// Orca's text editing (EmbossUpdateJob): the text volume's mesh is rebuilt from new options where it lies.
// snapshot: take an undo step (the first change of an edit, not every keystroke).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_updateText(JNIEnv *env, jclass, jint obj, jint vol, jstring jtext, jstring jfont,
                                                            jfloatArray f, jintArray i, jboolean snapshot)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const TextArgs t = text_args(env, jtext, jfont, f, i);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size() ||
        !g_model.objects[obj]->volumes[vol]->text_configuration)
        return throw_java(env, "Not a text part");
    EmbossStyle style;
    EmbossShape shape;
    std::string error;
    TriangleMesh mesh = text_mesh(t, style, shape, error);
    if (mesh.empty())
        return throw_java(env, error.c_str());
    if (snapshot)
        push_undo();
    else
        touch_model(); // later keystrokes: no undo step, but the view (GLVolumes) and autosave must see the change
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    v.set_mesh(std::move(mesh));
    v.set_new_unique_id();
    v.calculate_convex_hull();
    v.invalidate_convex_hull_2d();
    if (int(v.type()) != t.type)
        v.set_type(ModelVolumeType(t.type));
    set_text_angle(v, mo, t.angle_deg);
    write_text(v, t, style, shape);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// ---- SVG emboss (Orca's GLGizmoSVG): the paths of an SVG file as a part, negative part or modifier on the tapped
// surface, made as GLGizmoSVG's select_shape (nanosvg, 0.1 mm tesselation, 10 mm deep by default) and EmbossJob.
// shortcut: size is one width with the aspect ratio kept, applied through the shape's scale (Orca scales the volume and
// can unlock the ratio); no mirror, "use surface" or distance from surface.
static int unique_svg_number = 0;

// Shapes of the SVG at path; empty with an error message when it can't be used (Orca's messages).
static bool svg_shape(const std::string &path, EmbossShape &shape, std::string &error)
{
    EmbossShape::SvgFile svg;
    svg.path = path;
    if (!boost::filesystem::exists(path))
        return error = "File does NOT exist (" + path + ").", false;
    if (init_image(svg) == nullptr)
        return error = "Nano SVG parser can't load from file (" + path + ").", false;
    const double tol_mm = .1; // GLGizmoSVG get_tesselation_tolerance(1.)
    NSVGLineParams params{tol_mm * tol_mm / SCALING_FACTOR / SCALING_FACTOR};
    shape.shapes_with_ids = create_shape_with_ids(*svg.image, params); // centred, as Orca uses SVGs
    shape.final_shape = {};                                           // union_with_delta's cache of the old shapes
    if (shape.shapes_with_ids.empty())
        return error = "SVG file does NOT contain a single path to be embossed (" + path + ").", false;
    // Orca gives the SVG its place in a project 3MF when saving the project (Plater create_unique_3mf_filepath).
    svg.path_in_3mf = "3D/" + boost::filesystem::path(path).stem().string() + "_" + std::to_string(++unique_svg_number) + ".svg";
    shape.svg_file = std::move(svg);
    return true;
}

// A loaded 3MF brings the SVG's data but not its shapes: parse them again from it, as GLGizmoSVG does on opening.
static void ensure_svg_shapes(EmbossShape &es)
{
    if (!es.shapes_with_ids.empty() || !es.svg_file)
        return;
    if (NSVGimage *image = init_image(*es.svg_file)) {
        const double tol_mm = .1;
        es.shapes_with_ids = create_shape_with_ids(*image, NSVGLineParams{tol_mm * tol_mm / SCALING_FACTOR / SCALING_FACTOR});
        es.final_shape = {};
    }
}

// SVG options: f = width mm (0 for the file's own size), depth mm, rotation (clockwise degrees); type.
static TriangleMesh svg_mesh(EmbossShape &shape, const float *f, int type, std::string &error)
{
    shape.projection.depth = std::clamp(double(f[1]), 0.01, 1e4);
    shape.scale = SCALING_FACTOR;
    ExPolygons shapes = union_with_delta(shape, Emboss::UNION_DELTA, Emboss::UNION_MAX_ITERATIN);
    if (shapes.empty())
        return error = "SVG file does NOT contain a single path to be embossed.", TriangleMesh();
    const double natural = get_extents(shapes).size().x() * SCALING_FACTOR;
    if (f[0] > 0.f && natural > 0.)
        shape.scale = SCALING_FACTOR * std::clamp(double(f[0]), 0.1, 1e4) / natural;
    return emboss_mesh(shapes, shape, type);
}

static void write_svg(ModelVolume &v, const EmbossShape &shape)
{
    v.name = boost::filesystem::path(shape.svg_file->path).stem().string();
    v.emboss_shape = shape;
    v.text_configuration.reset();
}

JNIEXPORT jint JNICALL Java_app_orcadroid_Native_addSvg(JNIEnv *env, jclass, jint obj, jstring jpath, jfloatArray jf, jint type,
                                                        jfloat ox, jfloat oy, jfloat oz, jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float f[3];
    env->GetFloatArrayRegion(jf, 0, 3, f);
    if (obj < 0 || size_t(obj) >= g_model.objects.size())
        return throw_java(env, "Bad object index"), -1;
    const std::optional<Transform3d> surface = surface_at(Vec3d(ox, oy, oz), Vec3d(dx, dy, dz), obj);
    if (!surface)
        return throw_java(env, "Tap on the selected object where the SVG goes"), -1;
    EmbossShape shape;
    std::string error;
    if (!svg_shape(to_string(env, jpath), shape, error))
        return throw_java(env, error.c_str()), -1;
    TriangleMesh mesh = svg_mesh(shape, f, type, error);
    if (mesh.empty())
        return throw_java(env, error.empty() ? "The SVG gave an empty shape" : error.c_str()), -1;
    ModelObject &mo = *g_model.objects[obj];
    push_undo();
    ModelVolume *v = mo.add_volume(std::move(mesh), ModelVolumeType(type), false);
    v->calculate_convex_hull();
    v->config.set_key_value("extruder", new ConfigOptionInt(0));
    v->source.is_from_builtin_objects = true;
    v->set_transformation(mo.instances.front()->get_matrix().inverse() * *surface);
    set_text_angle(*v, mo, f[2]);
    write_svg(*v, shape);
    mo.invalidate_bounding_box();
    if (type == int(ModelVolumeType::MODEL_PART))
        mo.ensure_on_bed();
    return jint(mo.volumes.size() - 1);
}

// Rebuilds SVG volume vol with new options; path empty keeps its file. snapshot: take an undo step first.
JNIEXPORT void JNICALL Java_app_orcadroid_Native_updateSvg(JNIEnv *env, jclass, jint obj, jint vol, jstring jpath, jfloatArray jf,
                                                           jint type, jboolean snapshot)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    float f[3];
    env->GetFloatArrayRegion(jf, 0, 3, f);
    if (obj < 0 || size_t(obj) >= g_model.objects.size() || vol < 0 || size_t(vol) >= g_model.objects[obj]->volumes.size())
        return throw_java(env, "Not an SVG part");
    ModelObject &mo = *g_model.objects[obj];
    ModelVolume &v = *mo.volumes[vol];
    if (!v.emboss_shape || !v.emboss_shape->svg_file)
        return throw_java(env, "Not an SVG part");
    EmbossShape shape = *v.emboss_shape;
    ensure_svg_shapes(shape);
    std::string error;
    const std::string path = to_string(env, jpath);
    if (!path.empty() && path != shape.svg_file->path && !svg_shape(path, shape, error))
        return throw_java(env, error.c_str());
    TriangleMesh mesh = svg_mesh(shape, f, type, error);
    if (mesh.empty())
        return throw_java(env, error.empty() ? "The SVG gave an empty shape" : error.c_str());
    if (snapshot)
        push_undo();
    else
        touch_model(); // later keystrokes: no undo step, but the view (GLVolumes) and autosave must see the change
    v.set_mesh(std::move(mesh));
    v.set_new_unique_id();
    v.calculate_convex_hull();
    v.invalidate_convex_hull_2d();
    if (int(v.type()) != type)
        v.set_type(ModelVolumeType(type));
    set_text_angle(v, mo, f[2]);
    write_svg(v, shape);
    mo.invalidate_bounding_box();
    if (v.is_model_part())
        mo.ensure_on_bed();
}

// An SVG volume's options: path, then "width depth rotation type" tab separated; empty if not an SVG.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_getSvg(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const ModelVolume &v = *mo.volumes[vol];
        if (v.emboss_shape && v.emboss_shape->svg_file && !v.text_configuration) {
            EmbossShape es = *v.emboss_shape;
            ensure_svg_shapes(es);
            const double width = get_extents(es.shapes_with_ids).size().x() * es.scale;
            const double angle = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
            std::ostringstream ss;
            ss << width << '\t' << es.projection.depth << '\t' << angle << '\t' << int(v.type());
            out = {es.svg_file->path, ss.str()};
        }
    }
    jobjectArray arr = env->NewObjectArray(jsize(out.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t k = 0; k < out.size(); ++k) {
        jstring js = env->NewStringUTF(out[k].c_str());
        env->SetObjectArrayElement(arr, jsize(k), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

// GLGizmoFlatten::on_render: obj's candidate faces (instance 0) as translucent triangles in object coordinates, in
// volumeHighlight's layout (x y z, normal, RGBA per vertex), in Orca's FLATTEN_COLOR. shortcut: no hover colour (touch).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_layOnFacePlanes(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && !g_model.objects[obj]->instances.empty()) {
        const ModelObject &mo = *g_model.objects[obj];
        const Transform3d no_offset = mo.instances.front()->get_matrix_no_offset();
        for (const LayOnFacePlane &p : lay_on_face_planes(mo, no_offset)) {
            // The outline is in the plane frame, where the face is horizontal: back to object coordinates.
            const Transform3d to_object = no_offset.inverse() * p.to_plane_frame.inverse();
            std::vector<Vec3f> pts;
            for (const Vec3d &q : p.outline)
                pts.push_back((to_object * q + 0.02 * p.normal).cast<float>()); // a hair off the face, against z-fighting
            const Vec3f n = p.normal.cast<float>();
            for (size_t k = 1; k + 1 < pts.size(); ++k) // convex: a fan
                for (const Vec3f *v : {&pts[0], &pts[k], &pts[k + 1]})
                    out.insert(out.end(), {v->x(), v->y(), v->z(), n.x(), n.y(), n.z(), 0.96f, 0.93f, 0.93f, 0.5f});
        }
    }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's Lay on Face: the flat face of obj (instance 0) under the world ray goes down onto the bed. Returns false when
// the tap is not on one of Orca's candidate faces (lay_on_face_planes drops small and curved ones).
JNIEXPORT jboolean JNICALL Java_app_orcadroid_Native_layOnFace(JNIEnv *env, jclass, jint obj, jfloat ox, jfloat oy, jfloat oz,
                                                               jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (hit.obj != obj || g_model.objects[obj]->instances.empty())
        return false;
    ModelObject &mo = *g_model.objects[obj];
    const ModelInstance &inst = *mo.instances.front();
    const Transform3d no_offset = inst.get_matrix_no_offset();
    const std::vector<LayOnFacePlane> planes = lay_on_face_planes(mo, no_offset);
    const Vec3d point = inst.get_matrix().inverse() * (o + hit.t * d);
    // A tap lands on the mesh, so allow a little more than the CLI's 0.01 mm for faces Orca flattens slightly.
    const int i = find_plane_at_point(planes, no_offset, point, 0.1);
    if (i < 0)
        return false;
    push_undo();
    lay_on_face(mo, 0, planes[i].normal);
    return true;
}

// ---- Brim ears (Orca's GLGizmoBrimEars): points on the object, in its own coordinates, each with a radius; Brim.cpp
// prints an ear at each when the object's brim type is "painted".
static ModelObject *object_at(jint obj) { return obj >= 0 && size_t(obj) < g_model.objects.size() ? g_model.objects[obj] : nullptr; }

// World x, y, z and radius per ear of obj (instance 0).
JNIEXPORT jfloatArray JNICALL Java_app_orcadroid_Native_brimEars(JNIEnv *env, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<float> out;
    if (ModelObject *mo = object_at(obj); mo && !mo->instances.empty())
        for (BrimPoint p : mo->brim_points) {
            const Vec3f w = p.transform(mo->instances.front()->get_matrix());
            out.insert(out.end(), {w.x(), w.y(), w.z(), p.head_front_radius});
        }
    jfloatArray arr = env->NewFloatArray(jsize(out.size()));
    env->SetFloatArrayRegion(arr, 0, jsize(out.size()), out.data());
    return arr;
}

// Orca's default ear radius: 8 first-layer line widths, within 0.1..100 mm.
JNIEXPORT jfloat JNICALL Java_app_orcadroid_Native_brimEarDefaultRadius(JNIEnv *, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    const DynamicPrintConfig cfg = current_config();
    const double nozzle = cfg.option<ConfigOptionFloats>("nozzle_diameter")->get_at(0);
    return std::clamp(float(cfg.get_abs_value("initial_layer_line_width", nozzle) * 8.), 0.1f, 100.f);
}

// An ear where the world ray meets obj (Orca adds one where the mouse clicks the object).
JNIEXPORT void JNICALL Java_app_orcadroid_Native_addBrimEar(JNIEnv *env, jclass, jint obj, jfloat radius, jfloat ox, jfloat oy, jfloat oz,
                                                            jfloat dx, jfloat dy, jfloat dz)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    ModelObject *mo = object_at(obj);
    const Vec3d o(ox, oy, oz), d(dx, dy, dz);
    const RayHit hit = ray_hit(o, d);
    if (!mo || hit.obj != obj)
        return throw_java(env, "Tap the selected object near the bed where an ear goes");
    push_undo();
    const Vec3d local = mo->instances.front()->get_matrix().inverse() * (o + hit.t * d);
    mo->brim_points.emplace_back(local.cast<float>(), std::clamp(float(radius), 0.1f, 100.f));
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_removeBrimEar(JNIEnv *, jclass, jint obj, jint index)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (ModelObject *mo = object_at(obj); mo && index >= 0 && size_t(index) < mo->brim_points.size()) {
        push_undo();
        mo->brim_points.erase(mo->brim_points.begin() + index);
    }
}

JNIEXPORT void JNICALL Java_app_orcadroid_Native_clearBrimEars(JNIEnv *, jclass, jint obj)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (ModelObject *mo = object_at(obj); mo && !mo->brim_points.empty()) {
        push_undo();
        mo->brim_points.clear();
    }
}

// GLGizmoBrimEars::generate_points (a gizmo member upstream, copied): corners sharper than max_angle, after
// simplifying the outline by the detection length.
static Points brim_ear_points(Polygon poly, float detection_length, float max_angle, bool is_outer)
{
    const coordf_t angle_threshold = (180 - max_angle) * PI / 180.0;
    if (detection_length > 0) {
        Points points = poly.points;
        points.push_back(points.front());
        points = MultiPoint::_douglas_peucker(points, detection_length / SCALING_FACTOR);
        if (points.size() > 4)
            points.erase(points.end() - 1);
        poly.points = points;
    }
    return is_outer ? poly.convex_points(angle_threshold) : poly.concave_points(angle_threshold);
}

// Orca's Auto-generate: the object's first layer (GLGizmoBrimEars::first_layer_slicer, at 0.1 mm) gets an ear at
// each sharp corner; returns how many were added.
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_autoBrimEars(JNIEnv *env, jclass, jint obj, jfloat radius, jfloat maxAngle,
                                                             jfloat detection)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    ModelObject *mo = object_at(obj);
    if (!mo || mo->instances.empty())
        return throw_java(env, "Bad object index"), 0;
    const Transform3d inst = mo->instances.front()->get_matrix();
    MeshSlicingParamsEx params;
    params.mode = MeshSlicingParams::SlicingMode::Regular;
    params.closing_radius = 0.1f;
    params.extra_offset = 0.05f;
    params.resolution = 0.01;
    ExPolygons part_ex, negative_ex;
    for (const ModelVolume *v : mo->volumes) {
        if (!v->is_model_part() && !v->is_negative_volume())
            continue;
        indexed_triangle_set its = v->mesh().its;
        if (its.indices.empty())
            continue;
        MeshSlicingParamsEx p(params);
        p.trafo = p.trafo * inst * v->get_matrix();
        if (p.trafo.rotation().determinant() < 0.)
            its_flip_triangles(its);
        ExPolygons layer = slice_mesh_ex(its, std::vector<float>{0.1f}, p).front();
        if (v->is_model_part())
            part_ex = union_ex(part_ex, layer);
        else
            negative_ex = union_ex(negative_ex, layer);
    }
    const ExPolygons first_layer = diff_ex(part_ex, negative_ex);
    Points ears;
    for (const ExPolygon &e : first_layer) {
        append(ears, brim_ear_points(e.contour, detection, maxAngle, true));
        Polygons holes = e.holes;
        polygons_reverse(holes);
        for (const Polygon &h : holes)
            append(ears, brim_ear_points(h, detection, maxAngle, false));
    }
    push_undo();
    int added = 0;
    for (const Point &p : ears) {
        const Vec3d local = inst.inverse() * Vec3d(unscale<double>(p.x()), unscale<double>(p.y()), -0.0001);
        const BrimPoint bp(local.cast<float>(), std::clamp(float(radius), 0.1f, 100.f));
        // Orca's add_point_to_cache skips duplicates.
        if (std::find(mo->brim_points.begin(), mo->brim_points.end(), bp) == mo->brim_points.end()) {
            mo->brim_points.push_back(bp);
            ++added;
        }
    }
    return added;
}

// A text volume's options in TextArgs order: text, font, then "size depth boldness skew angle char_gap line_gap
// align type" (tab separated); empty if the volume holds no text.
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_getText(JNIEnv *env, jclass, jint obj, jint vol)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out;
    if (obj >= 0 && size_t(obj) < g_model.objects.size() && vol >= 0 && size_t(vol) < g_model.objects[obj]->volumes.size()) {
        const ModelObject &mo = *g_model.objects[obj];
        const ModelVolume &v = *mo.volumes[vol];
        if (v.text_configuration) {
            const TextConfiguration &tc = *v.text_configuration;
            const FontProp &fp = tc.style.prop;
            const double angle = -text_angle(mo.instances.front()->get_matrix() * v.get_matrix()) * 180. / M_PI;
            std::ostringstream ss;
            ss << fp.size_in_mm << '\t' << (v.emboss_shape ? v.emboss_shape->projection.depth : 1.) << '\t' << fp.boldness.value_or(0.f)
               << '\t' << fp.skew.value_or(0.f) << '\t' << angle << '\t' << fp.char_gap.value_or(0) << '\t' << fp.line_gap.value_or(0)
               << '\t' << int(fp.align.first) << '\t' << int(v.type());
            // A 3MF from another computer keeps only the font's file name: fall back to a system font of that name.
            std::string font = tc.style.path;
            if (!boost::filesystem::exists(font))
                font = "/system/fonts/" + boost::filesystem::path(font).filename().string();
            out = {tc.text, font, ss.str()};
        }
    }
    jobjectArray arr = env->NewObjectArray(jsize(out.size()), env->FindClass("java/lang/String"), nullptr);
    for (size_t k = 0; k < out.size(); ++k) {
        jstring js = env->NewStringUTF(out[k].c_str());
        env->SetObjectArrayElement(arr, jsize(k), js);
        env->DeleteLocalRef(js);
    }
    return arr;
}

} // extern "C"
