#pragma once

#include "libslic3r/GCode/GCodeProcessor.hpp"

#include <memory>
#include <string>
#include <vector>

// Hands a finished slice to the preview (any thread); it is converted and uploaded on the next render.
void preview_set_result(std::shared_ptr<Slic3r::GCodeProcessorResult> result, std::vector<std::string> filament_colors);
