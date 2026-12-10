cmake_minimum_required(VERSION 3.22)
project(orcadroid_native CXX C)

# Build Orca's core only: no wxWidgets GUI, no CAD tab, no tests.
set(SLIC3R_GUI OFF CACHE BOOL "" FORCE)
set(SLIC3R_CAD OFF CACHE BOOL "" FORCE)
set(SLIC3R_STATIC ON CACHE BOOL "" FORCE)
set(SLIC3R_PCH OFF CACHE BOOL "" FORCE)
set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(ORCA_TOOLS OFF CACHE BOOL "" FORCE)
set(SLIC3R_ENC_CHECK OFF CACHE BOOL "" FORCE) # host tool; would be built for arm64
set(ORCA_DEPS_PREFIX "${CMAKE_CURRENT_SOURCE_DIR}/OrcaSlicer/deps/build-android/OrcaSlicer_dep/usr/local"
    CACHE PATH "Deps installed by build-deps.sh")
# Orca builds paths as ${CMAKE_PREFIX_PATH}/lib/..., so it must be one directory (the NDK appends its own).
set(CMAKE_PREFIX_PATH "${ORCA_DEPS_PREFIX}")
# Find modules (OpenSSL, PNG, EXPAT...) search re-rooted paths only: make the deps prefix a root.
list(APPEND CMAKE_FIND_ROOT_PATH "${ORCA_DEPS_PREFIX}")
set(OpenCV_DIR "${ORCA_DEPS_PREFIX}/sdk/native/jni" CACHE PATH "")
# Orca passes absolute <Pkg>_DIR paths (e.g. lib/cmake/occt); the NDK's ONLY mode would re-root them.
set(CMAKE_FIND_ROOT_PATH_MODE_PACKAGE BOTH)
# ...but never pick up host build trees that dep builds registered in ~/.cmake/packages.
set(CMAKE_FIND_USE_PACKAGE_REGISTRY OFF)
# Same rounding as Orca's x86-64 desktop builds: Clang fuses a*b+c into one FMA on arm64 by default, which rounds
# differently and moves seams and loop starts against Orca on a PC (found by slicing one 3MF on both).
add_compile_options(-ffp-contract=off)
add_subdirectory(OrcaSlicer EXCLUDE_FROM_ALL)
# Orca adds src/ via a directory-scoped include_directories() that does not reach this directory.
include_directories(SYSTEM OrcaSlicer/src)

# Implementations libslic3r expects from the desktop GUI.
add_library(orca_glue STATIC jni/nanosvg_impl.cpp)
target_link_libraries(orca_glue PUBLIC libslic3r)

# Orca's process-settings toggle rules, cut out of the wx GUI file at configure time so they follow upstream.
set(_cm "${CMAKE_CURRENT_SOURCE_DIR}/OrcaSlicer/src/slic3r/GUI/ConfigManipulation.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${_cm}")
file(READ "${_cm}" _cm_src)
string(FIND "${_cm_src}" "void ConfigManipulation::toggle_print_fff_options(" _cm_begin)
string(FIND "${_cm_src}" "void ConfigManipulation::update_print_sla_config(" _cm_end)
if(_cm_begin EQUAL -1 OR _cm_end LESS_EQUAL _cm_begin)
    message(FATAL_ERROR "toggle_print_fff_options not found in ConfigManipulation.cpp: update native/CMakeLists.txt")
endif()
math(EXPR _cm_len "${_cm_end} - ${_cm_begin}")
string(SUBSTRING "${_cm_src}" ${_cm_begin} ${_cm_len} _cm_body)
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/generated/toggle.tmp" "${_cm_body}")
configure_file("${CMAKE_CURRENT_BINARY_DIR}/generated/toggle.tmp" "${CMAKE_CURRENT_BINARY_DIR}/generated/toggle_print_fff_options.inc" COPYONLY)

# The filament and printer tabs' toggle rules (TabFilament/TabPrinter::toggle_options), from the same GUI source.
set(_tab "${CMAKE_CURRENT_SOURCE_DIR}/OrcaSlicer/src/slic3r/GUI/Tab.cpp")
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${_tab}")
file(READ "${_tab}" _tab_src)
function(orca_extract begin end out)
    string(FIND "${_tab_src}" "${begin}" _b)
    string(FIND "${_tab_src}" "${end}" _e)
    if(_b EQUAL -1 OR _e LESS_EQUAL _b)
        message(FATAL_ERROR "${begin} not found in Tab.cpp: update native/CMakeLists.txt")
    endif()
    math(EXPR _len "${_e} - ${_b}")
    string(SUBSTRING "${_tab_src}" ${_b} ${_len} _body)
    file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/generated/${out}.tmp" "${_body}")
    configure_file("${CMAKE_CURRENT_BINARY_DIR}/generated/${out}.tmp" "${CMAKE_CURRENT_BINARY_DIR}/generated/${out}" COPYONLY)
endfunction()
orca_extract("void TabFilament::toggle_options()" "void TabFilament::update()" tab_filament_toggles.inc)
orca_extract("void TabPrinter::toggle_options()" "void TabPrinter::on_value_change(" tab_printer_toggles.inc)

# Orca's G-code preview renderer, OpenGL ES backend (Orca builds it only with its GUI).
set(SLIC3R_OPENGL_ES ON)
add_subdirectory(OrcaSlicer/src/libvgcode "${CMAKE_CURRENT_BINARY_DIR}/libvgcode" EXCLUDE_FROM_ALL)
# glad loads GLES through Android's own EGL instead of its generated egl loader.
target_compile_definitions(libvgcode PRIVATE GLAD_GLES2_USE_SYSTEM_EGL=1)

# Orca's GL layer for the Prepare view: shaders, models and GLVolumes (GLShader, GLShadersManager, GLModel, 3DScene),
# compiled as is for OpenGL ES. Copied into the build tree, so their includes of wx GUI headers by bare name find the
# stand-ins in jni/shim_gl/gui rather than the real ones beside them; the app defines what they declare (jni/gl_shim.cpp).
set(_gl_files GLShader.cpp GLShadersManager.cpp GLModel.cpp 3DScene.cpp GUI_Colors.cpp)
set(_gl_sources "")
foreach(_f ${_gl_files})
    configure_file("${CMAKE_CURRENT_SOURCE_DIR}/OrcaSlicer/src/slic3r/GUI/${_f}" "${CMAKE_CURRENT_BINARY_DIR}/orca_gl/${_f}" COPYONLY)
    list(APPEND _gl_sources "${CMAKE_CURRENT_BINARY_DIR}/orca_gl/${_f}")
endforeach()
add_library(orca_gl STATIC ${_gl_sources})
# PUBLIC: the app sees the same stand-in classes (one definition of each across the library).
target_include_directories(orca_gl BEFORE PUBLIC jni/shim_gl/gui jni/shim_gl)
target_include_directories(orca_gl PUBLIC OrcaSlicer/src/slic3r/GUI OrcaSlicer/src/libvgcode/glad/include OrcaSlicer/deps_src)
target_compile_definitions(orca_gl PUBLIC SLIC3R_OPENGL_ES=1)
target_compile_options(orca_gl PRIVATE -fsigned-char)
target_link_libraries(orca_gl PUBLIC libslic3r libvgcode)

# The app's JNI library (System.loadLibrary("orcadroid")).
add_library(orcadroid SHARED jni/orcajni.cpp jni/plates.cpp jni/arrange.cpp jni/presets.cpp jni/tools.cpp jni/calib.cpp jni/config_toggles.cpp jni/preview.cpp jni/prepare.cpp jni/gl_shim.cpp jni/realistic.cpp
    OrcaSlicer/src/slic3r/GUI/LibVGCode/LibVGCodeWrapper.cpp
    OrcaSlicer/src/slic3r/Utils/ASCIIFolding.cpp) # fold_utf8_to_ascii for G-code names, as Plater
target_include_directories(orcadroid PRIVATE "${CMAKE_CURRENT_BINARY_DIR}/generated"
    # LibVGCodeWrapper includes <../../src/libvgcode/...>, relative to a directory two levels below OrcaSlicer/.
    OrcaSlicer/src/libvgcode)
target_compile_definitions(orcadroid PRIVATE ENABLE_OPENGL_ES)
# Orca builds everything with signed char (OrcaSlicer/CMakeLists.txt); its headers rely on it (BuildVolume_Type : char = -1).
target_compile_options(orcadroid PRIVATE -fsigned-char)
target_link_libraries(orcadroid PRIVATE orca_gl libvgcode EGL GLESv3)
target_link_libraries(orcadroid PRIVATE orca_glue log)
# 16 KB page-size devices (and Play) require it; NDK r27 still defaults to 4 KB.
target_link_options(orcadroid PRIVATE "-Wl,-z,max-page-size=16384")
