#!/usr/bin/env python3
"""Compare two G-code files sliced from the same 3MF (Orca on a PC vs OrcaDroid). Called by tools/parity.sh.
Usage: gcode_parity.py desktop.gcode app.gcode

Passes when the settings, the layer count and the filament (within 0.1 %) match. Path start points are not graded:
Android's libm and libc++ round the last digit and break sort ties differently from glibc, which moves a few of them.
The layer features whose moves differ are listed to show where a difference comes from.
"""
import re
import sys
from collections import Counter

# Names and ids differ when the app shows a project preset's system parent ("name(file.3mf)"); the values are what
# slice. The rest is desktop-only bookkeeping.
IGNORE = {"printer_settings_id", "print_settings_id", "filament_settings_id", "inherits_group", "filament_ids",
          "different_settings_to_system", "print_host", "compatible_printers_condition", "thumbnails",
          "compatible_machine_expression_group", "compatible_process_expression_group",
          "filament_multi_colour", "filament_plugin_config_overrides"}
TOTALS = r"total layers count|filament used \[mm\]|filament used \[g\]|estimated printing time \(normal mode\)"


def read(path):
    totals, config, groups = {}, {}, {}
    layer, feature, in_config = 0, "", False
    for line in open(path, errors="replace"):
        if line.startswith("; CONFIG_BLOCK_START"):
            in_config = True
        elif line.startswith("; CONFIG_BLOCK_END"):
            in_config = False
        elif in_config and " = " in line:
            k, v = line[2:].rstrip("\n").split(" = ", 1)
            config[k] = v
        elif line.startswith(";LAYER_CHANGE"):
            layer += 1
        elif line.startswith((";TYPE:", "; FEATURE:")):  # the prime tower is marked "; FEATURE: Prime tower"
            feature = line.split(":", 1)[1].strip()
        elif (m := re.match(rf"; ({TOTALS})\s*[:=]\s*(.*)", line)):
            totals.setdefault(m.group(1), m.group(2).strip())
        elif line.startswith(("G1", "G2", "G3")) and " E" in line:
            groups.setdefault((layer, feature), []).append(line.split(";")[0].strip())
    return totals, config, groups


def main(a_path, b_path):
    ta, ca, ga = read(a_path)
    tb, cb, gb = read(b_path)
    print("Totals (desktop | app):")
    for k in sorted(set(ta) | set(tb)):
        print(f"  {k}: {ta.get(k)} | {tb.get(k)}" + ("" if ta.get(k) == tb.get(k) else "   <-- differs"))
    diff = [k for k in sorted(set(ca) | set(cb)) if k not in IGNORE and ca.get(k) != cb.get(k)]
    print(f"Settings that differ: {len(diff)}")
    for k in diff:
        print(f"  {k}: {ca.get(k)} | {cb.get(k)}")
    keys = set(ga) | set(gb)
    differing = Counter(k[1] for k in keys if sorted(ga.get(k, [])) != sorted(gb.get(k, [])))
    print(f"Layer features with different moves: {sum(differing.values())} of {len(keys)} (rounding, path starts)")
    for feature, n in differing.most_common():
        print(f"  {feature}: {n}")

    fail = []
    if diff:
        fail.append("settings")
    if ta.get("total layers count") != tb.get("total layers count"):
        fail.append("layer count")
    da, db = (sum(float(x) for x in t.get("filament used [mm]", "0").split(",")) for t in (ta, tb))
    if da == 0 or abs(db - da) / da > 0.001:
        fail.append("filament")
    print("FAIL: " + ", ".join(fail) if fail else "PASS")
    return 1 if fail else 0


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:3]))
