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
add_subdirectory(OrcaSlicer EXCLUDE_FROM_ALL)
# Orca adds src/ via a directory-scoped include_directories() that does not reach this directory.
include_directories(SYSTEM OrcaSlicer/src)

# Implementations libslic3r expects from the desktop GUI.
add_library(orca_glue STATIC jni/nanosvg_impl.cpp)
target_link_libraries(orca_glue PUBLIC libslic3r)

# The app's JNI library (System.loadLibrary("orcadroid")).
add_library(orcadroid SHARED jni/orcajni.cpp)
target_link_libraries(orcadroid PRIVATE orca_glue log)
# 16 KB page-size devices (and Play) require it; NDK r27 still defaults to 4 KB.
target_link_options(orcadroid PRIVATE "-Wl,-z,max-page-size=16384")

# Device smoke test: load a model, slice with default config, write G-code.
add_executable(orca_smoke smoke/smoke.cpp)
target_link_libraries(orca_smoke PRIVATE orca_glue)
