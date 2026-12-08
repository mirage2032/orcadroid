#!/usr/bin/env bash
# Moves native/OrcaSlicer to a new Orca release, or reports what moving would take.
#
#   tools/orca_upgrade.sh v2.6.0          report only: what changed upstream that the app copies by hand, and
#                                         whether native/patches still apply
#   tools/orca_upgrade.sh v2.6.0 --apply  also check out the release, apply the patches and test the extractor
#
# What follows Orca with no work: settings (labels, tooltips, ranges, enums from PrintConfig.cpp at run time; pages,
# groups and icons from Tab.cpp and the show/hide rules from ConfigManipulation.cpp at build time), Preview's colour
# schemes, profiles, calibration models and icons. The rest is Kotlin written after Orca's GUI: listed below with
# the Orca file to read when it changes.
set -euo pipefail
cd "$(dirname "$0")/.."
tag=${1:?usage: tools/orca_upgrade.sh <orca tag> [--apply]}
orca=native/OrcaSlicer
git -C $orca fetch -q --depth 1 origin tag "$tag"
old=$(git -C $orca rev-parse HEAD)
echo "Orca $(git -C $orca describe --tags 2>/dev/null || echo "$old") -> $tag"

# Orca file : the app code written after it.
watch=(
  "src/slic3r/GUI/GLCanvas3D.cpp:main toolbar (_init_main_toolbar) -> MainActivity.kt ToolRail"
  "src/slic3r/GUI/Gizmos/GLGizmosManager.cpp:gizmo list and order -> MainActivity.kt tools"
  "src/slic3r/GUI/Gizmos/:gizmo panels -> *Panel.kt, Scene.kt, native/jni/tools.cpp"
  "src/slic3r/GUI/GCodeViewer.cpp:Show options (options_items) -> Preview.kt PREVIEW_OPTIONS"
  "src/slic3r/GUI/Plater.cpp:calib_* setups, object menu actions, replace_volume_with_stl, close_with_confirm, backup and restore, load_files -> native/jni/calib.cpp, native/jni/orcajni.cpp, native/jni/tools.cpp, Scene.kt, MainActivity.kt"
  "src/slic3r/GUI/Jobs/:ArrangeJob, FillBedJob, OrientJob (init_arrange_params, process) -> native/jni/arrange.cpp"
  "src/slic3r/GUI/IMSlider.cpp:layer slider menu (custom G-code, pause, template, colour change) -> native/jni/orcajni.cpp layerGcode*, PreviewPanel.kt"
  "src/slic3r/GUI/BackgroundSlicingProcess.cpp:per-plate Print, output file name, Bambu checks -> native/jni/orcajni.cpp slice"
  "src/slic3r/GUI/Selection.cpp:scale to fit, center, mirror -> native/jni/orcajni.cpp, Scene.kt"
  "src/slic3r/GUI/calib_dlg.cpp:calibration dialogs -> Calibration.kt"
  "src/slic3r/GUI/MainFrame.cpp:File and Calibration menus -> MainActivity.kt"
  "src/slic3r/GUI/GUI_ObjectList.cpp:object list -> ObjectList.kt"
  "src/slic3r/GUI/PartPlate.cpp:plate grid, plate settings, default prime tower spot -> native/jni/plates.cpp"
  "src/slic3r/GUI/PresetComboBoxes.cpp:preset pickers, filament rows -> Picker.kt, Filaments.kt, MainActivity.kt"
  "src/slic3r/GUI/UnsavedChangesDialog.cpp:unsaved changes dialog -> Dialogs.kt, native/jni/presets.cpp (canTransfer, selectPreset)"
  "src/slic3r/GUI/GUI_Factories.cpp:object context menu -> ObjectPanel.kt, ObjectList.kt"
  "src/slic3r/GUI/BitmapCache.cpp:icon recolouring for dark mode -> SvgIcon.kt"
  "src/slic3r/Utils/Moonraker.cpp:Moonraker upload -> Moonraker.kt"
  "src/slic3r/GUI/ConfigManipulation.cpp:compiled as is; only its wx stand-ins -> native/jni/config_toggles.cpp"
  "resources/shaders/140/:converted by the build; the uniforms they gain -> ModelRenderer.kt (OrcaShader users)"
  "src/slic3r/GUI/GLCanvas3D.cpp:_render_objects, reload_scene (how volumes are loaded and drawn) -> native/jni/prepare.cpp"
  "src/slic3r/GUI/3DScene.cpp:compiled as is (orca_gl); what it asks of wx GUI_App/Plater/PartPlate -> native/jni/shim_gl, gl_shim.cpp"
  "src/slic3r/GUI/GLModel.cpp:compiled as is (orca_gl); wx stand-ins -> native/jni/shim_gl, gl_shim.cpp"
  "src/slic3r/GUI/GLShadersManager.cpp:compiled as is (orca_gl); the shader list it loads from resources/shaders/ES"
  "src/slic3r/GUI/3DBed.cpp:render_model, detect_type, Axes::render (bed model and world axes) -> native/jni/prepare.cpp"
  "src/slic3r/GUI/PartPlate.cpp:calc_bounding_boxes (exclude area boxes) -> native/jni/gl_shim.cpp"
  "src/slic3r/GUI/Gizmos/GLGizmoCut.cpp:render_cut_plane_grabbers (grabber shapes and places) -> ModelRenderer.kt cutGrabbers"
  "src/slic3r/GUI/Gizmos/GLGizmoMove.cpp:grabber places (20 px past the box) and cone sizes -> ModelRenderer.kt grabbers()"
  "src/slic3r/GUI/Gizmos/GLGizmoRotate.cpp:ring radius, grabber at 1.15 R, the dial and its 45/5 degree snapping -> ModelRenderer.kt grabbers(), Dial"
  "src/slic3r/GUI/Gizmos/GLGizmoScale.cpp:the nine grabbers, their outline and how a drag scales -> ModelRenderer.kt grabbers(), ModelView.kt DRAG_SCALE"
  "src/slic3r/GUI/Gizmos/GLGizmoBase.cpp:grabber size (16 px) and colours -> ModelRenderer.kt"
  "resources/profiles/:the bed_texture and bed_model keys the build packs -> app/build.gradle.kts ProfilesZip"
  "src/slic3r/GUI/Tab.cpp:read by tools/extract_tabs.py (toggle_options compiled too) -> run its --test"
)
echo
echo "Changed upstream (read these diffs, then update the app side):"
any=
for w in "${watch[@]}"; do
  path=${w%%:*}
  stat=$(git -C $orca diff --shortstat "$old" FETCH_HEAD -- "$path")
  [ -n "$stat" ] && { any=1; printf '  %-45s %s\n      %s\n' "$path" "${w#*:}" "$stat"; }
done
[ -n "$any" ] || echo "  nothing the app copies by hand"
echo "  (diff one: git -C $orca diff $old FETCH_HEAD -- <path>)"

echo
echo "Patches:"
tmp=$(mktemp -d); trap 'git -C $orca worktree remove -f "$tmp" 2>/dev/null; rm -rf "$tmp"' EXIT
git -C $orca worktree add -q --detach "$tmp" FETCH_HEAD
ok=1
for p in native/patches/*.patch; do
  if git -C "$tmp" apply --check "$PWD/$p" 2>/dev/null; then echo "  applies: $(basename "$p")"
  else echo "  CONFLICT: $(basename "$p") (refresh it against $tag)"; ok=; fi
done
python3 tools/extract_tabs.py --test >/dev/null
python3 tools/extract_tabs.py "$tmp" "$tmp/tabs.json" && echo "  extract_tabs.py reads $tag" || ok=

[ "${2:-}" = --apply ] || { echo; echo "Report only. Run again with --apply to switch."; exit 0; }
[ -n "$ok" ] || { echo "Not switching: fix the problems above first."; exit 1; }
git -C $orca checkout -q -f FETCH_HEAD
for p in native/patches/*.patch; do git -C $orca apply "$PWD/$p"; done
echo
echo "Now on $tag with the patches applied. Next: rebuild the native deps (native/build-deps.sh) and the app,"
echo "run tools/parity.sh on a project, then commit the submodule bump."
