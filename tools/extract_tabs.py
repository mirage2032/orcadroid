#!/usr/bin/env python3
"""Extracts Orca's settings layout (pages > groups > lines of option keys) from Tab.cpp into JSON.

Usage: extract_tabs.py <OrcaSlicer dir> <out.json>   (the app build runs it; see app/build.gradle.kts)
The app shows exactly these pages, groups and lines, so the editor follows upstream when Orca is upgraded.
Also takes the settings an object or part may override (Orca's "Add settings" menu, GUI_Factories.cpp) as
"object_settings": {"object"|"part": {category: [[key, label], ...]}}, and the Preview's colour schemes in Orca's
order with its names (GCodeViewer.cpp) as "view_types": [[libvgcode::EViewType ordinal, name], ...], and the
"Add Handy models" menu (MenuFactory::handy_models) as "handy_models": [[label, [file, ...], arrange], ...].
Self-check: run with --test.
"""
import json, re, sys

FUNCS = {  # tab -> build functions, in the order Orca adds their pages
    "print": ["TabPrint::build"],
    "filament": ["TabFilament::build"],
    "printer": ["TabPrinter::build_fff", "TabPrinter::build_kinematics_page", "TabPrinter::build_unregular_pages"],
}

def body(src, name):
    m = re.search(r'^\S[^\n]*\b' + re.escape(name) + r'\s*\([^)]*\)\s*\{', src, re.M)
    if not m:
        raise SystemExit(f"{name} not found in Tab.cpp")
    depth, i = 1, m.end()
    while depth:
        c = src[i]
        if c == '"':  # skip string literals (may contain braces)
            i += 1
            while src[i] != '"':
                i += 2 if src[i] == '\\' else 1
        elif c == '{': depth += 1
        elif c == '}': depth -= 1
        i += 1
    return src[m.end():i - 1]

def strip_comments(code):
    code = re.sub(r'/\*.*?\*/', '', code, flags=re.S)
    out = []
    for line in code.split('\n'):
        # drop // comments outside string literals
        q, cut = False, len(line)
        for j, c in enumerate(line):
            if c == '"' and (j == 0 or line[j - 1] != '\\'): q = not q
            elif not q and line.startswith('//', j): cut = j; break
        out.append(line[:cut])
    return '\n'.join(out)

# Option lists Tab.cpp loops over that live in other files: function name -> keys (filled from PublishSettings.cpp).
EXTERNAL_LISTS = {}

def read_external_lists(src):
    for name, items in re.findall(r'(publishable_printer_\w+_options)\(\)\s*\{.*?=\s*\{(.*?)\};', src, re.S):
        EXTERNAL_LISTS[name] = re.findall(r'\{\s*"([^"]+)"', items)

def expand_loops(code):
    """for (const std::string &v : list) { ... "x" + v ... } with list a literal vector -> unrolled body."""
    lists = {n: re.findall(r'"([^"]*)"', items)
             for n, items in re.findall(r'std::vector<std::string>\s+(\w+)\s*\{([^}]*)\}', code)}
    def unroll(m):
        var, name, inner = m.group(1), m.group(2), m.group(3)
        if name not in lists: return inner
        return '\n'.join(re.sub(r'\b' + var + r'\b', f'"{item}"', inner) for item in lists[name])
    def unroll_external(m):  # for (const X& opt : list_fn()) ...append_single_option_line(opt.key, ...);
        var, fn, stmt = m.group(1), m.group(2), m.group(3)
        return '\n'.join(re.sub(r'\b' + var + r'\.key\b', f'"{k}"', stmt) for k in EXTERNAL_LISTS.get(fn, []))
    code = re.sub(r'for\s*\(\s*const\s+\w+\s*&\s*(\w+)\s*:\s*(\w+)\(\)\s*\)\s*([^;{]*;)', unroll_external, code)
    code = re.sub(r'for\s*\(\s*const\s+std::string\s*&\s*(\w+)\s*:\s*(\w+)\s*\)\s*\{([^{}]*)\}', unroll, code)
    return re.sub(r'"([^"]*)"\s*\+\s*"([^"]*)"', r'"\1\2"', code)

TOKEN = re.compile(r'''
    add_options_page\(\s*L\("(?P<page>[^"]+)"\)\s*(?:,\s*"(?P<pageicon>[^"]*)")?
  | new_optgroup\(\s*L\("(?P<group>[^"]+)"\)\s*(?:,\s*L?"(?P<groupicon>[^"]*)")?
  | append_single_option_line\(\s*"(?P<single>[^"]+)"
  | append_option_line\(\s*\w+\s*,\s*"(?P<aol>[^"]+)"
  | create_line_with_widget\(\s*[\w.()]+\s*,\s*"(?P<widget>[^"]+)"
  | (?P<optvar>\w+)\s*=\s*\w+->get_option\(\s*"(?P<optkey>[^"]+)"
  | append_single_option_line\(\s*(?P<usevar>\w+)\s*[,)]
  | (?:Line\s+)?(?P<linevar>\w+)\s*(?:=\s*)?(?:Line\s*)?\{\s*L\("(?P<linelabel>[^"]*)"
  | (?P<appvar>\w+)\.append_option\(\s*\w+->get_option\(\s*"(?P<appkey>[^"]+)"
  | append_line\(\s*(?P<endvar>\w+)\s*\)
''', re.X)

def parse(code):
    pages, page, group, optvars, lines = [], None, None, {}, {}
    def add(keys, label=""):
        if group is not None and keys: group["lines"].append({"label": label, "keys": keys})
    for m in TOKEN.finditer(expand_loops(strip_comments(code))):
        g = m.groupdict()
        if g["page"]:
            page = {"title": g["page"], "icon": g["pageicon"] or "", "groups": []}; pages.append(page); group = None
        elif g["group"] and page is not None:
            # Orca's icon before the group title (Tab.cpp new_optgroup's second argument).
            group = {"title": g["group"], "icon": g["groupicon"] or "", "lines": []}; page["groups"].append(group)
        elif g["single"]: add([g["single"]])
        elif g["aol"]: add([g["aol"]])
        elif g["widget"]: add([g["widget"]])  # Orca's custom widget (e.g. bed shape dialog); the app edits the value
        elif g["optvar"]: optvars[g["optvar"]] = g["optkey"]
        elif g["usevar"]: add([optvars[g["usevar"]]] if g["usevar"] in optvars else [])
        elif g["linevar"]: lines[g["linevar"]] = (g["linelabel"], [])
        elif g["appvar"] and g["appvar"] in lines: lines[g["appvar"]][1].append(g["appkey"])
        elif g["endvar"] and g["endvar"] in lines:
            label, keys = lines.pop(g["endvar"]); add(keys, label)
    # Pages Orca builds conditionally can appear twice; keep the first. Drop empty groups/pages.
    seen, out = set(), []
    for p in pages:
        p["groups"] = [gr for gr in p["groups"] if gr["lines"]]
        if p["groups"] and p["title"] not in seen:
            seen.add(p["title"]); out.append(p)
    return out

def braced(src, start):
    """Text inside the {...} block opening at or after start (string-literal aware)."""
    i = src.index('{', start)
    depth, j = 1, i + 1
    while depth:
        c = src[j]
        if c == '"':
            j += 1
            while src[j] != '"':
                j += 2 if src[j] == '\\' else 1
        elif c == '{': depth += 1
        elif c == '}': depth -= 1
        j += 1
    return src[i + 1:j - 1]

def category_table(src, name):
    """SettingsFactory::<name> = { { L("Category"), { {"key", "label", priority}, ... } }, ... } -> {category: [(priority, key, label)]}."""
    m = re.search(r'SettingsFactory::' + name + r'\s*=', src)
    if not m:
        raise SystemExit(f"{name} not found in GUI_Factories.cpp")
    block = strip_comments(braced(src, m.end()))
    cats, cur = {}, None
    tok = re.compile(r'L\("([^"]+)"\)\s*,\s*\{|\{\s*"([^"]+)"\s*,\s*(?:L\()?"([^"]*)"\)?\s*,\s*(\d+)\s*\}')
    for t in tok.finditer(block):
        if t.group(1):
            cur = cats.setdefault(t.group(1), [])
        else:
            cur.append((int(t.group(4)), t.group(2), t.group(3)))
    return cats

def by_priority(cats):
    # Orca sorts each category by priority (stable here, so equal priorities keep source order).
    return {c: [[k, l] for _, k, l in sorted(v, key=lambda e: e[0])] for c, v in cats.items()}

def object_settings(src):
    obj, part = category_table(src, "OBJECT_CATEGORY_SETTINGS"), category_table(src, "PART_CATEGORY_SETTINGS")
    # An object offers its part settings plus its own, merged per category (SettingsFactory::get_all_visible_options).
    merged = {c: list(v) for c, v in part.items()}
    for c, v in obj.items():
        merged.setdefault(c, []).extend(v)
    return {"object": by_priority(merged), "part": by_priority(part)}

def view_types(viewer, types_hpp):
    """GCodeViewer::update_by_mode's view_type_items (before the loop naming them), named by get_view_type_string."""
    enum = braced(types_hpp, re.search(r'enum class EViewType\b', types_hpp).end())
    ordinal = {n: i for i, n in enumerate(re.findall(r'^\s*(\w+)\s*,', strip_comments(enum), re.M))}
    names = dict(re.findall(r'EViewType::(\w+)\)\s*return _u8L\("([^"]+)"\)', viewer))
    items = strip_comments(viewer[viewer.index('view_type_items.clear()'):])
    items = items[:items.index('for (')]
    return [[ordinal[t], names[t]] for t in re.findall(r'view_type_items\.push_back\(libvgcode::EViewType::(\w+)\)', items)]

def handy_models(src):
    """MenuFactory::handy_models' table: {"id", L("Label"), {"file", ...}, arrange_after_import[, is_stringhell]}."""
    table = strip_comments(braced(src, src.index('static const std::vector<HandyModel> models')))
    rows = re.findall(r'\{\s*"\w+"\s*,\s*L\("([^"]+)"\)\s*,\s*\{([^}]*)\}\s*(?:,\s*(true|false))?', table)
    return [[label, re.findall(r'"([^"]+)"', files), arrange == "true"] for label, files, arrange in rows]

def test():
    code = '''
        auto page = add_options_page(L("Quality"), "x");
        auto optgroup = page->new_optgroup(L("Layer height"), L"y");
        create_line_with_widget(optgroup.get(), "printable_area", "icon", [this](wxWindow* parent) { return 0; });
        optgroup->append_single_option_line("layer_height","z"); // optgroup->append_single_option_line("gone");
        Option option = optgroup->get_option("filename_format");
        optgroup->append_single_option_line(option, "doc");
        Line line = { L("Overhang speed"), L("tip {x}") };
        line.append_option(optgroup->get_option("overhang_1_4_speed", 0));
        line.append_option(optgroup->get_option("overhang_2_4_speed", 0));
        optgroup->append_line(line);
        const std::vector<std::string> axes{ "x", "y" };
        for (const std::string &axis : axes) { append_option_line(optgroup, "machine_max_jerk_" + axis, "d"); }
        for (const PublishablePrinterOption& opt : publishable_printer_z_hop_options())
            optgroup->append_single_option_line(opt.key, opt.icon, extruder_idx);
    '''
    read_external_lists('''const std::vector<PublishablePrinterOption>& publishable_printer_z_hop_options()
    { static const std::vector<PublishablePrinterOption> options = { { "z_hop", "a" }, { "travel_slope", "b" }, }; return options; }''')
    pages = parse(code)
    lines = pages[0]["groups"][0]["lines"]
    assert [l["keys"] for l in lines] == [["printable_area"], ["layer_height"], ["filename_format"], ["overhang_1_4_speed", "overhang_2_4_speed"],
                                          ["machine_max_jerk_x"], ["machine_max_jerk_y"], ["z_hop"], ["travel_slope"]], lines
    assert lines[3]["label"] == "Overhang speed"
    t = category_table('''std::map<std::string, std::vector<SimpleSettingData>> SettingsFactory::PART_CATEGORY_SETTINGS =
        {{L("Quality"), {{"ironing_type", "", 8}, {"bridge_density", "", 1}}},
         {L("Strength"), {{"wall_loops", "", 1}, // {"gone", "", 1},
                          {"top_shell_layers", L("Top solid layers"), 1}}}};''', "PART_CATEGORY_SETTINGS")
    t = by_priority(t)
    assert t == {"Quality": [["bridge_density", ""], ["ironing_type", ""]],
                 "Strength": [["wall_loops", ""], ["top_shell_layers", "Top solid layers"]]}, t
    v = view_types('''
        if (view_type == libvgcode::EViewType::Summary) return _u8L("Summary");
        else if (view_type == libvgcode::EViewType::Jerk)
            return _u8L("Jerk");
        view_type_items.clear();
        view_type_items.push_back(libvgcode::EViewType::Jerk);
        // view_type_items.push_back(libvgcode::EViewType::Gone);
        view_type_items.push_back(libvgcode::EViewType::Summary);
        for (int i = 0; i < 2; i++) {}
        view_type_items.push_back(libvgcode::EViewType::Tool);''',
        "enum class EViewType : uint8_t { Summary, // ORCA\n Jerk,\n Tool,\n COUNT };")
    assert v == [[1, "Jerk"], [0, "Summary"]], v
    h = handy_models('''static const std::vector<HandyModel> models = {
        {"orca_cube", L("Orca Cube"), {"OrcaCube_v2.drc", "OrcaPlug_v2.drc"}, true},
        // {"gone", L("Gone"), {"g.drc"}},
        {"3dbenchy", L("3DBenchy"), {"3DBenchy.drc"}},
        {"hell", L("String Hell"), {"s.drc"}, false, true},
    };''')
    assert h == [["Orca Cube", ["OrcaCube_v2.drc", "OrcaPlug_v2.drc"], True], ["3DBenchy", ["3DBenchy.drc"], False],
                 ["String Hell", ["s.drc"], False]], h
    print("ok")

if __name__ == "__main__":
    if sys.argv[1:] == ["--test"]:
        test(); sys.exit()
    root, out = sys.argv[1:3]
    read = lambda path: open(f"{root}/{path}", encoding="utf-8").read()
    src = read("src/slic3r/GUI/Tab.cpp")
    read_external_lists(read("src/libslic3r/PublishSettings.cpp"))
    tabs = {tab: [p for f in funcs for p in parse(body(src, f))] for tab, funcs in FUNCS.items()}
    factories = read("src/slic3r/GUI/GUI_Factories.cpp")
    tabs["object_settings"] = object_settings(factories)
    tabs["handy_models"] = handy_models(factories)
    tabs["view_types"] = view_types(read("src/slic3r/GUI/GCodeViewer.cpp"), read("src/libvgcode/include/Types.hpp"))
    with open(out, "w", encoding="utf-8") as f:
        json.dump(tabs, f, indent=1)
