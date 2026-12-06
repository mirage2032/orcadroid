#!/usr/bin/env bash
# Cross-compiles OrcaSlicer's native deps for Android arm64 into
# native/OrcaSlicer/deps/build-android/OrcaSlicer_dep/usr/local.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
export ANDROID_NDK_HOME="${ANDROID_NDK_HOME:-$HOME/Android/Sdk/ndk/27.2.12479018}"
TOOLCHAIN="$ROOT/native/android-arm64.toolchain.cmake"
# Inside the submodule: Orca's recipes run `git apply --directory <path relative to the repo>`.
BUILD="$ROOT/native/OrcaSlicer/deps/build-android"
PREFIX="$BUILD/OrcaSlicer_dep/usr/local"
DL="$ROOT/build/dl-cache"

# libslic3r only needs the libslic3r subset; GUI-only deps (wx, GLFW, python, FFMPEG, CURL...) are skipped.
git -C "$ROOT" submodule update --init native/OrcaSlicer
for p in "$ROOT"/native/patches/*.patch; do
  # Skip patches that are already applied (reverse-apply check succeeds).
  git -C "$ROOT/native/OrcaSlicer" apply -R --check "$p" 2>/dev/null || git -C "$ROOT/native/OrcaSlicer" apply "$p"
done

TARGETS=(dep_EXPAT dep_PNG dep_JPEG dep_Boost dep_TBB dep_Cereal dep_Eigen dep_GMP dep_MPFR dep_CGAL
         dep_NLopt dep_libnoise dep_Qhull dep_Draco dep_Assimp dep_OpenCV dep_OCCT dep_OpenVDB)

cmake -S "$ROOT/native/OrcaSlicer/deps" -B "$BUILD" -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$TOOLCHAIN" -DCMAKE_BUILD_TYPE=Release \
  -DSLIC3R_CAD=OFF -DDEP_DOWNLOAD_DIR="$DL"
ninja -C "$BUILD" -k 0 "${TARGETS[@]}"

# OpenSSL (libcrypto only): Orca's recipe prepends a cross prefix to an absolute CC,
# which breaks on the NDK, so use OpenSSL's own android-arm64 target instead.
if [ ! -f "$PREFIX/lib/libcrypto.a" ]; then
  SSL_SRC="$BUILD/openssl-src"
  mkdir -p "$SSL_SRC" "$DL/OpenSSL"
  TARBALL="$DL/OpenSSL/OpenSSL_1_1_1w.tar.gz"
  [ -f "$TARBALL" ] || curl -fL -o "$TARBALL" https://github.com/openssl/openssl/archive/OpenSSL_1_1_1w.tar.gz
  echo "2130e8c2fb3b79d1086186f78e59e8bc8d1a6aedf17ab3907f4cb9ae20918c41  $TARBALL" | sha256sum -c -
  tar -xzf "$TARBALL" -C "$SSL_SRC" --strip-components=1
  (
    cd "$SSL_SRC"
    export ANDROID_NDK_ROOT="$ANDROID_NDK_HOME"
    export PATH="$ANDROID_NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH"
    ./Configure android-arm64 -D__ANDROID_API__=26 no-shared no-asm no-ssl3-method no-dynamic-engine \
      --prefix="$PREFIX" --openssldir=/system/etc/security --libdir=lib
    make -j"$(nproc)" build_libs
    make install_dev
  )
fi
echo "Deps installed to $PREFIX"
