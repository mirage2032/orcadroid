#!/usr/bin/env bash
# Slices one Orca project (.3mf with its settings) with desktop OrcaSlicer and with OrcaDroid on a device or emulator,
# and compares the G-code. Both sides are deterministic, but the outputs are not byte-equal: Android's libm and libc++
# round the last digit and break sort ties differently from glibc/libstdc++, which moves a few path start points.
# So it checks what matters for a print (settings, layer count, filament; tools/gcode_parity.py) and lists which
# layer features moved, to see where any difference comes from.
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
$adb shell "run-as app.orcadroid sh -c 'cp /data/local/tmp/$name cache/$name && rm -f cache/plate_1.gcode'"
$adb shell am force-stop app.orcadroid
$adb shell am start -n app.orcadroid/.MainActivity --es model "/data/user/0/app.orcadroid/cache/$name" --ez slice true >/dev/null
# Done when the G-code exists and the slicing service has stopped.
i=0
until $adb shell "run-as app.orcadroid ls cache/plate_1.gcode" >/dev/null 2>&1 &&
      ! $adb shell dumpsys activity services app.orcadroid | grep -q SliceService; do
  i=$((i + 1)); [ $i -lt 200 ] || { echo "app slice timed out"; exit 1; }; sleep 3
done
app=$work/app.gcode
$adb shell "run-as app.orcadroid cat cache/plate_1.gcode" >"$app"

python3 tools/gcode_parity.py "$desk" "$app"
