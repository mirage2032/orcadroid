// Stand-in for Orca's ImGui wrapper: 3DScene uses only its colour conversions (same as ImGuiWrapper.cpp).
#pragma once

#include "imgui/imgui.h"
#include "libslic3r/Color.hpp"

namespace Slic3r::GUI {
class ImGuiWrapper
{
public:
    static ImVec4 to_ImVec4(const ColorRGBA& c) { return { c.r(), c.g(), c.b(), c.a() }; }
    static ColorRGBA from_ImVec4(const ImVec4& c) { return { c.x, c.y, c.z, c.w }; }
};
} // namespace Slic3r::GUI
