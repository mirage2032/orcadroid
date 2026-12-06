# OrcaDroid — Android port of OrcaSlicer (MVP plan)

## Context
Goal: an Android-only app (arm64 phones and tablets, no iOS) that can load STL/3MF, show the model in 3D, move/rotate/scale it with touch, slice it with Orca's real engine, and send the G-code to a network printer (Klipper/Moonraker, OctoPrint, PrusaLink). `/home/alx/Projects/orcadroid` is empty, so this is a new project.

Main finding: OrcaSlicer's GUI is wxWidgets plus desktop OpenGL, and wxWidgets has no Android port, so **the GUI cannot be ported**. The slicing core (`src/libslic3r`) does not depend on the GUI. It reads models and 3MF files, handles profiles (PresetBundle), slices, writes G-code and arranges objects. So the plan is: **build libslic3r unchanged with the NDK, and write a thin native Android UI on top of it.** That reuses about 90% of Orca's value with the least new code.

Options I rejected: porting the wx GUI (no Android backend), running desktop Orca through Termux-X11 (not a real port and unusable on touch), and slicing on a server (not on-device).

## Architecture
```
app/ (Kotlin, Jetpack Compose)
 ├─ UI: Compose screens (Prepare / Preview / Send) + profile pickers
 ├─ Viewport: GLSurfaceView + small GLES 3 renderer (mesh, bed, toolpath lines)
 ├─ Touch: GestureDetector / ScaleGestureDetector → camera & object transforms
 ├─ Printers: OkHttp uploads (Moonraker, OctoPrint, PrusaLink)
 └─ JNI bridge (one file, ~10 functions)
native/
 ├─ OrcaSlicer/ (git submodule, pinned tag, unchanged as far as possible)
 ├─ deps build (Orca's deps/ superbuild + Android toolchain file)
 └─ orcajni.cpp → links libslic3r.a
```

## Phases

### Phase 0: Native core builds for arm64 (riskiest step, do it first)
- Add OrcaSlicer as a submodule pinned to a release tag.
- Cross-compile Orca's `deps/` CMake superbuild with `-DCMAKE_TOOLCHAIN_FILE=$NDK/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=26`. Needed: Boost, TBB, Eigen, cereal, expat, zlib, libpng, nlopt, Clipper2, CGAL with GMP/MPFR, OpenSSL/curl only if libslic3r needs them.
- **Leave out** OCCT (STEP import), OpenVDB (SLA/hollowing), wxWidgets, GLEW/GLFW and the Bambu network plugin. Patch, in our own CMake overlay, any libslic3r source that needs them, and keep a short `patches/` list for upstream rebases.
- Done when `libslic3r.a` links into a test `.so` and a native test loads an STL and writes G-code on an emulator or device.

### Phase 1: JNI bridge (reuse, write nothing new in the core)
`orcajni.cpp` exposes only:
- `loadModel(path)` → `Slic3r::Model::read_from_file` (STL/OBJ/3MF; Orca 3MF via `Format/bbs_3mf.cpp`, which also gives the project config)
- `getMesh(objIdx)` → float/int arrays from `TriangleMesh::its`, for the GPU
- `setTransform(objIdx, mat4)` → `ModelInstance::set_transformation`
- `dropToBed` / `arrange` → libslic3r `arrange` and the instance helpers
- `loadPresets(resourcesDir)`, `listPrinters/Filaments/Process` → `PresetBundle::load_presets` on Orca's `resources/profiles` (packed in the APK assets and copied to app storage on first run)
- `slice(printer, filament, process, outGcode, progressCb)` → `Print::apply` → `Print::process` → `Print::export_gcode`, run on a background thread with cancellation
- `getToolpaths()` → `GCodeProcessorResult` moves, flattened to per-layer line arrays for the preview

### Phase 2: Viewer + touch controls
A small custom GLES 3 renderer: Phong-shaded mesh, a bed grid sized from the printer preset's `printable_area`, a highlight for the selected object, and color-by-feature toolpath lines with a layer slider. No Filament or SceneView dependency, because the scene is trivial.

Mouse/keyboard controls mapped to touch:
| Desktop | Touch |
|---|---|
| Left-drag orbit | 1-finger drag on empty space |
| Right/middle-drag pan | 2-finger drag |
| Wheel zoom | Pinch |
| Click select | Tap (ray pick against the object's bounding box, then its triangles) |
| Move gizmo / drag | 1-finger drag on the **selected** object slides it on the bed plane |
| Rotate gizmo | 2-finger twist on the selected object = Z rotation; X/Y rotation through bottom-sheet buttons (±90°, ±15°) |
| Scale gizmo | Pinch while an object is selected = uniform scale (toggle "camera/object" mode) |
| Right-click menu | Long-press → context sheet (delete, duplicate, drop to bed, center, arrange) |
| Keyboard shortcuts / numeric entry | Bottom sheet with X/Y/Z, rotation, and scale % fields for exact values |
| Double-click | Double-tap = fit view |

### Phase 3: Profiles + slice UI
Three dropdowns (printer, filament, process) read from PresetBundle. The MVP shows only a short list of common overrides (layer height, infill %, supports on/off, brim) applied as config deltas. The full settings tree is left out. A Slice button shows progress and cancel, then the Preview tab shows the toolpaths and the estimated time and filament from `PrintStatistics`.

### Phase 4: Send to printer (Kotlin + OkHttp, ~50 lines per backend)
**Klipper/Moonraker is the main target: build and test it first. OctoPrint and PrusaLink come after it.**
- Moonraker: `POST /server/files/upload` (multipart, `print=true`). Send the optional `X-Api-Key` only if it is set. Check reachability with `GET /printer/info`. After the upload, show the state from `GET /printer/objects/query?print_stats`.
- OctoPrint: `POST /api/files/local` with an `X-Api-Key` header, `print=true`
- PrusaLink: `PUT /api/v1/files/usb/<name>` with `X-Api-Key` and the `Print-After-Upload: 1` header
- Printer entries (name, type, URL, key) stored in DataStore. Keys go in EncryptedSharedPreferences, never in logs. NSD/mDNS discovery is optional and comes later.
- I'm reimplementing these instead of porting Orca's `src/slic3r/Utils/{OctoPrint,Moonraker,PrusaLink}.cpp`, because those depend on wx and its HTTP wrapper. In Kotlin they are shorter than the porting work.

### Phase 5: Files and sharing
- Open files through the Storage Access Framework, plus an intent filter for `.stl/.3mf/.obj` so "Open with OrcaDroid" works from a browser or file manager. Copy the content URI to the cache, then pass the path to JNI.
- Export G-code through SAF too.

## Left out of the MVP on purpose
Multi-plate, multi-material/AMS painting, supports/seam painting, cut/boolean, STEP, the full settings editor, the Bambu cloud/LAN plugin, calibration tools, and iOS.

## Known risks
- **License:** OrcaSlicer is AGPL-3.0, so the app must be AGPL and its source published.
- **Native build effort** (Phase 0) is most of the risk: CGAL/GMP cross-compiling and libslic3r's scattered `#include`s of GUI or OpenVDB code. Time-box it and fix with small patches.
- **Memory and thermals:** slicing a large model on a phone can take minutes or trigger the low-memory killer. Run it in a foreground service with a progress notification.
- **Upstream drift:** pin one Orca tag and rebase deliberately.

## Verification
1. Phase 0: a native gtest runs on an arm64 emulator or device via `adb shell`: load `resources/` calibration STLs (for example Orca's `resources/calib/*`), slice with a stock profile, and check that the G-code is non-empty and contains `;LAYER_CHANGE` with the expected layer count.
2. JNI: one instrumented test does load → slice → G-code exists.
3. Manually on a device: open a 3MF from the file manager, then orbit, pinch and twist; the numeric fields should match the gestures, slice, check the preview layers, and send to a Moonraker instance. A local `moonraker` mock can be a small Python HTTP server that logs the upload.
4. Compare the G-code byte for byte with desktop Orca CLI (`orca-slicer --slice`) for the same model and profiles. Only the header and timestamps should differ.
