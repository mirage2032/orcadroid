#pragma once

#include "libslic3r/GCode/GCodeProcessor.hpp"

#include <memory>
#include <string>
#include <vector>

// Hands a finished slice to the preview (any thread); it is converted and uploaded on the next render.
// [ticks]: the plate's layer G-codes now, which may differ from those the result was sliced with: its filament changes
// are drawn already (see repaint_filament_changes in preview.cpp).
void preview_set_result(std::shared_ptr<Slic3r::GCodeProcessorResult> result, std::vector<std::string> filament_colors,
                        std::vector<Slic3r::CustomGCode::Item> ticks = {});
