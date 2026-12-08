// Stand-in for Orca's camera: the GL layer reads only its matrices, which the app's camera (Kotlin) sets each frame.
#pragma once

#include "libslic3r/Point.hpp"

namespace Slic3r::GUI {
class Camera
{
public:
    Transform3d view{ Transform3d::Identity() };
    Transform3d projection{ Transform3d::Identity() };
    const Transform3d& get_view_matrix() const { return view; }
    const Transform3d& get_projection_matrix() const { return projection; }
};
} // namespace Slic3r::GUI
