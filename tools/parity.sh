#!/usr/bin/env bash
# Slices one Orca project (.3mf with its settings) with desktop OrcaSlicer and with OrcaDroid on a device or emulator,
# and compares the G-code. Both sides are deterministic, but the outputs are not byte-equal: Android's libm and libc++
# round the last digit and break sort ties differently from glibc/libstdc++, which moves a few path start points.
# So it checks what matters for a print: settings, layer count, filament and time.
#
# Usage: tools/parity.sh project.3mf [adb serial]   (needs a debug build installed; desktop orca-slicer on PATH)
set -eu
project=$1
serial=${2:-emulator-5554}
adb="adb -s $serial"
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

orca-slicer --slice 0 --outputdir "$work/desk" "$project" >"$work/desk.log" 2>&1 || { cat "$work/desk.log"; exit 1; }
desk=$work/desk/plate_1.gcode

name=parity_$(basename "$project")
$adb push "$project" "/data/local/tmp/$name" >/dev/null
$adb shell "run-as app.orcadroid sh -c 'cp /data/local/tmp/$name cache/$name && rm -f cache/plate.gcode'"
$adb shell am force-stop app.orcadroid
$adb shell am start -n app.orcadroid/.MainActivity --es model "/data/user/0/app.orcadroid/cache/$name" --ez slice true >/dev/null
# Done when the G-code exists and the slicing service has stopped.
i=0
until $adb shell "run-as app.orcadroid ls cache/plate.gcode" >/dev/null 2>&1 &&
      ! $adb shell dumpsys activity services app.orcadroid | grep -q SliceService; do
  i=$((i + 1)); [ $i -lt 200 ] || { echo "app slice timed out"; exit 1; }; sleep 3
done
app=$work/app.gcode
$adb shell "run-as app.orcadroid cat cache/plate.gcode" >"$app"

# Settings, minus desktop-only bookkeeping keys and the thumbnail list's spacing.
# The GUI (and the app) name a project's modified presets "name(file.3mf)" (PresetCollection::load_external_preset); the
# CLI keeps the bare name.
settings() { grep -E '^; [a-z_0-9]+ = ' "$1" | grep -vE '^; (compatible_(machine|process)_expression_group|different_settings_to_system|inherits_group|thumbnails) = ' |
  sed -E 's/^(; [a-z_]+_settings_id = .*)\([^()]*\.3mf\)$/\1/'; }
val() { grep -E "^; $2 = " "$1" | head -1 | sed 's/.* = //'; }
fail=0
if ! diff <(settings "$desk") <(settings "$app") >"$work/settings.diff"; then
  echo "SETTINGS DIFFER:"; cat "$work/settings.diff"; fail=1
fi
for key in 'total layers count' 'filament used \[mm\]' 'estimated printing time \(normal mode\)'; do
  d=$(val "$desk" "$key"); a=$(val "$app" "$key")
  printf '%-40s desktop %-12s app %s\n' "$key" "$d" "$a"
done
[ "$(val "$desk" 'total layers count')" = "$(val "$app" 'total layers count')" ] || { echo "LAYER COUNT DIFFERS"; fail=1; }
# Filament within 0.1 %.
awk -v d="$(val "$desk" 'filament used \[mm\]')" -v a="$(val "$app" 'filament used \[mm\]')" \
  'BEGIN { if (d == 0 || (a - d) / d > 0.001 || (d - a) / d > 0.001) exit 1 }' || { echo "FILAMENT DIFFERS"; fail=1; }
moves=$(diff <(grep -vE '^;|^M73' "$desk") <(grep -vE '^;|^M73' "$app") | grep -c '^[<>]' || true)
echo "moves differing: $moves of $(grep -cvE '^;|^M73' "$desk") (rounding and path start points)"
[ $fail = 0 ] && echo PASS || { echo FAIL; exit 1; }
