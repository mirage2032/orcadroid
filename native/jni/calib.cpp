// Calibration tests (Plater::calib_* and calib_dlg.cpp).
#include "orcajni.hpp"

extern "C" {

// ---- Calibration (Orca's Calibration menu: Plater::calib_* with the parameters of calib_dlg.cpp). Each test starts a
// new project with Orca's model from resources/calib, sets Orca's overrides on the edited presets and the object, and
// stores the Calib_Params the G-code generator reads. g_mutex held throughout.
// shortcut: belt printers (_calib_apply_belt_mode, belt temperature towers) are not handled.

// Plater::new_project + add_model: the model replaces the scene, centred on the current plate. Orca's new project also
// drops the undo history, so a calibration cannot be undone into a model that keeps its calibration G-code.
static ModelObject *calib_load(const std::string &file)
{
    Model loaded = Model::read_from_file(file, nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
    if (loaded.objects.empty())
        throw std::runtime_error("Could not load " + file);
    for (ModelObject *mo : loaded.objects)
        if (mo->instances.empty())
            mo->add_instance();
    g_undo.clear();
    g_redo.clear();
    touch_model();
    g_model = std::move(loaded);
    g_calib = Calib_Params();
    g_model.center_instances_around_point(bed_center() + plate_origin(bed_box(), g_current_plate));
    for (ModelObject *mo : g_model.objects)
        mo->ensure_on_bed();
    return g_model.objects.front();
}

// Plater::cut_horizontal on object 0, instance 0: the kept piece replaces the object.
static void cut_horizontal(double z, ModelObjectCutAttributes attributes)
{
    ModelObject *object = g_model.objects.front();
    const Vec3d offset = object->instances.front()->get_offset();
    Cut cut(object, 0, Geometry::translation_transform(z * Vec3d::UnitZ() - offset), attributes);
    const ModelObjectPtrs pieces = cut.perform_with_plane();
    for (const ModelObject *p : pieces)
        g_model.add_object(*p)->ensure_on_bed();
    g_model.delete_object(size_t(0));
}

static double nozzle_at(const DynamicPrintConfig &printer, int extruder, double fallback)
{
    const auto *opt = printer.option<ConfigOptionFloats>("nozzle_diameter");
    if (!opt || opt->values.empty())
        return fallback;
    const double d = opt->values[std::min<size_t>(size_t(std::max(extruder, 0)), opt->values.size() - 1)];
    return d > 0 ? d : fallback;
}

static void raise_max_layer_height(DynamicPrintConfig *printer, double layer_height)
{
    if (auto *max_lh = printer->option<ConfigOptionFloats>("max_layer_height"))
        for (double &v : max_lh->values)
            v = std::max(v, layer_height);
}

static void calib_temp(Calib_Params params)
{
    constexpr double base_nozzle = 0.4, block_height = 10.0;
    constexpr int temp_step = 5;
    calib_load(resources_dir() + "/calib/temperature_tower/temperature_tower.drc");
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    const long start_temp = lround(params.start);
    const double nozzle_diameter = nozzle_at(*printer_config, params.extruder_id, base_nozzle);
    const double nozzle_scale = nozzle_diameter / base_nozzle;
    // The tower has 5 °C blocks from 500 down: cut off the blocks above the start and below the end temperature.
    auto obj_bb = g_model.objects[0]->bounding_box_exact();
    long block_count = lround((500 - params.end) / temp_step + 1);
    if (block_count > 0 && block_count * block_height - EPSILON < obj_bb.size().z())
        cut_horizontal(block_count * block_height - EPSILON, ModelObjectCutAttribute::KeepLower);
    obj_bb = g_model.objects[0]->bounding_box_exact();
    block_count = lround((500 - params.start) / temp_step);
    if (block_count > 0 && block_count * block_height + EPSILON < obj_bb.size().z())
        cut_horizontal(block_count * block_height + EPSILON, ModelObjectCutAttribute::KeepUpper);
    ModelObject *obj = g_model.objects[0];
    if (params.nozzle_based_resize && std::abs(nozzle_scale - 1.0) > EPSILON)
        obj->scale(nozzle_scale, nozzle_scale, nozzle_scale);
    obj->ensure_on_bed();
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    set_config_values<int, ConfigOptionInts>(filament_config, "nozzle_temperature_initial_layer", int(start_temp));
    set_config_values<int, ConfigOptionInts>(filament_config, "nozzle_temperature", int(start_temp));
    if (params.nozzle_based_resize)
        obj->config.set_key_value("layer_height", new ConfigOptionFloat(nozzle_diameter / 2));
    obj->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj->config.set_key_value("brim_width", new ConfigOptionFloat(5.0));
    obj->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    obj->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
    obj->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
    obj->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    if (params.nozzle_based_resize)
        print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(nozzle_diameter / 2));
    g_calib = params;
}

static void calib_max_vol_speed(Calib_Params params)
{
    ModelObject *obj = calib_load(resources_dir() + "/calib/volumetric_speed/SpeedTestStructure.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto &obj_cfg = obj->config;
    const BoundingBoxf bed_ext = get_extents(printer_config->option<ConfigOptionPoints>("printable_area")->values);
    const double scale_obj = (bed_ext.size().x() - 10) / obj->bounding_box_exact().size().x();
    if (scale_obj < 1.0)
        obj->scale(scale_obj, 1, 1);
    const double nozzle_diameter = printer_config->option<ConfigOptionFloats>("nozzle_diameter")->values[0];
    const double line_width = nozzle_diameter * 1.75, layer_height = nozzle_diameter * 0.8;
    raise_max_layer_height(printer_config, layer_height);
    const double max_vol = filament_config->option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0);
    set_config_values<double, ConfigOptionFloats>(filament_config, "filament_max_volumetric_speed", std::max(max_vol, 200.0));
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    obj_cfg.set_key_value("enable_overhang_speed", new ConfigOptionBoolsNullable(1, false));
    obj_cfg.set_key_value("wall_loops", new ConfigOptionInt(1));
    obj_cfg.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj_cfg.set_key_value("top_shell_layers", new ConfigOptionInt(0));
    obj_cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
    obj_cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    obj_cfg.set_key_value("outer_wall_line_width", new ConfigOptionFloatOrPercent(line_width, false));
    obj_cfg.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    obj_cfg.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterAndInner));
    obj_cfg.set_key_value("brim_width", new ConfigOptionFloat(5.0));
    obj_cfg.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    obj_cfg.set_key_value("precise_z_height", new ConfigOptionBool(false));
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("spiral_starting_flow_ratio", new ConfigOptionFloat(1));
    print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    const double height = (params.end - params.start + 1) / params.step;
    if (height < obj->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    // The generator steps the speed in mm/s: convert the volumetric range with the wall's cross-section.
    const double mm3_per_mm = Flow(float(line_width), float(layer_height), float(nozzle_diameter)).mm3_per_mm() *
                              filament_config->option<ConfigOptionFloatsNullable>("filament_flow_ratio")->get_at(0);
    params.end /= mm3_per_mm;
    params.start /= mm3_per_mm;
    params.step /= mm3_per_mm;
    g_calib = params;
}

static void calib_retraction(Calib_Params params)
{
    ModelObject *obj = calib_load(resources_dir() + "/calib/retraction/retraction_tower.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
    const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0));
    const float layer_height = nozzle_diameter <= 0.1f ? 0.05f : nozzle_diameter <= 0.2f ? 0.1f : 0.2f;
    raise_max_layer_height(printer_config, layer_height);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    printer_config->set_key_value("use_firmware_retraction", new ConfigOptionBool(false));
    obj->config.set_key_value("wall_loops", new ConfigOptionInt(2));
    obj->config.set_key_value("top_shell_layers", new ConfigOptionInt(0));
    obj->config.set_key_value("bottom_shell_layers", new ConfigOptionInt(3));
    obj->config.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(layer_height));
    obj->config.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    obj->config.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spAligned));
    obj->config.set_key_value("wall_sequence", new ConfigOptionEnum<WallSequence>(WallSequence::InnerOuter));
    obj->config.set_key_value("overhang_reverse", new ConfigOptionBool(false));
    obj->config.set_key_value("precise_z_height", new ConfigOptionBool(false));
    obj->config.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
    // Orca cuts EPSILON (1e-4) below a ring edge of the tower (1.4 + n mm); there cut_mesh leaves the left tower's cap
    // broken and that tower slices away. 0.01 mm below the edge caps cleanly and prints the same layers.
    const double height = 1.0 + 0.4 + (params.end - params.start) / params.step - 0.01;
    if (height < obj->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    g_calib = params;
}

static void calib_vfa(Calib_Params params)
{
    calib_load(resources_dir() + "/calib/vfa/vfa.drc");
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    const double nozzle_diameter = nozzle_at(*printer_config, params.extruder_id, vfa_base_nozzle_diameter);
    // shortcut: no "Auto-adjust to max volumetric speed" (VFA_Test_Dlg lowers the layer height when the end speed
    // exceeds the filament's limit); the tower uses nozzle/2.
    const double layer_height = params.vfa_layer_height > 0.0 ? params.vfa_layer_height : nozzle_diameter / 2.0;
    const double height = vfa_base_block_height * ((params.end - params.start) / params.step + 1) - EPSILON;
    if (height < g_model.objects[0]->bounding_box_exact().size().z())
        cut_horizontal(height, ModelObjectCutAttribute::KeepLower);
    ModelObject *obj = g_model.objects[0];
    if (params.nozzle_based_resize) {
        const double xy_scale = nozzle_diameter / vfa_base_nozzle_diameter;
        const double z_scale = (vfa_layers_per_block * layer_height) / vfa_base_block_height;
        if (std::abs(xy_scale - 1.0) > EPSILON || std::abs(z_scale - 1.0) > EPSILON)
            obj->scale(xy_scale, xy_scale, z_scale);
    }
    obj->ensure_on_bed();
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    set_config_values<bool, ConfigOptionBoolsNullable>(print_config, "enable_overhang_speed", false);
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("wall_loops", new ConfigOptionInt(1));
    print_config->set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    print_config->set_key_value("top_shell_layers", new ConfigOptionInt(0));
    print_config->set_key_value("bottom_shell_layers", new ConfigOptionInt(1));
    print_config->set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("detect_thin_wall", new ConfigOptionBool(false));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    if (params.nozzle_based_resize) {
        print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(layer_height));
        obj->config.set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    }
    obj->config.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj->config.set_key_value("brim_width", new ConfigOptionFloat(3.0));
    obj->config.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    params.vfa_layer_height = params.nozzle_based_resize ? layer_height : 0.0;
    g_calib = params;
}


// CalibUtils' update_speed_parameter / generate_max_speed_parameter_value: speeds capped by the filament's max
// volumetric speed. shortcut: first extruder only (Orca indexes per extruder type and nozzle volume).
static double max_speed_for(const DynamicPrintConfig &filament, float line_width, float layer_height, float nozzle)
{
    return filament.option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0) /
           Flow(line_width, layer_height, nozzle).mm3_per_mm();
}

static void calib_flowrate(bool linear, int pass, InfillPattern pattern)
{
    const std::string dir = resources_dir() + "/calib/filament_flow/";
    calib_load(dir + (linear ? (pass == 1 ? "Orca-LinearFlow.3mf" : "Orca-LinearFlow_fine.3mf")
                             : (pass == 1 ? "flowrate-test-pass1.3mf" : "flowrate-test-pass2.3mf")));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    // adjust_settings_for_flowrate_calib
    const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->values[0]);
    const float xy_scale = nozzle_diameter / 0.6f;
    double first_layer_height = print_config->option<ConfigOptionFloat>("initial_layer_print_height")->value;
    const double layer_height = nozzle_diameter / 2.0;
    first_layer_height = std::max(first_layer_height, layer_height);
    // Orca scales the selection (all test objects) as a group: sizes and their spacing.
    const double zscale = (first_layer_height + 9 * layer_height) / 2;
    const double s = xy_scale > 1.2f ? xy_scale : 1.0;
    BoundingBoxf3 group;
    for (const ModelObject *mo : g_model.objects)
        group.merge(mo->instance_bounding_box(0));
    const Vec3d c = group.center();
    for (ModelObject *mo : g_model.objects) {
        ModelInstance *inst = mo->instances.front();
        inst->set_scaling_factor(inst->get_scaling_factor().cwiseProduct(Vec3d(s, s, zscale)));
        const Vec3d o = inst->get_offset();
        inst->set_offset(Vec3d(c.x() + (o.x() - c.x()) * s, c.y() + (o.y() - c.y()) * s, o.z()));
    }
    const double cur_flowrate = filament_config->option<ConfigOptionFloats>("filament_flow_ratio")->get_at(0);
    const float infill_line_width = nozzle_diameter * 1.2f;
    const double cap = max_speed_for(*filament_config, infill_line_width, float(layer_height), nozzle_diameter) /
                       (linear ? (cur_flowrate + (pass == 2 ? 0.035 : 0.05)) / cur_flowrate : (pass == 1 ? 1.2 : 1));
    auto capped = [&](const char *key) {
        auto values = print_config->option<ConfigOptionFloatsNullable>(key)->values;
        for (double &v : values)
            v = std::floor(std::min(v, cap));
        return new ConfigOptionFloatsNullable(values);
    };
    for (ModelObject *obj : g_model.objects) {
        obj->ensure_on_bed();
        auto &cfg = obj->config;
        cfg.set_key_value("wall_loops", new ConfigOptionInt(1));
        cfg.set_key_value("only_one_wall_top", new ConfigOptionBool(true));
        cfg.set_key_value("thick_internal_bridges", new ConfigOptionBool(false));
        cfg.set_key_value("enable_extra_bridge_layer", new ConfigOptionEnum<EnableExtraBridgeLayer>(eblDisabled));
        cfg.set_key_value("internal_bridge_density", new ConfigOptionPercent(100));
        cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(35));
        cfg.set_key_value("min_width_top_surface", new ConfigOptionFloatOrPercent(100, true));
        cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(2));
        cfg.set_key_value("top_shell_layers", new ConfigOptionInt(5));
        cfg.set_key_value("top_shell_thickness", new ConfigOptionFloat(0));
        cfg.set_key_value("bottom_shell_thickness", new ConfigOptionFloat(0));
        cfg.set_key_value("detect_thin_wall", new ConfigOptionBool(true));
        cfg.set_key_value("filter_out_gap_fill", new ConfigOptionFloat(0));
        cfg.set_key_value("sparse_infill_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
        cfg.set_key_value("top_surface_line_width", new ConfigOptionFloatOrPercent(infill_line_width, false));
        cfg.set_key_value("internal_solid_infill_line_width", new ConfigOptionFloatOrPercent(infill_line_width, false));
        cfg.set_key_value("top_surface_pattern", new ConfigOptionEnum<InfillPattern>(pattern));
        const auto *top_solid_flow = dynamic_cast<const ConfigOptionFloatsNullable *>(cfg.option("top_solid_infill_flow_ratio"));
        cfg.set_key_value("top_solid_infill_flow_ratio", new ConfigOptionFloatsNullable(top_solid_flow ? top_solid_flow->size() : 1, 1.0f));
        cfg.set_key_value("infill_direction", new ConfigOptionFloat(45));
        cfg.set_key_value("solid_infill_direction", new ConfigOptionFloat(135));
        cfg.set_key_value("center_of_surface_pattern", new ConfigOptionEnum<CenterOfSurfacePattern>(CenterOfSurfacePattern::Each_Surface));
        cfg.set_key_value("separated_infills", new ConfigOptionBool(false));
        cfg.set_key_value("align_infill_direction_to_model", new ConfigOptionBool(true));
        cfg.set_key_value("ironing_type", new ConfigOptionEnum<IroningType>(IroningType::NoIroning));
        cfg.set_key_value("internal_solid_infill_speed", capped("internal_solid_infill_speed"));
        cfg.set_key_value("top_surface_speed", capped("top_surface_speed"));
        cfg.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
        cfg.set_key_value("gap_fill_target", new ConfigOptionEnum<GapFillTarget>(GapFillTarget::gftNowhere));
        cfg.set_key_value("calib_flowrate_topinfill_special_order", new ConfigOptionBool(true));
        cfg.set_key_value("top_surface_fill_order", new ConfigOptionEnum<SurfaceFillOrder>(SurfaceFillOrder::Default));
        // The flow offset is in the name: flowrate_<n>, with 'm' for minus.
        std::string n = obj->name.size() > 9 ? obj->name.substr(9) : std::string();
        if (!n.empty() && n[0] == 'm')
            n[0] = '-';
        float modifier = 1.0f;
        try { modifier = std::stof(n); } catch (...) {}
        cfg.set_key_value("print_flow_ratio", new ConfigOptionFloat(linear ? (cur_flowrate + modifier) / cur_flowrate : 1.0f + modifier / 100.f));
    }
    print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
    print_config->set_key_value("layer_height", new ConfigOptionFloat(layer_height));
    print_config->set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
    print_config->set_key_value("initial_layer_print_height", new ConfigOptionFloat(first_layer_height));
    print_config->set_key_value("reduce_crossing_wall", new ConfigOptionBool(true));
    print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
}

// Plater::calib_pa for the line and tower methods.
static void calib_pa(const Calib_Params &params)
{
    const bool tower = params.mode == CalibMode::Calib_PA_Tower;
    calib_load(resources_dir() + (tower ? "/calib/pressure_advance/tower_with_seam.drc"
                                        : "/calib/pressure_advance/pressure_advance_test.drc"));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    print_config->set_key_value("overhang_reverse", new ConfigOptionBool(false));
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    if (tower) { // _calib_pa_tower
        const float nozzle_diameter = float(printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0));
        print_config->set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));
        filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{1.0f});
        auto &obj_cfg = g_model.objects[0]->config;
        obj_cfg.set_key_value("alternate_extra_wall", new ConfigOptionBool(false));
        // update_speed_parameter: walls at the filament's volumetric limit.
        const float layer_height = float(print_config->option<ConfigOptionFloat>("layer_height")->value);
        float line_width = float(print_config->get_abs_value("line_width", nozzle_diameter));
        if (line_width <= 0.f)
            line_width = Flow::auto_extrusion_width(frPerimeter, nozzle_diameter);
        const double max_speed = max_speed_for(*filament_config, line_width, layer_height, nozzle_diameter);
        for (const char *key : {"outer_wall_speed", "inner_wall_speed"})
            if (auto *opt = print_config->option<ConfigOptionFloatsNullable>(key); opt && !opt->values.empty())
                opt->values[0] = max_speed;
        obj_cfg.set_key_value("seam_position", new ConfigOptionEnum<SeamPosition>(spRear));
        obj_cfg.set_key_value("wall_loops", new ConfigOptionInt(2));
        obj_cfg.set_key_value("top_shell_layers", new ConfigOptionInt(0));
        obj_cfg.set_key_value("bottom_shell_layers", new ConfigOptionInt(0));
        obj_cfg.set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
        obj_cfg.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btEar));
        obj_cfg.set_key_value("brim_object_gap", new ConfigOptionFloat(.0f));
        obj_cfg.set_key_value("brim_ears_max_angle", new ConfigOptionFloat(135.f));
        obj_cfg.set_key_value("brim_width", new ConfigOptionFloat(6.f));
        obj_cfg.set_key_value("seam_slope_type", new ConfigOptionEnum<SeamScarfType>(SeamScarfType::None));
        print_config->set_key_value("max_volumetric_extrusion_rate_slope", new ConfigOptionFloat(0));
        const double new_height = std::ceil((params.end - params.start) / params.step) + 1;
        if (new_height < g_model.objects[0]->bounding_box_exact().size().z())
            cut_horizontal(new_height, ModelObjectCutAttribute::KeepLower);
    }
    g_calib = params;
}

// Plater.cpp's has_junction_deviation: Marlin 2 with a junction deviation set.
static bool has_junction_deviation(const DynamicPrintConfig *printer_config)
{
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const auto *jd = printer_config->option<ConfigOptionFloats>("machine_max_junction_deviation");
    return flavor && flavor->value == GCodeFlavor::gcfMarlinFirmware && jd && !jd->values.empty() && jd->values.front() > 0.0;
}

// Plater::_calib_pa_pattern: one "handle" cube per (speed, acceleration) pair, arranged on the plate; the pattern itself is
// custom G-code generated at each slice (pa_pattern_gcode). shortcut: tests that do not fit stay on plate 1 (Orca adds plates).
static void calib_pa_pattern(const Calib_Params &params)
{
    std::vector<double> speeds{params.speeds}, accels{params.accelerations};
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    DynamicPrintConfig &print_config = g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    const double nozzle_diameter = printer_config->option<ConfigOptionFloats>("nozzle_diameter")->get_at(0);
    set_config_values<bool, ConfigOptionBoolsNullable>(filament_config, "filament_retract_when_changing_layer", false);
    set_config_values<bool, ConfigOptionBoolsNullable>(filament_config, "filament_wipe", false);
    set_config_values<bool, ConfigOptionBools>(printer_config, "wipe", false);
    set_config_values<bool, ConfigOptionBools>(printer_config, "retract_when_changing_layer", false);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool(false));

    double accel = print_config.get_abs_value_at("outer_wall_acceleration", params.extruder_id);
    if (accel == 0)
        accel = print_config.get_abs_value_at("inner_wall_acceleration", params.extruder_id);
    if (accel == 0)
        accel = print_config.get_abs_value_at("default_acceleration", params.extruder_id);
    if (accels.empty())
        accels.assign({accel});
    else
        accel = *std::max_element(accels.begin(), accels.end()); // the largest sizes the pattern
    set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_acceleration", accel);
    print_config.set_key_value("print_sequence", new ConfigOptionEnum(PrintSequence::ByLayer));

    if (!has_junction_deviation(printer_config) && print_config.get_abs_value_at("default_jerk", params.extruder_id) > 0) {
        double jerk = print_config.get_abs_value_at("outer_wall_jerk", params.extruder_id);
        if (jerk == 0)
            jerk = print_config.get_abs_value_at("inner_wall_jerk", params.extruder_id);
        if (jerk == 0)
            jerk = print_config.get_abs_value_at("default_jerk", params.extruder_id);
        for (const char *key : {"default_jerk", "outer_wall_jerk", "inner_wall_jerk", "top_surface_jerk", "infill_jerk", "travel_jerk"})
            set_config_values<double, ConfigOptionFloatsNullable>(&print_config, key, jerk);
    }
    if (has_junction_deviation(printer_config))
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "default_junction_deviation", 0);

    const SuggestedConfigCalibPAPattern suggested;
    for (const auto &opt : suggested.floats_pairs)
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, opt.first, opt.second[0]);
    for (const auto &opt : suggested.nozzle_ratio_pairs)
        print_config.set_key_value(opt.first, new ConfigOptionFloatOrPercent(nozzle_diameter * opt.second / 100, false));
    for (const auto &opt : suggested.int_pairs)
        print_config.set_key_value(opt.first, new ConfigOptionInt(opt.second));
    print_config.set_key_value(suggested.brim_pair.first, new ConfigOptionEnum<BrimType>(suggested.brim_pair.second));
    print_config.set_key_value("enable_wrapping_detection", new ConfigOptionBool(false));

    if (speeds.empty()) {
        const double speed = CalibPressureAdvance::find_optimal_PA_speed(g_bundle->full_config(), print_config.get_abs_value("line_width", nozzle_diameter),
                                                                         print_config.get_abs_value("layer_height"), 0, 0);
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_speed", speed);
        speeds.assign({speed});
    } else if (speeds.size() == 1)
        set_config_values<double, ConfigOptionFloatsNullable>(&print_config, "outer_wall_speed", speeds.front());

    // new_project + load_generic_subobject("Cube"): a fresh plate with one cube, its mesh centred on its origin.
    Model model;
    ModelObject *cube = model.add_object();
    cube->name = "Cube";
    cube->add_volume(TriangleMesh(its_make_cube(10, 10, 10)));
    cube->center_around_origin(false);
    cube->add_instance();
    g_undo.clear();
    g_redo.clear();
    g_model = std::move(model);
    cube = g_model.objects.front();

    const DynamicPrintConfig full_config = g_bundle->full_config();
    const Vec2d o = plate_origin(bed_box(), g_current_plate);
    const Vec3d origin(o.x(), o.y(), 0.);
    // The pattern keeps a reference to its Calib_Params (Orca's lives in the dialog): it must be g_calib, which outlives it.
    g_calib = params;
    CalibPressureAdvancePattern pa_pattern(g_calib, full_config, g_bundle->is_bbl_vendor(), *cube, origin);

    // Arranged at pattern size (plus spacing), then shrunk back to the handle.
    BoundingBoxf3 bb = cube->raw_bounding_box();
    cube->scale((pa_pattern.print_size_x() + 4) / bb.size().x(), (pa_pattern.print_size_y() + 4) / bb.size().y(), pa_pattern.max_layer_z() / bb.size().z());
    arrangement::ArrangePolygons items;
    {
        arrangement::ArrangeParams ap;
        const Points bedpts = arrangement::get_shrink_bedpts(&full_config, ap);
        for (size_t i = 0; i < speeds.size() * accels.size(); ++i) {
            arrangement::ArrangePolygon p;
            cube->instances[0]->get_arrange_polygon(&p);
            p.bed_idx = 0;
            items.emplace_back(p);
        }
        arrangement::arrange(items, bedpts, ap);
    }
    bb = cube->raw_bounding_box();
    cube->scale(pa_pattern.handle_xy_size() / bb.size().x(), pa_pattern.handle_xy_size() / bb.size().y(), pa_pattern.max_layer_z() / bb.size().z());

    for (size_t i = 0; i < items.size(); ++i) {
        const double tspd = speeds[i % speeds.size()], tacc = accels[i / speeds.size()];
        ModelObject *obj = i == 0 ? cube : g_model.add_object(*cube);
        obj->name = "pa_pattern_" + std::to_string(int(tspd)) + "_" + std::to_string(int(tacc));
        if (speeds.size() > 1)
            obj->config.set_key_value("outer_wall_speed", new ConfigOptionFloatsNullable(1, tspd));
        if (accels.size() > 1)
            obj->config.set_key_value("outer_wall_acceleration", new ConfigOptionFloatsNullable(1, tacc));
        const Vec3d offset(unscale<double>(items[i].translation(X)), unscale<double>(items[i].translation(Y)), 0);
        obj->instances[0]->set_offset(origin + offset + pa_pattern.handle_pos_offset());
        obj->ensure_on_bed();
    }
    g_model.calib_pa_pattern = std::make_unique<CalibPressureAdvancePattern>(pa_pattern);
}

// Plater::_calib_pa_pattern_gen_gcode, before each slice: the pattern of every handle on the current plate, merged layer
// by layer into the plate's custom G-code.
void pa_pattern_gcode(const DynamicPrintConfig &config)
{
    if (!g_model.calib_pa_pattern || g_calib.mode != CalibMode::Calib_PA_Pattern)
        return;
    const BoundingBoxf bed = bed_box();
    const Vec2d o = plate_origin(bed, g_current_plate);
    std::vector<CustomGCode::Info> mgc;
    for (const ModelObject *obj : g_model.objects)
        if (plate_of(bed, *obj) == g_current_plate)
            mgc.emplace_back(g_model.calib_pa_pattern->generate_custom_gcodes(config, g_bundle->is_bbl_vendor(), *obj, Vec3d(o.x(), o.y(), 0.)));
    g_model.curr_plate_index = g_current_plate;
    if (mgc.empty())
        return;
    CustomGCode::Info &pcgc = g_model.plates_custom_gcodes[g_current_plate];
    pcgc = std::move(mgc[0]);
    for (size_t i = 0; i < pcgc.gcodes.size(); ++i)
        for (size_t k = 1; k < mgc.size(); ++k)
            pcgc.gcodes[i].extra += mgc[k].gcodes[i].extra;
}

// Plater.cpp's zero_pressure_advance_where_disabled: PA 0 where it is off, so a stored value cannot skew the test.
static void zero_pressure_advance_where_disabled(DynamicPrintConfig *filament_config)
{
    auto enable_pa = filament_config->option<ConfigOptionBools>("enable_pressure_advance");
    auto pa = filament_config->option<ConfigOptionFloats>("pressure_advance");
    auto adaptive_pa = filament_config->option<ConfigOptionBools>("adaptive_pressure_advance");
    if (!enable_pa || !pa || !adaptive_pa || pa->empty() || adaptive_pa->empty())
        return;
    if (pa->size() < enable_pa->size())
        pa->resize(enable_pa->size());
    if (adaptive_pa->size() < enable_pa->size())
        adaptive_pa->resize(enable_pa->size());
    for (size_t v = 0; v < enable_pa->size(); ++v)
        if (!enable_pa->get_at(v)) {
            enable_pa->values[v] = true;
            pa->values[v] = 0.0;
            adaptive_pa->values[v] = false;
        }
}

// Plater::calib_input_shaping_freq / calib_input_shaping_damp / Calib_Cornering: one of the ringing towers (or SCV-V2), a
// fast single-wall spiral at the machine's limits; the G-code steps the shaper or the jerk / junction deviation per layer.
static void calib_motion(const Calib_Params &params)
{
    const bool cornering = params.mode == CalibMode::Calib_Cornering;
    calib_load(resources_dir() + (params.test_model == 0 ? "/calib/input_shaping/ringing_tower.drc"
                                  : params.test_model == 1 ? "/calib/input_shaping/fast_tower_test.drc"
                                                           : "/calib/cornering/SCV-V2.drc"));
    auto *print_config = &g_bundle->prints.get_edited_preset().config;
    auto *filament_config = &g_bundle->filaments.get_edited_preset().config;
    auto *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    if (has_junction_deviation(printer_config)) {
        const double jd = cornering ? params.end : std::max(printer_config->option<ConfigOptionFloats>("machine_max_junction_deviation")->values.front(), 0.25);
        printer_config->set_key_value("machine_max_junction_deviation", new ConfigOptionFloats{jd});
        set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_junction_deviation", 0);
    } else {
        const double jerk = flavor && flavor->value == GCodeFlavor::gcfKlipper ? 5.0 : 10.0;
        for (const char *k : {"machine_max_jerk_x", "machine_max_jerk_y"})
            printer_config->set_key_value(k, new ConfigOptionFloats{cornering ? params.end : std::max(printer_config->option<ConfigOptionFloats>(k)->values.front(), jerk)});
        set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_jerk", 0);
    }
    zero_pressure_advance_where_disabled(filament_config);
    printer_config->set_key_value("resonance_avoidance", new ConfigOptionBool{false});
    printer_config->set_key_value("input_shaping_emit", new ConfigOptionBool{cornering});
    if (cornering) {
        printer_config->set_key_value("input_shaping_type", new ConfigOptionEnum<InputShaperType>(InputShaperType::Disable));
        const double mvs = filament_config->option<ConfigOptionFloats>("filament_max_volumetric_speed")->get_at(0);
        filament_config->set_key_value("filament_max_volumetric_speed", new ConfigOptionFloats{std::max(mvs, 200.0)});
    }
    filament_config->set_key_value("slow_down_layer_time", new ConfigOptionFloats{0.0});
    filament_config->set_key_value("slow_down_min_speed", new ConfigOptionFloats{0.0});
    filament_config->set_key_value("slow_down_for_layer_cooling", new ConfigOptionBools{false});
    if (params.mode == CalibMode::Calib_Input_shaping_freq)
        print_config->set_key_value("layer_height", new ConfigOptionFloat(0.2));
    set_config_values<bool, ConfigOptionBools>(print_config, "enable_overhang_speed", false);
    if (!cornering) {
        // A 100% factor sends Klipper MINIMUM_CRUISE_RATIO=0 with every acceleration change, for the whole test.
        print_config->set_key_value("accel_to_decel_enable", new ConfigOptionBool(true));
        print_config->set_key_value("accel_to_decel_factor", new ConfigOptionPercent(100));
    }
    print_config->set_key_value("timelapse_type", new ConfigOptionEnum<TimelapseType>(tlTraditional));
    print_config->set_key_value("wall_loops", new ConfigOptionInt(1));
    print_config->set_key_value("top_shell_layers", new ConfigOptionInt(0));
    print_config->set_key_value("bottom_shell_layers", new ConfigOptionInt(1));
    print_config->set_key_value("sparse_infill_density", new ConfigOptionPercent(0));
    print_config->set_key_value("detect_thin_wall", new ConfigOptionBool(false));
    print_config->set_key_value("spiral_mode", new ConfigOptionBool(true));
    print_config->set_key_value("spiral_mode_smooth", new ConfigOptionBool(false));
    print_config->set_key_value("bottom_surface_pattern", new ConfigOptionEnum<InfillPattern>(ipRectilinear));
    const double max_speed = std::min(printer_config->option<ConfigOptionFloats>("machine_max_speed_x")->get_at(0),
                                      printer_config->option<ConfigOptionFloats>("machine_max_speed_y")->get_at(0));
    const double max_accel = printer_config->option<ConfigOptionFloats>("machine_max_acceleration_extruding")->get_at(0);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "outer_wall_speed", max_speed);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "default_acceleration", max_accel);
    set_config_values<double, ConfigOptionFloatsNullable>(print_config, "outer_wall_acceleration", max_accel);
    print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
    ModelConfig &obj = g_model.objects[0]->config;
    obj.set_key_value("brim_type", new ConfigOptionEnum<BrimType>(btOuterOnly));
    obj.set_key_value("brim_width", new ConfigOptionFloat(3.0));
    obj.set_key_value("brim_object_gap", new ConfigOptionFloat(0.0));
    g_calib = params;
}

// What Orca's motion test dialogs adapt to: "jd" or "jerk" (cornering units), "rrf" when one frequency range serves both
// axes, then the shaper types the firmware takes (Tab.cpp's input_shaper_types_for_flavor, without Disable).
JNIEXPORT jobjectArray JNICALL Java_app_orcadroid_Native_motionCalibInfo(JNIEnv *env, jclass)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    std::vector<std::string> out{"jerk", ""};
    if (!g_bundle)
        return to_java(env, out);
    const DynamicPrintConfig *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const GCodeFlavor f = flavor ? flavor->value : gcfMarlinLegacy;
    if (has_junction_deviation(printer_config))
        out[0] = "jd";
    if (f == gcfRepRapFirmware)
        out[1] = "rrf";
    using T = InputShaperType;
    const std::vector<T> types = f == gcfKlipper ? std::vector<T>{T::Default, T::ZV, T::MZV, T::ZVD, T::EI, T::TwoHumpEI, T::ThreeHumpEI}
        : f == gcfRepRapFirmware ? std::vector<T>{T::Default, T::MZV, T::ZVD, T::ZVDD, T::ZVDDD, T::EI2, T::EI3, T::DAA}
        : f == gcfMarlinFirmware ? std::vector<T>{T::ZV} : std::vector<T>{T::Default};
    const ConfigOptionDef *def = print_config_def.get("input_shaping_type");
    for (T t : types)
        out.push_back(def->enum_values[size_t(t)]);
    return to_java(env, out);
}

/*
 * Orca's Input shaping Frequency (mode 10), Damping (11) and Cornering (12) tests, checked as their dialogs do: model 0
 * Ringing Tower, 1 Fast Tower, 2 SCV-V2 (cornering); start/end the damping or cornering range (frequency: start is the
 * damping); fx0/fx1 and fy0/fy1 the frequency ranges (damping test: fx0, fy0). Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrateMotion(JNIEnv *env, jclass, jint mode, jint model, jdouble start, jdouble end,
                                                                 jdouble fx0, jdouble fx1, jdouble fy0, jdouble fy1, jstring shaper)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    Calib_Params params;
    params.mode = CalibMode(mode);
    params.test_model = model;
    params.start = start;
    params.end = end;
    params.freqStartX = fx0;
    params.freqEndX = fx1;
    params.freqStartY = fy0;
    params.freqEndY = fy1;
    params.shaper_type = shaper ? to_string(env, shaper) : std::string();
    const DynamicPrintConfig *printer_config = &g_bundle->printers.get_edited_preset().config;
    const auto *flavor = printer_config->option<ConfigOptionEnum<GCodeFlavor>>("gcode_flavor");
    const bool rrf = flavor && flavor->value == gcfRepRapFirmware;
    try {
        for (double v : {start, end, fx0, fx1, fy0, fy1})
            if (!std::isfinite(v))
                throw std::runtime_error("Please input valid values");
        switch (params.mode) {
        case CalibMode::Calib_Input_shaping_freq:
            if (rrf) {
                params.freqStartY = fx0;
                params.freqEndY = fx1;
            }
            if (fx0 < 0 || fx1 > 500 || params.freqStartY < 0 || params.freqEndY > 500 || fx0 >= fx1 || params.freqStartY >= params.freqEndY)
                throw std::runtime_error("Please input valid values:\n(0 < FreqStart < FreqEnd < 500)");
            if (start < 0 || start >= 1)
                throw std::runtime_error("Please input a valid damping factor (0 < Damping/zeta factor <= 1)");
            params.test_model = model == 0 ? 0 : 1;
            break;
        case CalibMode::Calib_Input_shaping_damp:
            if (rrf)
                params.freqStartY = fx0;
            if (fx0 < 0 || fx0 > 500 || params.freqStartY < 0 || params.freqStartY > 500)
                throw std::runtime_error("Please input valid values:\n(0 < Freq < 500)");
            if (start < 0 || end > 1 || start >= end)
                throw std::runtime_error("Please input a valid damping factor (0 <= DampingStart < DampingEnd <= 1)");
            params.test_model = model == 0 ? 0 : 1;
            break;
        case CalibMode::Calib_Cornering: {
            const double max_end = has_junction_deviation(printer_config) ? 0.3 : 100.0;
            if (start < 0 || end > max_end || start >= end) {
                char buf[96];
                snprintf(buf, sizeof buf, "Please input valid values:\n(0 <= Cornering <= %.3f)", max_end);
                throw std::runtime_error(buf);
            }
            break;
        }
        default: throw std::runtime_error("Not a motion test");
        }
        calib_motion(params);
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

/*
 * Orca's flow rate test (FlowRateCalibrationDialog): type 0 Pass 1, 1 Pass 2, 2 YOLO, 3 YOLO perfectionist; pattern 0
 * Archimedean chords, 1 monotonic. Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrateFlow(JNIEnv *env, jclass, jint type, jint pattern)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    try {
        calib_flowrate(type >= 2, type % 2 + 1, pattern == 1 ? ipMonotonic : ipArchimedeanChords);
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

/*
 * Starts one of Orca's calibration tests: mode is CalibMode (Calib_Temp_Tower, Calib_Vol_speed_Tower, Calib_VFA_Tower,
 * Calib_Retraction_tower), with the dialog's start, end, step and "Auto-scale for nozzle". Throws with Orca's message on
 * values its dialog rejects. Returns the object count.
 */
JNIEXPORT jint JNICALL Java_app_orcadroid_Native_calibrate(JNIEnv *env, jclass, jint mode, jdouble start, jdouble end,
                                                           jdouble step, jboolean resize, jdoubleArray jaccels, jdoubleArray jspeeds)
{
    std::lock_guard<std::mutex> lock(g_mutex);
    if (!g_bundle)
        return throw_java(env, "No printer selected"), 0;
    Calib_Params params;
    params.mode = CalibMode(mode);
    params.start = start;
    params.end = end;
    params.step = step;
    params.nozzle_based_resize = resize;
    for (auto [arr, out] : {std::pair{jaccels, &params.accelerations}, std::pair{jspeeds, &params.speeds}})
        if (arr != nullptr) {
            out->resize(env->GetArrayLength(arr));
            env->GetDoubleArrayRegion(arr, 0, jsize(out->size()), out->data());
        }
    try {
        // The dialogs' ToDouble/ToULong fail on blank or non-numeric text.
        if (!std::isfinite(start) || !std::isfinite(end) || (mode != int(CalibMode::Calib_Temp_Tower) && !std::isfinite(step)))
            throw std::runtime_error("Please input valid values");
        switch (params.mode) {
        case CalibMode::Calib_Temp_Tower:
            // Temp_Calibration_Dlg::on_start
            if (start > 500 || end < 155 || end > start - 5)
                throw std::runtime_error("Please input valid values:\nStart temp: <= 500\nEnd temp: >= 155\nStart temp >= End temp + 5");
            params.start = double(lround(start));
            params.end = double(lround(end));
            calib_temp(params);
            break;
        case CalibMode::Calib_Vol_speed_Tower:
            if (start <= 0 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 0\nstep >= 0\nend > start + step");
            calib_max_vol_speed(params);
            break;
        case CalibMode::Calib_VFA_Tower:
            if (start <= 10 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 10\nstep >= 0\nend > start + step");
            calib_vfa(params);
            break;
        case CalibMode::Calib_Retraction_tower:
            if (start < 0 || step <= 0 || end < start + step)
                throw std::runtime_error("Please input valid values:\nstart > 0\nstep >= 0\nend > start + step");
            calib_retraction(params);
            break;
        case CalibMode::Calib_PA_Line:
        case CalibMode::Calib_PA_Pattern:
        case CalibMode::Calib_PA_Tower:
            // PA_Calibration_Dlg::on_start; "Print numbers" rides on resize.
            if (start < 0 || step < 10 * EPSILON || end < start + step)
                throw std::runtime_error("Please input valid values:\nStart PA: >= 0.0\nEnd PA: > Start PA\nPA step: >= 0.001");
            params.print_numbers = resize || params.mode == CalibMode::Calib_PA_Pattern; // always on for the pattern
            if (!params.accelerations.empty() && !params.speeds.empty() &&
                *std::min_element(params.accelerations.begin(), params.accelerations.end()) <=
                    *std::max_element(params.speeds.begin(), params.speeds.end()))
                throw std::runtime_error("Acceleration values must be greater than speed values.\nPlease verify the inputs.");
            if (params.mode == CalibMode::Calib_PA_Pattern) {
                // Orca's _calib_pa: these first, then the method's own setup.
                auto *print_config = &g_bundle->prints.get_edited_preset().config;
                print_config->set_key_value("overhang_reverse", new ConfigOptionBool(false));
                print_config->set_key_value("precise_z_height", new ConfigOptionBool(false));
                print_config->set_key_value("wipe_inward", new ConfigOptionBool(false));
                calib_pa_pattern(params);
            } else
                calib_pa(params);
            break;
        default: throw std::runtime_error("This calibration is not available yet");
        }
        return jint(g_model.objects.size());
    } catch (const std::exception &e) {
        throw_java(env, e.what());
        return 0;
    }
}

} // extern "C"
