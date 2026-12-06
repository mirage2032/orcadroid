// Stand-in for Orca's wx 3D scene header: LibVGCodeWrapper.cpp needs only this helper from it.
#pragma once

#include "libslic3r/Color.hpp"

// Same as slic3r/GUI/3DScene.cpp (defined in jni/preview.cpp).
extern Slic3r::ColorRGBA adjust_color_for_rendering(const Slic3r::ColorRGBA &colors);
