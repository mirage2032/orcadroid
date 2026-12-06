// Device smoke test for the Android libslic3r build.
// Usage: orca_smoke <model.stl|obj|3mf> <out.gcode>
// Mirrors tests/fff_print/test_helpers.cpp: init_print() + gcode().
#include "libslic3r/GCode/GCodeProcessor.hpp"
#include "libslic3r/Model.hpp"
#include "libslic3r/Print.hpp"
#include "libslic3r/PrintConfig.hpp"
#include "libslic3r/Utils.hpp"

#include <boost/filesystem.hpp>

#include <cstdio>
#include <exception>
#include <fstream>
#include <stdexcept>
#include <string>

using namespace Slic3r;

int main(int argc, char **argv)
{
    if (argc != 3) {
        std::fprintf(stderr, "usage: %s <model> <out.gcode>\n", argv[0]);
        return 2;
    }
    try {
        // Orca's apps set these at startup; Android has no /tmp.
        set_data_dir("orca-data");
        boost::filesystem::create_directories("orca-tmp");
        set_temporary_dir(boost::filesystem::absolute("orca-tmp").string());

        DynamicPrintConfig config = DynamicPrintConfig::full_print_config();
        config.set_deserialize_strict({{"layer_change_gcode", "G92 E0"}}); // same as orcajni.cpp until presets
        Model model = Model::read_from_file(argv[1], nullptr, nullptr, LoadStrategy::LoadModel | LoadStrategy::AddDefaultInstances);
        model.center_instances_around_point(Vec2d(100., 100.));
        for (ModelObject *mo : model.objects)
            mo->ensure_on_bed();

        Print print;
        print.apply(model, config);
        if (std::string err = print.validate().string; !err.empty())
            throw std::runtime_error(err);
        print.set_status_silent();
        print.process();
        GCodeProcessorResult result;
        // Orca creates the parent folder of the output, which must not be empty.
        const std::string out = boost::filesystem::absolute(argv[2]).string();
        print.export_gcode(out, &result, nullptr);

        std::ifstream in(out);
        std::string line;
        size_t layers = 0;
        while (std::getline(in, line))
            layers += line.rfind(";LAYER_CHANGE", 0) == 0;
        std::printf("objects=%zu layers=%zu moves=%zu\n", model.objects.size(), layers, result.moves.size());
        return layers > 0 ? 0 : 1;
    } catch (const std::exception &e) {
        std::fprintf(stderr, "error: %s\n", e.what());
        return 1;
    }
}
