# Orca's deps superbuild forwards only CMAKE_TOOLCHAIN_FILE to sub-projects,
# so every Android setting must live inside the toolchain file itself.
set(ANDROID_ABI arm64-v8a)
set(ANDROID_PLATFORM 26)
set(ANDROID_STL c++_static) # one JNI .so holds everything

if (DEFINED ENV{ANDROID_NDK_HOME})
    set(_ndk "$ENV{ANDROID_NDK_HOME}")
else ()
    set(_ndk "$ENV{HOME}/Android/Sdk/ndk/27.2.12479018")
endif ()
include("${_ndk}/build/cmake/android.toolchain.cmake")

# Autotools deps (GMP, MPFR) get only CC/CXX, without the NDK's --target flag:
# point them at the target-prefixed clang wrappers and give configure a --host.
set(CMAKE_C_COMPILER "${ANDROID_TOOLCHAIN_ROOT}/bin/aarch64-linux-android26-clang")
set(CMAKE_CXX_COMPILER "${ANDROID_TOOLCHAIN_ROOT}/bin/aarch64-linux-android26-clang++")
set(TOOLCHAIN_PREFIX aarch64-linux-android)

# The NDK only searches re-rooted paths: let find modules (FindBoost...) see the deps prefix too.
list(APPEND CMAKE_FIND_ROOT_PATH ${CMAKE_PREFIX_PATH})

# OpenCV would otherwise build its Android sample apps.
set(BUILD_ANDROID_EXAMPLES OFF CACHE BOOL "")
set(BUILD_ANDROID_PROJECTS OFF CACHE BOOL "")
