package app.orcadroid

/**
 * libslic3r via JNI (native/jni/orcajni.cpp). The native model is guarded by a mutex;
 * slice() only holds it while copying the model, so edits stay responsive during slicing.
 */
object Native {
    init {
        System.loadLibrary("orcadroid")
    }

    /** Call once before anything else, with absolute app-private directories; [resourcesDir] holds profiles/. */
    @JvmStatic external fun init(dataDir: String, tmpDir: String, resourcesDir: String)

    /** Vendors with bundled profiles, sorted. */
    @JvmStatic external fun listVendors(): Array<String>

    /** Loads one vendor's profiles, replacing the previous vendor; returns its printer names. Takes seconds. */
    @JvmStatic external fun loadVendor(vendor: String): Array<String>
    /** The maker whose bundled profiles define system preset [name], or "". */
    @JvmStatic external fun presetVendor(name: String): String

    /** Selects a preset of [type] (PRINTER, FILAMENT, PROCESS); false if unknown. A printer change re-picks the others. */
    @JvmStatic external fun selectPreset(type: Int, name: String, transfer: Boolean = false): Boolean

    /** Whether unsaved edits of [type] may move to preset [name] (Orca: not for printers, nor across filament types). */
    @JvmStatic external fun canTransfer(type: Int, name: String): Boolean

    /** Presets of [type] compatible with the selection, the selected one first. */
    @JvmStatic external fun presetNames(type: Int): Array<String>

    /** Compatible presets of [type] as "name\tgroup\tsubgroup\tsystem\tlabel" (printer: model, nozzle; filament: brand, material). */
    @JvmStatic external fun presetRows(type: Int): Array<String>
    /** The user's own printers of any maker, "name\tmaker", for the maker list. */
    @JvmStatic external fun userPrinters(): Array<String>
    /** Whether the preset of [type] named [name] is a maker's profile (locked: the first edit makes a user copy). */
    @JvmStatic external fun isSystemPreset(type: Int, name: String): Boolean
    /** What Orca's sidebar shows for a preset: its alias ("Generic PLA" for a maker's filament), else [name]. */
    @JvmStatic external fun presetLabel(type: Int, name: String): String

    /** Printable area min x, min y, max x, max y, then printable height (mm), then the excluded area as x,y triangles (Orca's plate drawing). */
    @JvmStatic external fun bed(): FloatArray
    /** The plate's texture file (the printer maker's logo, .svg or .png), "" for none; see Orca's Plater::set_bed_shape. */
    @JvmStatic external fun bedTexture(): String
    /** An SVG as RGBA pixels at most [maxPx] on its longer side: width, height, then one int per pixel (bytes R, G, B, A). */
    @JvmStatic external fun rasterizeSvg(path: String, maxPx: Int): IntArray?

    /** Definitions of settings, fields joined by \u001e (see orcajni.cpp); "" for unknown keys. */
    @JvmStatic external fun optionDefs(keys: Array<String>): Array<String>

    /** "value\u001edirty(1/0)" per key from the edited preset of [type]; "" when the preset has no such key. */
    @JvmStatic external fun optionValues(type: Int, keys: Array<String>): Array<String>

    /** Changes a setting of the edited preset; throws with Orca's message on an invalid value. */
    @JvmStatic external fun setOption(type: Int, key: String, value: String)

    /** Back to the saved preset's value; [key] null reverts every setting of the preset. */
    @JvmStatic external fun revertOption(type: Int, key: String?)

    /** Number of settings changed from the saved preset. */
    @JvmStatic external fun dirtyCount(type: Int): Int

    /** Orca's UnsavedChangesDialog list: settings changed from the saved preset, each "key\u001elabel\u001esaved\u001eedited". */
    @JvmStatic external fun dirtyOptions(type: Int): Array<String>

    /**
     * Orca's Transfer on a printer change: the edited values of [keys] (process or filament) go on the presets the next
     * printer selection picks. Empty [keys] clears it.
     */
    @JvmStatic external fun cacheTransfer(type: Int, keys: Array<String>)

    /** Saves the edited preset as the user's own preset [name] (Orca's "Save as") and selects it; throws on a bad name. */
    @JvmStatic external fun savePreset(type: Int, name: String)

    /** Deletes the selected user preset; returns the preset it was based on ("" if none), to select next. */
    @JvmStatic external fun deletePreset(type: Int): String

    /** Whether the selected preset is the user's own. */
    @JvmStatic external fun isUserPreset(type: Int): Boolean
    /** The selected preset's name to restore next start (a project preset's system parent), or "" to keep the old one. */
    @JvmStatic external fun restorableName(type: Int): String

    /** Orca's off rules for the edited preset: "key\u001efield on\u001eline shown\u001ereason" per switched-off key. */
    @JvmStatic external fun settingToggles(type: Int): Array<String>

    // ---- Prepare's objects through Orca's GL layer (GLVolumes, its shaders); GL thread ----

    /** A new GL context; call before making any GL object in it. */
    @JvmStatic external fun prepareSurfaceCreated()

    /** Draws the printer's bed model and the axes (Orca's _render_bed), before the plate grid and logo. GL thread. */
    @JvmStatic external fun prepareBed(view: FloatArray, projection: FloatArray, dark: Boolean, bottom: Boolean)

    /**
     * Draws the objects as Orca's GLVolumes. [states]: each object's instance 0 matrix as shown (16 floats each);
     * [flags]: per object, [PREPARE_SELECTED], [PREPARE_OWN] (instance 0 drawn by the app: a mesh preview); [cut]: the
     * cut gizmo's plane on the selection (normal, offset) or null. Before a printer is chosen, on Orca's default bed.
     * False when Orca's shaders could not be loaded.
     */
    @JvmStatic external fun prepareRender(view: FloatArray, projection: FloatArray, states: FloatArray, flags: IntArray, cut: FloatArray?, dark: Boolean): Boolean
    const val PREPARE_SELECTED = 1
    const val PREPARE_OWN = 2

    /** The GL program of Orca's shader [name] (gouraud, gouraud_light, flat, printbed or thumbnail), its attributes at
     *  0 v_position, 1 v_normal, 2 v_tex_coord; 0 if it did not load. GL thread. */
    @JvmStatic external fun shaderProgram(name: String): Int

    /** Orca's gizmo handle shapes as triangles (x y z, normal) in a unit frame: see SHAPE_*. */
    @JvmStatic external fun gizmoMesh(shape: Int): FloatArray
    /** Ring of radius 1 around +Z, sphere of radius 1, cone of radius 1 from 0 to 1 along +Z, cube of side 1. */
    const val SHAPE_RING = 1
    const val SHAPE_SPHERE = 2
    const val SHAPE_CONE = 3
    const val SHAPE_CUBE = 4

    // ---- G-code preview (Orca's libvgcode); render/surface calls on the GL thread ----

    @JvmStatic external fun previewSurfaceCreated()

    @JvmStatic external fun previewRender(view: FloatArray, projection: FloatArray, stride: Int): Int

    /** "layers\tlow\thigh\tmoves first\tmoves last\tmove shown\tview type\tseconds\terror"; layers 0 before data loads. */
    @JvmStatic external fun previewState(): String
    /** Every layer's height (mm) in the preview, bottom first. */
    @JvmStatic external fun previewLayerZs(): FloatArray
    /** The current plate's layer G-codes (Orca's slider ticks): "type\tprint_z\tfilament (1-based)", type 0 colour change, 1 pause, 2 tool change, 3 template, 4 custom. */
    @JvmStatic external fun layerGcodes(): Array<String>
    /** "filaments\tcan change filament (0/1)\tobject by object (0/1)": what may be added at a layer of the current plate. */
    @JvmStatic external fun layerGcodeState(): String
    /** Orca's Add/Edit Custom G-code at the layer printed at [z]: sets its text, "" deletes; false when nothing changed. */
    @JvmStatic external fun setLayerCustomGcode(z: Float, text: String): Boolean
    /** The custom G-code text at the layer printed at [z], or "". */
    @JvmStatic external fun layerCustomGcode(z: Float): String
    /** At the layer printed at [z]: [type] 1 adds a pause, 2 a change to filament [extruder] (1-based), -1 deletes; false when nothing changed. */
    @JvmStatic external fun setLayerGcode(z: Float, type: Int, extruder: Int): Boolean
    /** The printer's pause G-code; empty means a pause does not stop the printer. */
    @JvmStatic external fun pauseGcode(): String

    @JvmStatic external fun previewSetLayers(low: Int, high: Int)

    @JvmStatic external fun previewSetMove(last: Int)

    /** libvgcode::EViewType ordinal. */
    @JvmStatic external fun previewSetViewType(type: Int)

    @JvmStatic external fun previewLayerZ(layer: Int): Float

    /** Legend rows for the current colour scheme (format in preview.cpp previewLegend): feature types with time, %, grams, then Travel. */
    @JvmStatic external fun previewLegend(): Array<String>
    /** Hides or shows a feature type (GL thread). */
    @JvmStatic external fun previewToggleRole(role: Int)
    /** '1'/'0' per option: travel, wipe, retract, unretract, seams, tool change, colour change, pause, custom G-code. */
    @JvmStatic external fun previewOptions(): String
    /** GL thread. */
    @JvmStatic external fun previewToggleOption(option: Int)

    const val PRINTER = 0
    const val FILAMENT = 1
    const val PROCESS = 2

    /**
     * Loads STL/OBJ/3MF from a local path, replacing the current model; returns the object count, negated when an Orca
     * project's settings replaced the selected presets. Throws RuntimeException on failure.
     */
    @JvmStatic external fun loadModel(path: String, geometryOnly: Boolean): Int
    /** Orca's toolbar Add: appends the file's objects to the current plate (geometry only), each in a free spot. */
    @JvmStatic external fun addModel(path: String): Int

    /**
     * Saves the plates and the edited settings as an Orca project (.3mf), with each plate's picture: [thumbnails] holds a
     * 512x512 RGBA image per plate (empty for none), stored as Metadata/plate_N.png. Throws RuntimeException on failure.
     */
    @JvmStatic external fun saveProject(path: String, thumbnails: Array<ByteArray>)

    /** slice()'s messages the app acts on (orcajni.cpp throws exactly these): stop "Slice all"; skip an empty plate. */
    const val CANCELED = "Canceled"
    const val NOTHING_TO_SLICE = "Nothing to slice on this plate"

    /** Slices the current model and writes G-code to [outPath]; returns "N layers, 1h20m", then one warning per line. */
    @JvmStatic external fun slice(outPath: String, nameBase: String): String
    /** The object index a failed slice() named (Orca's "Jump to" on the error), -1 for none. */
    @JvmStatic external fun sliceErrorObject(): Int

    /** Progress of a running slice() as "percent\tstep text"; safe to poll from any thread. */
    @JvmStatic external fun sliceProgress(): String
    /** Orca's painting gizmos; type 0 support, 1 seam, 2 fuzzy skin. One stroke: begin, dabs, end (one undo step). */
    @JvmStatic external fun paintBegin(obj: Int, type: Int)
    @JvmStatic external fun paintAt(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float, ex: Float, ey: Float, ez: Float,
                                    radius: Float, state: Int, sphere: Boolean, overhang: Float, fill: Float): Boolean
    @JvmStatic external fun paintEnd()
    /** Orca's Gap fill: painted or unpainted patches under [area] mm² take their neighbours' state. */
    @JvmStatic external fun paintGapFill(obj: Int, type: Int, area: Float)
    @JvmStatic external fun paintClear(obj: Int, type: Int)
    /** Painted triangles (object coordinates, 10 floats per vertex with colour) of one kind; live during a stroke. */
    @JvmStatic external fun paintOverlay(obj: Int, type: Int): FloatArray
    /** Shows [plate]'s last slice in the preview; false if it was never sliced. */
    @JvmStatic external fun showPlateResult(plate: Int): Boolean

    /** Stops a running slice(), which then throws RuntimeException("Canceled"). */
    @JvmStatic external fun cancelSlice()

    @JvmStatic external fun objectCount(): Int

    /** Object-space triangles: x,y,z,nx,ny,nz per vertex, 3 vertices per triangle. */
    @JvmStatic external fun getMesh(obj: Int): FloatArray

    /** Instance state, 37 floats: model matrix (16, column-major), world bbox min/max (6), offset (3), rotation rad (3), scale x/y/z (3),
     *  box of its parts in its own frame min/max (6). */
    @JvmStatic external fun getInstance(obj: Int): FloatArray

    /**
     * Sets position, rotation (radians) and scale along the object's own axes, then drops the object onto the bed;
     * with [allowSink] an object partly below the bed stays there (Orca's sinking). Returns the new state.
     */
    /** Sets the object's (first instance's) whole transform, column-major 4x4; returns its state as setInstance. */
    @JvmStatic external fun setInstanceMatrix(obj: Int, matrix: FloatArray, allowSink: Boolean): FloatArray
    @JvmStatic external fun setInstance(
        obj: Int, x: Float, y: Float, z: Float, rx: Float, ry: Float, rz: Float, sx: Float, sy: Float, sz: Float, allowSink: Boolean,
    ): FloatArray

    @JvmStatic external fun deleteObject(obj: Int)

    /** Orca's Arrange of all objects; returns how many did not fit on the bed. */
    @JvmStatic external fun arrange(): Int

    /** Orca's auto-orient of object [obj], or of all objects when -1. */
    @JvmStatic external fun orient(obj: Int)

    /** Saves the model on the undo stack before a pose edit (the other edits save it themselves). */
    @JvmStatic external fun snapshot()
    /** The G-code thumbnail sizes the printer asks for, as width, height pairs. */
    @JvmStatic external fun thumbnailSizes(): IntArray
    /** Orca's filament list: each filament as "preset\t#RRGGBB" (filament 1 is the selected filament preset). */
    @JvmStatic external fun filaments(): Array<String>
    /** One more filament (the last one's preset, the next colour of Orca's palette). */
    @JvmStatic external fun addFilament()
    /** Removes filament [idx] (0-based); objects on it go to filament 1, later ones move down. */
    @JvmStatic external fun deleteFilament(idx: Int)
    /** Filament [idx]'s preset (idx > 0; filament 1 is selectPreset(FILAMENT)), taking the preset's colour. */
    @JvmStatic external fun setFilament(idx: Int, name: String)
    /** Whether a preset of [type] named [name] exists (compatible or not). */
    @JvmStatic external fun presetExists(type: Int, name: String): Boolean
    /** Orca's remembered filament list of a printer: filaments 2 and up take [names], all take [colours]. */
    @JvmStatic external fun setFilaments(names: Array<String>, colours: Array<String>)
    /** Orca's filament edit button: the filament settings now show filament [idx]; [transfer] carries unsaved edits. */
    @JvmStatic external fun editFilament(idx: Int, transfer: Boolean)
    /** The filament the filament settings show (0-based). */
    @JvmStatic external fun editedFilament(): Int
    @JvmStatic external fun setFilamentColour(idx: Int, colour: String)
    /** The object's (vol -1) or a part's filament, 1-based; 0 lets a part follow its object. */
    @JvmStatic external fun setExtruder(obj: Int, vol: Int, extruder: Int)
    /** The first filament's colour, "#RRGGBB" (or ""). */
    @JvmStatic external fun filamentColour(): String
    /** RGBA renders (rows bottom first) for those sizes, used by the next slice. */
    @JvmStatic external fun setThumbnails(sizes: IntArray, images: Array<ByteArray>)
    /** Names of the objects laid over their plate's boundary or taller than the printer (Orca's ObjectClashed). */
    @JvmStatic external fun clashes(): Array<String>
    /** Dovetail preview: [upper float count, upper triangles, lower triangles] (x y z nx ny nz, object coordinates). */
    @JvmStatic external fun groovePreview(obj: Int, cx: Float, cy: Float, cz: Float, rx: Float, ry: Float, rz: Float, groove: FloatArray): FloatArray
    /** Orca's Scale to fit: the object scaled uniformly to fill the build volume, centred on the current plate; its new state. */
    @JvmStatic external fun scaleToFit(obj: Int): FloatArray?

    /** Orca's Undo (Ctrl+Z), or Redo (Ctrl+Y) with [redo]; false when there is nothing to step to. */
    @JvmStatic external fun undo(redo: Boolean): Boolean

    /** "undo count\tredo count". */
    @JvmStatic external fun undoState(): String

    /** Whether plate [plate]'s last slice is still its G-code after the changes since (Orca's per-plate Print::apply). */
    @JvmStatic external fun plateSliced(plate: Int): Boolean
    @JvmStatic external fun plateToolpathsKept(plate: Int): Boolean

    /** The model's change state: every edit makes a new one, undo and redo bring back the earlier one. */
    @JvmStatic external fun modelGeneration(): Long

    /** Orca's object list: "object\tname\tinstances\toverrides" rows, each followed by "volume\ttype\tname\toverrides" rows. */
    @JvmStatic external fun objectList(): String

    @JvmStatic external fun renameObject(obj: Int, name: String)

    /** Modifiers, negative parts and support volumes of [obj]: triangles, 10 floats per vertex (xyz, normal, RGBA). */
    @JvmStatic external fun getVolumeOverlay(obj: Int): FloatArray
    /** Triangles (x y z, normal, RGBA) of volumes [vols] of [obj], volume k in colors[4k..4k+3]. */
    @JvmStatic external fun volumeHighlight(obj: Int, vols: IntArray, colors: FloatArray): FloatArray

    /** Orca's Add Part / Negative Part / Modifier / Support Blocker / Support Enforcer ([type], ModelVolumeType) > [shape]. */
    @JvmStatic external fun addVolume(obj: Int, type: Int, shape: String): Int

    /** Object whose parts the world ray origin + t * dir hits first, or -1 (Orca picks by mesh). */
    @JvmStatic external fun pick(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Int

    /** Plates: count, current index, then min x, min y, max x, max y of each (mm). */
    @JvmStatic external fun plates(): FloatArray

    @JvmStatic external fun addPlate()

    /** Orca's Duplicate Current Plate: a new last plate with copies of [plate]'s objects. One undo step. */
    @JvmStatic external fun duplicatePlate(plate: Int)

    /** Deletes the plate and its objects; throws for the last plate. */
    @JvmStatic external fun deletePlate(plate: Int)

    @JvmStatic external fun selectPlate(plate: Int)

    /** Plate under the object, or -1. */
    @JvmStatic external fun objectPlate(obj: Int): Int

    /**
     * Orca's Cut by plane through world point (cx, cy, cz), turned rx, ry, rz radians. [flags]: CUT_* bits.
     * The pieces replace the object at the end of the object list; returns their count.
     */
    @JvmStatic external fun cutObject(obj: Int, cx: Float, cy: Float, cz: Float, rx: Float, ry: Float, rz: Float, flags: Int,
                                      connectors: FloatArray, conn: FloatArray, kind: IntArray, groove: FloatArray): Int

    /**
     * Orca's calibration tests (Calibration menu): [mode] is CalibMode (see [Calibration]), with the dialog's start, end,
     * step and "Auto-scale for nozzle". Replaces the scene with the test model and edits the selected presets as Orca
     * does; throws Orca's message on invalid values. Returns the object count.
     */
    @JvmStatic external fun calibrate(mode: Int, start: Double, end: Double, step: Double, resize: Boolean,
                                      accels: DoubleArray? = null, speeds: DoubleArray? = null): Int

    /** Orca's flow rate test: [type] 0 Pass 1, 1 Pass 2, 2 YOLO, 3 YOLO perfectionist; [pattern] 0 Archimedean chords, 1 monotonic. */
    @JvmStatic external fun calibrateFlow(type: Int, pattern: Int): Int
    /** Orca's Change type of a volume (ModelVolumeType 0..4); returns its index after re-sorting. */
    @JvmStatic external fun setVolumeType(obj: Int, vol: Int, type: Int): Int
    /** Orca's motion tests' printer facts: "jd"/"jerk", "rrf" or "", then the firmware's input shaper types. */
    @JvmStatic external fun motionCalibInfo(): Array<String>
    /** Input shaping frequency (10) / damping (11) or cornering (12); see orcajni.cpp for the arguments. */
    @JvmStatic external fun calibrateMotion(mode: Int, model: Int, start: Double, end: Double, fx0: Double, fx1: Double,
                                            fy0: Double, fy1: Double, shaper: String?): Int

    /** Where the world ray meets the cut plane, if inside [obj]'s cross-section there; empty otherwise. */
    @JvmStatic external fun cutPlanePoint(obj: Int, cx: Float, cy: Float, cz: Float, rx: Float, ry: Float, rz: Float,
                                          ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): FloatArray

    const val CUT_KEEP_UPPER = 1
    const val CUT_KEEP_LOWER = 2
    const val CUT_TO_PARTS = 4
    const val CUT_PLACE_UPPER = 8
    const val CUT_PLACE_LOWER = 16
    const val CUT_FLIP_UPPER = 32
    const val CUT_FLIP_LOWER = 64

    /**
     * Orca's measure tool: the point, edge, circle or plane under the world ray, or empty. Floats: type (1 point,
     * 2 edge, 4 circle, 8 plane), pt1, pt2, value, has pt3, pt3; planes add a float count and their triangles (xyz).
     * Point: pt1. Edge: pt1-pt2. Circle: centre pt1, normal pt2, radius value. Plane: normal pt1, point pt2.
     */
    @JvmStatic external fun measureFeature(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): FloatArray
    /** Touch snap targets of the flat face under the ray: corner points, then edges and circles (12 floats each). */
    @JvmStatic external fun measureCandidates(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): FloatArray

    /** Between two features: has angle, angle (rad), has distance, distance, from (3), to (3), has xyz, dx, dy, dz. */
    @JvmStatic external fun measure(a: FloatArray, b: FloatArray): FloatArray

    /**
     * Orca's Simplify preview of the object's first part: by quadric error ([maxError] >= 0) or down to [wantedCount]
     * triangles. Returns triangles before, after, then the object's mesh like getMesh. Slow: call off the UI thread.
     */
    @JvmStatic external fun simplify(obj: Int, maxError: Float, wantedCount: Int): FloatArray

    /** Orca's mesh boolean on two volumes of [obj]: [op] 0 union, 1 difference, 2 intersection. */
    @JvmStatic external fun meshBoolean(obj: Int, src: Int, tool: Int, op: Int, deleteTool: Boolean)

    /**
     * Orca's text emboss: [text] in the TrueType file [font] as a new volume on the surface of [obj] that the world ray
     * hits. [f]: size mm, depth mm, boldness, skew, rotation (clockwise degrees); [i]: char gap, line gap (font points),
     * alignment (0 left, 1 centre, 2 right), type (0 part, 1 negative part, 2 modifier). Returns the volume index.
     */
    @JvmStatic external fun addText(obj: Int, text: String, font: String, f: FloatArray, i: IntArray,
                                    ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Int

    /** Rebuilds text volume [vol] with new options (as addText); [snapshot] takes an undo step first. */
    @JvmStatic external fun updateText(obj: Int, vol: Int, text: String, font: String, f: FloatArray, i: IntArray, snapshot: Boolean)

    /** Text volume options: text, font path, then the addText f and i values tab separated; empty if not text. */
    @JvmStatic external fun getText(obj: Int, vol: Int): Array<String>

    /** Moves text volume [vol] to where the world ray meets [obj], keeping its rotation (Orca's surface drag). */
    @JvmStatic external fun moveText(obj: Int, vol: Int, ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float)

    /**
     * Orca's SVG emboss: the SVG file [path] as a new volume of [type] on [obj] where the world ray hits.
     * [f]: width mm (0 = the file's own size), depth mm, rotation (clockwise degrees). Returns the volume index.
     */
    @JvmStatic external fun addSvg(obj: Int, path: String, f: FloatArray, type: Int,
                                   ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Int

    /** Rebuilds SVG volume [vol] (as addSvg; empty [path] keeps its file); [snapshot] takes an undo step first. */
    @JvmStatic external fun updateSvg(obj: Int, vol: Int, path: String, f: FloatArray, type: Int, snapshot: Boolean)

    /** SVG volume options: path, then "width depth rotation type" tab separated; empty if not an SVG. */
    @JvmStatic external fun getSvg(obj: Int, vol: Int): Array<String>

    /** Orca's Lay on Face: puts the flat face of [obj] under the world ray on the bed; false when there is none. */
    @JvmStatic external fun layOnFace(obj: Int, ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Boolean
    /** Lay on face's candidate faces of [obj], as [volumeHighlight] triangles. */
    @JvmStatic external fun layOnFacePlanes(obj: Int): FloatArray

    /** Brim ears of [obj]: world x, y, z, radius each. */
    @JvmStatic external fun brimEars(obj: Int): FloatArray

    /** Orca's default ear radius for the current settings (8 first-layer line widths). */
    @JvmStatic external fun brimEarDefaultRadius(): Float

    /** Adds a brim ear of [radius] mm where the world ray meets [obj]. */
    @JvmStatic external fun addBrimEar(obj: Int, radius: Float, ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float)

    @JvmStatic external fun removeBrimEar(obj: Int, index: Int)

    @JvmStatic external fun clearBrimEars(obj: Int)

    /** Orca's Auto-generate: ears at the first layer's corners sharper than [maxAngle]°; returns how many were added. */
    @JvmStatic external fun autoBrimEars(obj: Int, radius: Float, maxAngle: Float, detection: Float): Int

    /** Object and volume the world ray hits first, -1 -1 for none. */
    @JvmStatic external fun pickVolume(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): IntArray

    /** Makes the last simplify preview of [obj] its mesh. */
    @JvmStatic external fun simplifyApply(obj: Int)

    /** Position of volume [vol] of [obj] in world coordinates (mm). */
    @JvmStatic external fun getVolumePosition(obj: Int, vol: Int): FloatArray

    @JvmStatic external fun setVolumePosition(obj: Int, vol: Int, x: Float, y: Float, z: Float)

    /** Throws RuntimeException for the object's last part. */
    @JvmStatic external fun deleteVolume(obj: Int, vol: Int)

    /** Setting overrides of object [obj], or of its volume [vol] when vol >= 0 (Orca's per-object settings). */
    @JvmStatic external fun objectOptionKeys(obj: Int, vol: Int): Array<String>

    @JvmStatic external fun objectOptionValues(obj: Int, vol: Int, keys: Array<String>): Array<String>

    /** Sets an override from text; null adds it with the process value. Throws RuntimeException on a bad value. */
    @JvmStatic external fun setObjectOption(obj: Int, vol: Int, key: String, value: String?)

    @JvmStatic external fun removeObjectOption(obj: Int, vol: Int, key: String)

    /** Mirrors along world axis 0/1/2 through the object's origin. */
    @JvmStatic external fun mirrorObject(obj: Int, axis: Int)
    /** Orca's Split to objects / to parts; returns the piece count (1: nothing to split). */
    @JvmStatic external fun splitToObjects(obj: Int): Int
    @JvmStatic external fun splitToParts(obj: Int): Int

    /** Orca's Center: the object centred on the current plate. */
    @JvmStatic external fun centerObject(obj: Int)
    /** Orca's Convert from inch (or meter); returns the converted object's index. */
    @JvmStatic external fun convertUnits(obj: Int, fromMeter: Boolean): Int

    /** Orca's Open G-code: the file's moves as plate 1's preview (call after [newProject]). Returns the print time. */
    @JvmStatic external fun loadGcode(path: String): String

    /** Orca's New project: no objects, one plate; presets stay. */
    @JvmStatic external fun newProject()
    /** Binary STL (or Draco .drc with [drc]) of one object ([obj]) or of every object (-1), as Orca's Export STL / DRC. */
    @JvmStatic external fun exportStl(path: String, obj: Int, drc: Boolean = false, drcBits: Int = 0)
    /** Orca's Clone: [count] copies as new objects in free spots. Returns the last copy's index. */
    @JvmStatic external fun cloneObject(obj: Int, count: Int): Int
    /** Orca's Set number of instances. */
    @JvmStatic external fun setInstances(obj: Int, count: Int): Int
    /** Orca's Edit > Delete all: the objects go, plates and settings stay. */
    @JvmStatic external fun deleteAll()
    /** Orca's Plate Settings: name, curr_bed_type, print_sequence, spiral_mode as config text ("" = same as global). */
    @JvmStatic external fun plateSettings(plate: Int): Array<String>
    @JvmStatic external fun setPlateSettings(plate: Int, values: Array<String>)
    /** Orca's Height Range Modifier: the object's ranges as min, max Z pairs (mm). Their settings: vol = -2 - index. */
    @JvmStatic external fun layerRanges(obj: Int): FloatArray
    /** Adds a range (the first at 0-2 mm when [after] < 0); false when there is no room. */
    @JvmStatic external fun addLayerRange(obj: Int, after: Int): Boolean
    @JvmStatic external fun deleteLayerRange(obj: Int, index: Int)
    @JvmStatic external fun setLayerRange(obj: Int, index: Int, lo: Float, hi: Float)
    /** Starts (true) or ends (false) a batch of edits that undo as one step (group actions). */
    @JvmStatic external fun batch(on: Boolean)
    /** Orca's Arrange selection: these objects on the current plate, around the rest; returns how many did not fit. */
    @JvmStatic external fun arrangeObjects(objs: IntArray): Int
    /** Orca's Assemble: the objects become one multi-part "Assembly" object; returns its index. */
    @JvmStatic external fun assemble(objs: IntArray): Int
    /** Orca's Assemble into a single part: the object's parts merge into one. */
    @JvmStatic external fun mergeParts(obj: Int)
    /** Orca's plate menu: Arrange current plate; returns how many did not fit. */
    @JvmStatic external fun arrangePlate(): Int
    /** Orca's plate menu: Delete all objects on the current plate. */
    @JvmStatic external fun deletePlateObjects()
    /** Orca's Set as Individual Objects: each instance becomes an object; returns the count. */
    @JvmStatic external fun instancesToObjects(obj: Int): Int
    /** Orca's Variable layer height: action 0 reset, 1 adaptive, 2 smooth, -1 read; returns z, height pairs. */
    @JvmStatic external fun layerProfile(obj: Int, action: Int, quality: Float, radius: Int, keepMin: Boolean): FloatArray
    /** Orca's Fill bed with copies (new objects) or with instances; returns how many were added. */
    @JvmStatic external fun fillBed(obj: Int, asInstances: Boolean): Int
    /** Orca's Add Primitive (Cube, Cylinder, Sphere, Cone, Disc, Torus) as a new object; returns its index. */
    @JvmStatic external fun addPrimitive(shape: String): Int
    /**
     * Orca's Import Configs: user presets from .json / .zip / .orca_* files, loading the makers their parents come from.
     * One line per preset: "1\tname" imported, "0\tname\treason" skipped; a last "2\tcount" for settings substituted.
     */
    /** The prime towers of the plates holding objects: plate, x, y (front-left corner), width, depth, height in world
     *  mm each; empty when none. */
    @JvmStatic external fun wipeTowers(): FloatArray

    /** Orca's prime tower drag: the current plate's tower to world (x, y), its front-left corner, kept on the bed. */
    @JvmStatic external fun setWipeTower(x: Float, y: Float)

    @JvmStatic external fun importPresets(paths: Array<String>, keep: Array<String>): Array<String>

    /** The presets in [paths] named like an existing user preset: Orca asks before overwriting each. */
    @JvmStatic external fun importConflicts(paths: Array<String>): Array<String>

    /** Orca's Replace with 3D file: volume [vol] of object [obj] takes the mesh of the model file at [path]. Throws on failure. */
    /** Orca's "Keep painted feature after mesh change" for split, cut and simplify. */
    @JvmStatic external fun setKeepPainting(on: Boolean)
    /** Sets one of Orca's app config keys its GL code reads (Graphics.nativeKeys, "preview_last_view_type"). */
    @JvmStatic external fun appConfigSet(key: String, value: String)
    @JvmStatic external fun replaceVolume(obj: Int, vol: Int, path: String, keepPainting: Boolean)
    /** Orca's Export Configs: the selected non-system presets as .json files in [dir]; returns their paths. */
    @JvmStatic external fun exportPresets(dir: String): Array<String>
    /** Orca's Printable toggle, for every instance of the object. */
    @JvmStatic external fun setPrintable(obj: Int, printable: Boolean)

    /** Orca's instance + / -; returns the instance count. */
    @JvmStatic external fun changeInstances(obj: Int, add: Boolean): Int

    /** Returns the index of the copy. */
    @JvmStatic external fun duplicateObject(obj: Int): Int
}
