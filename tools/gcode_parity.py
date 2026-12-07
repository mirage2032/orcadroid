#!/usr/bin/env python3
"""Compare two G-code files from the same 3MF (e.g. Orca on a PC vs OrcaDroid): totals, settings, and which
layer features differ. Usage: gcode_parity.py desktop.gcode app.gcode

Get the desktop one with: orca-slicer --datadir <scratch dir> --slice 0 --outputdir <dir> project.3mf
"""
import re
import sys
from collections import Counter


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
        elif line.startswith(";TYPE:"):
            feature = line[6:].strip()
        elif (m := re.match(r"; (total layer number|filament used \[mm\]|filament used \[g\]|"
                            r"estimated printing time \(normal mode\))\s*[:=]\s*(.*)", line)):
            totals[m.group(1)] = m.group(2).strip()
        elif line.startswith(("G1", "G2", "G3")) and " E" in line:
            groups.setdefault((layer, feature), []).append(line.split(";")[0].strip())
    return totals, config, groups


def main(a_path, b_path):
    ta, ca, ga = read(a_path)
    tb, cb, gb = read(b_path)
    print("Totals:")
    for k in sorted(set(ta) | set(tb)):
        mark = "" if ta.get(k) == tb.get(k) else "   <-- differs"
        print(f"  {k}: {ta.get(k)} | {tb.get(k)}{mark}")
    # Names and ids differ when the app shows a project preset's system parent; the values are what slice.
    ignore = {"printer_settings_id", "print_settings_id", "filament_settings_id", "inherits_group", "filament_ids",
              "different_settings_to_system", "print_host", "compatible_printers_condition",
              "compatible_machine_expression_group", "compatible_process_expression_group",
              "filament_multi_colour", "filament_plugin_config_overrides"}
    diff = [k for k in sorted(set(ca) | set(cb)) if k not in ignore and ca.get(k) != cb.get(k)]
    print(f"Settings that differ: {len(diff)}")
    for k in diff:
        print(f"  {k}: {ca.get(k)} | {cb.get(k)}")
    keys = set(ga) | set(gb)
    differing = Counter(k[1] for k in keys if sorted(ga.get(k, [])) != sorted(gb.get(k, [])))
    print(f"Layer features with different moves: {sum(differing.values())} of {len(keys)}")
    for feature, n in differing.most_common():
        print(f"  {feature}: {n}")
    return 0 if not diff and ta == tb and not differing else 1


if __name__ == "__main__":
    sys.exit(main(*sys.argv[1:3]))
