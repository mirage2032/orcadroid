// Orca's GL layer includes the desktop loader; on Android it runs on GLES 3.0 through libvgcode's glad (loaded by it).
#pragma once
#include <glad/gles2.h>

// Desktop-only shader stages GLShader names (never used on ES: no shader of these kinds is loaded).
#ifndef GL_GEOMETRY_SHADER
#define GL_GEOMETRY_SHADER 0x8DD9
#define GL_TESS_EVALUATION_SHADER 0x8E87
#define GL_TESS_CONTROL_SHADER 0x8E88
#define GL_COMPUTE_SHADER 0x91B9
#endif
