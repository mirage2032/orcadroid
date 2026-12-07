# OrcaDroid

OrcaSlicer on Android. The slicing engine is Orca's own libslic3r, built unchanged with the NDK; the app around it
is Kotlin and Jetpack Compose. It loads STL/OBJ/3MF and Orca projects, edits and arranges them on plates, slices on
the phone, shows Orca's G-code preview and sends the result to a Klipper (Moonraker) printer. AGPL-3.0, like Orca.

## Build

```
git submodule update --init native/OrcaSlicer
for p in native/patches/*.patch; do git -C native/OrcaSlicer apply "$PWD/$p"; done
native/build-deps.sh          # Orca's native deps for arm64, once (hours)
make debug                    # APK in dist/
make install DEVICE=<serial>  # or: make run
```

Needs the Android SDK, NDK 27 and CMake (versions in `.github/workflows/apk.yml`, which builds every push to master
and publishes a release; bump `versionName` and `versionCode` first, `tools/check_version.sh` enforces it).

## Layout

- `native/jni/`: the JNI bridge (`Native.kt` is its Kotlin side). `orcajni.cpp`: model, undo, plates, files,
  slicing, object edits. `presets.cpp`: presets and the settings editor. `tools.cpp`: the editing tools (Orca's
  gizmos). `calib.cpp`: calibration. `preview.cpp`: Orca's libvgcode preview on GLES. `config_toggles.cpp`: Orca's
  show/hide rules for settings.
- `native/patches/`: the only changes to Orca's source (desktop-only packages left out of the build).
- `app/src/main/java/app/orcadroid/`: the UI. `MainActivity.kt` holds the screens; one file per panel or tool.

## Following Orca

Most of the app follows Orca with no work on an upgrade: setting labels, tooltips, ranges and enums are read from
`PrintConfig.cpp` at run time; settings pages and groups (`tools/extract_tabs.py`) and the show/hide rules
(`native/CMakeLists.txt`) are taken from Orca's GUI source at build time; profiles, calibration models, icons and
the preview's colour schemes come from Orca's `resources/`.

The rest is written after Orca's GUI code, which cannot run on Android (wxWidgets). To move to a new Orca release:

```
tools/orca_upgrade.sh v2.x.y          # what changed upstream in the GUI files the app copies; do the patches apply
tools/orca_upgrade.sh v2.x.y --apply  # switch, then rebuild the deps and the app
make parity DEVICE=<serial>           # slice tools/parity_tower.3mf in desktop Orca and in the app, compare
```

Run `make parity` before each version bump too. It needs `orca-slicer` on PATH and a device or emulator.
Differences in path start points are expected (Android's libm rounds differently); settings, layer count and
filament must match.
