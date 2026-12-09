package app.orcadroid

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Instance offset (mm), rotation (radians, XYZ Euler, Orca's convention R = Rz·Ry·Rx) and scale per local axis. */
data class Pose(val x: Float, val y: Float, val z: Float, val rx: Float, val ry: Float, val rz: Float,
                val sx: Float, val sy: Float, val sz: Float) {
    /** Uniform scale as Orca's panel shows it when all axes agree (the X factor otherwise). */
    val scale get() = sx

    /** All axes multiplied by [f], keeping their ratios. */
    fun scaledBy(f: Float) = copy(sx = sx * f, sy = sy * f, sz = sz * f)
}

/** Native model <-> renderer <-> Compose state. Call from the main thread (load may run on a worker). */
class Scene(val renderer: ModelRenderer, private val redraw: () -> Unit) {
    var selected by mutableIntStateOf(-1)
        private set
    /**
     * Orca's multi-selection: every selected object when there are several ([selected], the last one added, among
     * them), empty with one or none. Long press adds or takes away an object; a plain tap selects one again.
     */
    var group by mutableStateOf(emptySet<Int>())
        private set
    /** The selected objects: the group, or the one selected object. */
    val members: Set<Int> get() = group.ifEmpty { if (selected >= 0) setOf(selected) else emptySet() }

    /** Pose of the selected object, or null. */
    var pose by mutableStateOf<Pose?>(null)
        private set
    var objectCount by mutableIntStateOf(0)
        private set
    /** Bumped on every change to what would be sliced; G-code from an older revision is stale. */
    /** Bumped at each drawn frame (camera moves included), so Compose overlays re-project their 3D anchors. */
    var frame by mutableIntStateOf(0)
    var revision by mutableIntStateOf(0)
        private set
    /** Plate switches bump [revision] (the view changes) but leave every plate's slice valid. */
    private var plateSwitches = 0
    /** Changes that make slices stale: [revision] without plate switches. */
    val editRevision get() = revision - plateSwitches

    /** Steps available on the undo and redo stacks. */
    var undoSteps by mutableStateOf(0 to 0)
        private set

    /** Orca's transform gizmo shown on the selection: GIZMO_MOVE, GIZMO_ROTATE or GIZMO_SCALE (keys M, R, S). */
    var gizmo by mutableIntStateOf(GIZMO_MOVE)
        private set

    /** Bumped when a tool finishes on its own (cut, simplify applied): the UI folds the tool card back. */
    var toolEnded by mutableIntStateOf(0)
        private set

    private fun endTool() { showGizmo(GIZMO_MOVE); toolEnded++ }

    /** Draws volumes [vols] of [obj] translucent in [colors] (RGBA each) over the object; empty [vols] clears. */
    fun highlightVolumes(obj: Int, vols: IntArray, colors: FloatArray) {
        renderer.highlight = if (vols.isEmpty()) null else obj to Native.volumeHighlight(obj, vols, colors)
        redraw()
    }


    /** Shows Native.groovePreview's result in place of the selected object (null or empty: the plain object again). */
    fun setCutShape(data: FloatArray?) {
        renderer.cutShape = data?.takeIf { it.size > 1 }?.let { d ->
            val buf = java.nio.ByteBuffer.allocateDirect((d.size - 1) * 4).order(java.nio.ByteOrder.nativeOrder()).asFloatBuffer()
            buf.put(d, 1, d.size - 1).position(0)
            buf to d[0].toInt()
        }
        redraw()
    }

    /** Painting brush, as Orca's painter gizmos: state 1 enforce / paint, 2 block, 0 erase; radius mm; sphere or
     *  circle cursor; overhang angle (0 = paint anywhere, else only overhangs up to it). */
    var paintState by mutableIntStateOf(1)
    var paintRadius by mutableStateOf(2f)
    var paintSphere by mutableStateOf(false)
    var paintOverhang by mutableStateOf(0f)
    /** Orca's Smart fill tool (support and fuzzy skin) instead of the brush, and its face angle (default 30°). */
    var paintFill by mutableStateOf(false)
    var paintFillAngle by mutableStateOf(30f)
    /** Orca's Gap fill tool (support painting): no brush, a Perform button with the gap area (mm², 0..5). */
    var paintGap by mutableStateOf(false)
    var paintGapArea by mutableStateOf(0f)
    private var painting = false

    /** Shows the selected object's painting of the current kind (none outside the painting tools). */
    fun showPaint() {
        val i = selected
        renderer.highlight = if (i >= 0 && isPaintGizmo(gizmo)) i to Native.paintOverlay(i, gizmo - GIZMO_SUPPORT) else null
        redraw()
    }

    fun hidePaint() { renderer.highlight = null; redraw() }

    /** A brush stroke on the selected object: start (false when the finger is not on it), dabs, end. */
    fun paintStart(px: Float, py: Float): Boolean {
        val i = selected
        if (i < 0 || !isPaintGizmo(gizmo) || (paintGap && (gizmo == GIZMO_SUPPORT || gizmo == GIZMO_COLOR)) || renderer.pick(px, py) != i) return false
        Native.paintBegin(i, gizmo - GIZMO_SUPPORT)
        painting = true
        paintMove(px, py)
        return true
    }

    fun paintMove(px: Float, py: Float) {
        if (!painting) return
        val (o, d) = renderer.ray(px, py)
        val e = renderer.eye()
        // Fuzzy skin has one state: "block" erases there, as Orca's fuzzy skin gizmo only paints or erases.
        val state = if (gizmo == GIZMO_FUZZY && paintState == 2) 0 else paintState
        if (Native.paintAt(o[0], o[1], o[2], d[0], d[1], d[2], e[0], e[1], e[2], paintRadius, state, paintSphere, paintOverhang,
                if (paintFill && gizmo != GIZMO_SEAM) paintFillAngle else -1f)) showPaint()
    }

    fun paintStop() {
        if (!painting) return
        painting = false
        Native.paintEnd()
        changed()
        showPaint()
    }

    fun paintGapFill() {
        if (selected < 0) return
        Native.paintGapFill(selected, gizmo - GIZMO_SUPPORT, paintGapArea)
        changed()
        showPaint()
    }

    fun paintClear() {
        if (selected < 0) return
        Native.paintClear(selected, gizmo - GIZMO_SUPPORT)
        changed()
        showPaint()
    }

    fun showGizmo(g: Int) {
        endSimplifyPreview()
        if (isPaintGizmo(gizmo) && !isPaintGizmo(g)) renderer.highlight = null
        gizmo = g
        renderer.gizmo = g
        editingConnectors = false
        if (g == GIZMO_CUT) resetCut() else renderer.cutPlane = null
        if (g != GIZMO_TEXT) textTarget = -1
        if (g != GIZMO_SVG) svgTarget = -1
        if (g == GIZMO_BRIM) refreshEars() else renderer.setBrimEars(FloatArray(0))
        if (isPaintGizmo(g)) showPaint()
        clearMeasure()
        redraw()
    }

    /** Cut plane: a point on it (world mm) and its rotation (radians, Orca's convention): tilt about X and Y, and the
     *  turn about its normal (which orients a dovetail's groove), as Orca's cut gizmo. */
    var cutCenter by mutableStateOf<FloatArray?>(null)
        private set
    var cutRx by mutableStateOf(0f)
        private set
    var cutRy by mutableStateOf(0f)
        private set
    var cutRz by mutableStateOf(0f)
        private set

    /** Measure tool: the selected features (up to two, Native.measureFeature floats) and their measurement. */
    var measureFeatures by mutableStateOf<List<FloatArray>>(emptyList())
        private set
    var measureResult by mutableStateOf<FloatArray?>(null)
        private set

    /** Screen pixels per dp, for touch sizes (set by the view). */
    var density = 1f
    /** Snap targets of the face touched last (Native.measureCandidates); its corners are drawn as rings. */
    private var measureSnap = FloatArray(0)

    /**
     * Touch snapping: a tap within a fingertip of a corner of the touched face picks that corner as a point, near one of
     * its edges the edge, near a circle's centre the circle. Orca snaps within half a millimetre of the mouse, which a
     * finger cannot hit.
     */
    private fun snapFeature(targets: FloatArray, px: Float, py: Float): FloatArray? {
        val corner = 24 * density; val edge = 14 * density
        var best: FloatArray? = null; var bestD = Float.MAX_VALUE
        for (pass in 0..1) { // corners and circle centres first, then edges
            for (k in 0 until targets.size / 12) {
                val f = targets.copyOfRange(12 * k, 12 * k + 12)
                val type = f[0].toInt()
                val dist = when {
                    pass == 0 && (type == 1 || type == 4) -> renderer.project(f.copyOfRange(1, 4)).let { kotlin.math.hypot(it[0] - px, it[1] - py) }
                        .takeIf { it < corner }
                    pass == 1 && type == 2 -> {
                        val a = renderer.project(f.copyOfRange(1, 4)); val b = renderer.project(f.copyOfRange(4, 7))
                        ModelRenderer.segmentDistance(px, py, a[0], a[1], b[0], b[1]).takeIf { it < edge }
                    }
                    else -> null
                } ?: continue
                if (dist < bestD) { bestD = dist; best = f }
            }
            if (best != null) return best
        }
        return null
    }

    /** Long-press aiming: what a lift here would pick, highlighted; null hides it. */
    private var aimed: FloatArray? = null
    fun measureAim(px: Float, py: Float) {
        aimed = measurePick(px, py).takeIf { it.isNotEmpty() }
        renderer.measureHover = aimed
        redraw()
    }
    fun measureAimEnd(commit: Boolean) {
        val f = aimed
        aimed = null
        renderer.measureHover = null
        if (commit && f != null) addMeasureFeature(f) else redraw()
    }

    /** Orca's measure selection: the first tap picks feature 1, the second feature 2, a third starts over. */
    fun measureTap(px: Float, py: Float) {
        val f = measurePick(px, py)
        if (f.isEmpty()) { redraw(); return }
        addMeasureFeature(f)
    }

    /** The feature a tap at px, py picks (with touch snapping); empty for none. Updates the corner rings. */
    private fun measurePick(px: Float, py: Float): FloatArray {
        val (o, d) = renderer.ray(px, py)
        val fresh = Native.measureCandidates(o[0], o[1], o[2], d[0], d[1], d[2])
        // The last face's targets also catch a tap just off the object, at a corner on its outline.
        val f = snapFeature(fresh, px, py) ?: snapFeature(measureSnap, px, py) ?: Native.measureFeature(o[0], o[1], o[2], d[0], d[1], d[2])
        if (fresh.isNotEmpty()) {
            measureSnap = fresh
            renderer.measureCorners = (0 until fresh.size / 12).filter { fresh[12 * it] == 1f }.flatMap { fresh.copyOfRange(12 * it + 1, 12 * it + 4).toList() }.toFloatArray()
        }
        return f
    }

    private fun addMeasureFeature(f: FloatArray) {
        measureFeatures = if (measureFeatures.size >= 2) listOf(f) else measureFeatures + listOf(f)
        measureResult = if (measureFeatures.size == 2) Native.measure(measureFeatures[0], measureFeatures[1]) else null
        renderer.setMeasure(measureFeatures, measureResult)
        redraw()
    }

    /** Text tool settings (TextPanel edits them); a tap on the object adds the text there. */
    var textSpec by mutableStateOf(TextSpec())
    var textError by mutableStateOf<String?>(null)

    /** Text volume being edited, or -1 when a tap adds new text. */
    var textTarget by mutableIntStateOf(-1)
        private set
    private var textEdits = 0 // updates since the target was picked: the first one takes the undo step

    /** Tap in the text tool: on existing text it opens that text for editing (as Orca does), elsewhere it adds text. */
    fun textTap(px: Float, py: Float) {
        val (o, d) = renderer.ray(px, py)
        val i = selected
        val hit = Native.pickVolume(o[0], o[1], o[2], d[0], d[1], d[2])
        if (hit[0] == i && Native.getText(i, hit[1]).isNotEmpty()) { if (hit[1] != textTarget) editText(hit[1]); return }
        val v0 = textTarget
        if (v0 >= 0) {
            // The open text moves to the tap, as Orca drags text over the surface; New text adds another.
            textError = runCatching { Native.moveText(i, v0, o[0], o[1], o[2], d[0], d[1], d[2]); reload(select = i) }.exceptionOrNull()?.message
            return
        }
        val t = textSpec
        textError = runCatching {
            val v = Native.addText(i, t.text, t.font, t.floats(), t.ints(), o[0], o[1], o[2], d[0], d[1], d[2])
            reload(select = i)
            textTarget = v // Orca keeps the new text open for editing
            textEdits = 1  // its creation was the undo step
        }.exceptionOrNull()?.message
    }

    /** Opens text volume [vol] of the selected object in the text tool. */
    fun editText(vol: Int) {
        val r = Native.getText(selected, vol)
        if (r.isEmpty()) return
        if (gizmo != GIZMO_TEXT) showGizmo(GIZMO_TEXT)
        textSpec = TextSpec.of(r)
        textTarget = vol
        textEdits = 0
        textError = null
    }

    /** Opens text or SVG volume [vol] in its tool (object-list rows do this, as in Orca). */
    fun editEmboss(vol: Int) {
        if (Native.getSvg(selected, vol).isNotEmpty()) editSvg(vol) else editText(vol)
    }

    /** SVG tool: options, the SVG part being edited (-1: a tap adds one), like the text tool. */
    var svgSpec by mutableStateOf(SvgSpec())
    var svgError by mutableStateOf<String?>(null)
    var svgTarget by mutableIntStateOf(-1)
        private set
    private var svgEdits = 0

    fun svgTap(px: Float, py: Float) {
        val (o, d) = renderer.ray(px, py)
        val i = selected
        val hit = Native.pickVolume(o[0], o[1], o[2], d[0], d[1], d[2])
        if (hit[0] == i && Native.getSvg(i, hit[1]).isNotEmpty()) { if (hit[1] != svgTarget) editSvg(hit[1]); return }
        val v0 = svgTarget
        svgError = runCatching {
            if (v0 >= 0) Native.moveText(i, v0, o[0], o[1], o[2], d[0], d[1], d[2]) // the open SVG moves to the tap
            else {
                val s = svgSpec
                if (s.path.isEmpty()) error("Choose an SVG file first")
                val v = Native.addSvg(i, s.path, s.floats(), s.type, o[0], o[1], o[2], d[0], d[1], d[2])
                svgSpec = SvgSpec.of(Native.getSvg(i, v)) // shows its real width
                svgTarget = v
                svgEdits = 1 // its creation was the undo step
            }
            reload(select = i)
        }.exceptionOrNull()?.message
    }

    fun editSvg(vol: Int) {
        val r = Native.getSvg(selected, vol)
        if (r.isEmpty()) return
        if (gizmo != GIZMO_SVG) showGizmo(GIZMO_SVG)
        svgSpec = SvgSpec.of(r)
        svgTarget = vol
        svgEdits = 0
        svgError = null
    }

    fun newSvg() { svgTarget = -1; svgError = null }

    fun updateSvgSpec(s: SvgSpec) {
        svgSpec = s
        val v = svgTarget
        if (v < 0) return
        val i = selected
        svgError = runCatching {
            Native.updateSvg(i, v, s.path, s.floats(), s.type, svgEdits++ == 0)
            reload(select = i)
        }.exceptionOrNull()?.message
    }

    /** Brim ears tool: radius for new ears (Orca's default until changed), the selected object's ears. */
    var brimRadius by mutableStateOf(0f)
    var brimError by mutableStateOf<String?>(null)
    var brimEarCount by mutableIntStateOf(0)
        private set

    private fun refreshEarsFor(i: Int) {
        val e = if (i >= 0) Native.brimEars(i) else FloatArray(0)
        brimEarCount = e.size / 4
        renderer.setBrimEars(e)
    }

    fun refreshEars() {
        val e = if (selected >= 0) Native.brimEars(selected) else FloatArray(0)
        brimEarCount = e.size / 4
        renderer.setBrimEars(e)
        redraw()
    }

    var flattenError by mutableStateOf<String?>(null)

    /** Lay on face's candidate faces drawn over the selected object, as Orca's gizmo. */
    suspend fun showFlattenPlanes() {
        val obj = selected
        val data = if (obj >= 0) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { Native.layOnFacePlanes(obj) } else null
        renderer.highlight = if (data == null || data.isEmpty()) null else obj to data
        redraw()
    }

    /** Lay on face: the tapped flat face goes onto the bed, one undo step, as Orca's click on a highlighted face. */
    fun flattenTap(px: Float, py: Float) {
        val i = selected
        val (o, d) = renderer.ray(px, py)
        if (!Native.layOnFace(i, o[0], o[1], o[2], d[0], d[1], d[2])) {
            flattenError = "No flat face there: tap a flat face of the selected object"
            return
        }
        flattenError = null
        val state = Native.getInstance(i)
        renderer.setState(i, state)
        pose = poseOf(state)
        changed()
        redraw()
    }

    /** Orca: a click on an ear selects it for deleting; elsewhere on the object it adds one. Here a tap on an ear removes it. */
    fun brimTap(px: Float, py: Float) {
        val i = selected
        val ears = Native.brimEars(i)
        val near = (0 until ears.size / 4).minByOrNull { k ->
            val s = renderer.project(floatArrayOf(ears[4 * k], ears[4 * k + 1], ears[4 * k + 2]))
            (s[0] - px) * (s[0] - px) + (s[1] - py) * (s[1] - py)
        }
        brimError = runCatching {
            val hitEar = near != null && renderer.project(floatArrayOf(ears[4 * near], ears[4 * near + 1], ears[4 * near + 2])).let { s ->
                // within the ear's drawn radius on screen, at least a finger's width
                val r = maxOf(48f, renderer.screenPerMm(floatArrayOf(ears[4 * near], ears[4 * near + 1], ears[4 * near + 2]), floatArrayOf(1f, 0f, 0f))
                    .let { kotlin.math.hypot(it[0], it[1]) } * ears[4 * near + 3])
                kotlin.math.hypot(s[0] - px, s[1] - py) < r
            }
            if (hitEar) Native.removeBrimEar(i, near!!)
            else {
                val (o, d) = renderer.ray(px, py)
                Native.addBrimEar(i, brimRadius, o[0], o[1], o[2], d[0], d[1], d[2])
            }
            changed()
            refreshEars()
        }.exceptionOrNull()?.message
    }

    /** Stops editing: the next tap adds new text. */
    fun newText() { textTarget = -1; textError = null }

    /** New options from the panel; an open text is rebuilt with them. */
    fun updateTextSpec(t: TextSpec) {
        textSpec = t
        val v = textTarget
        if (v < 0) return
        val i = selected
        textError = runCatching {
            Native.updateText(i, v, t.text, t.font, t.floats(), t.ints(), textEdits++ == 0)
            reload(select = i)
        }.exceptionOrNull()?.message
    }

    fun clearMeasure() {
        measureSnap = FloatArray(0)
        renderer.measureCorners = FloatArray(0)
        measureFeatures = emptyList()
        measureResult = null
        renderer.setMeasure(emptyList(), null)
        redraw()
    }

    /** Object whose displayed mesh is a simplify preview, or -1. */
    private var simplifyPreviewObject = -1

    fun showSimplifyPreview(i: Int, mesh: FloatArray) {
        if (i != selected || gizmo != GIZMO_SIMPLIFY) return // the user moved on while it was computing
        simplifyPreviewObject = i
        renderer.setMesh(i, mesh, preview = true)
        redraw()
    }

    /** Puts the real mesh back after a preview that was not applied. */
    fun endSimplifyPreview() {
        val i = simplifyPreviewObject
        simplifyPreviewObject = -1
        if (i in 0 until renderer.count()) { renderer.setMesh(i, Native.getMesh(i), preview = false); redraw() }
    }

    fun applySimplify() {
        val i = selected
        Native.simplifyApply(i)
        simplifyPreviewObject = -1
        endTool()
        reload(select = i)
    }

    /** Orca starts the plane level through the middle of the object. */
    fun resetCut() = setCut(renderer.gizmoCenter(), 0f, 0f, 0f)

    /** Cut mode: 0 planar, 1 tongue and groove (dovetail), whose gizmo also turns and slides the plane in itself. */
    var cutMode by mutableIntStateOf(0)
        private set

    /** Dovetail: [grooveAngle] > 0 also lets the plane slide along its Y (Orca shows that grabber only then). */
    fun setCutMode(mode: Int, grooveAngle: Float) {
        cutMode = mode
        renderer.cutDovetail = if (mode != 1) 0 else if (grooveAngle > 0f) 2 else 1
        redraw()
    }

    /** Cut connectors (world points on the plane) and their settings, as Orca's connectors editing. */
    val cutConnectors = androidx.compose.runtime.mutableStateListOf<FloatArray>()
    var connector by mutableStateOf(ConnectorSpec())
    var cutError by mutableStateOf<String?>(null)
    var editingConnectors by mutableStateOf(false)

    private fun showConnectors() {
        val r = connector.size / 2
        renderer.cutConnectors = cutConnectors.flatMap { listOf(it[0], it[1], it[2], r) }.toFloatArray()
        redraw()
    }

    fun updateConnector(c: ConnectorSpec) { connector = c; showConnectors() }

    /** Orca's default groove depth: half the gizmo's mean size, at least 1 mm. */
    fun defaultGrooveDepth(): Float {
        val s = if (selected >= 0) renderer.state(selected) else return 1f
        // shortcut: Orca sizes it from the on-screen grabber (zoom-dependent); here from the bounding box, its older formula.
        return maxOf(1f, 0.5f * ((s[19] - s[16]) + (s[20] - s[17]) + (s[21] - s[18])) / 30f)
    }

    /** Connectors editing: a tap on a connector removes it, a tap on the cut face adds one there. */
    fun cutTap(px: Float, py: Float) {
        val c = cutCenter ?: return
        val reach = maxOf(48f, connector.size * 4f)
        val near = cutConnectors.indexOfFirst { p -> renderer.project(p).let { kotlin.math.hypot(it[0] - px, it[1] - py) } < reach }
        if (near >= 0) { cutConnectors.removeAt(near); cutError = null; showConnectors(); return }
        val (o, d) = renderer.ray(px, py)
        val p = Native.cutPlanePoint(selected, c[0], c[1], c[2], cutRx, cutRy, cutRz, o[0], o[1], o[2], d[0], d[1], d[2])
        if (p.size < 3) { cutError = "Tap the cut face inside the object to add a connector"; return }
        cutError = null
        cutConnectors.add(p)
        showConnectors()
    }

    fun setCut(center: FloatArray?, rx: Float, ry: Float, rz: Float = cutRz) {
        // shortcut: Orca keeps the plane fixed while connectors exist; here moving the plane drops them.
        if (center?.contentEquals(cutCenter) != true || rx != cutRx || ry != cutRy || rz != cutRz) cutConnectors.clear()
        showConnectors()
        cutCenter = center
        cutRx = rx
        cutRy = ry
        cutRz = rz
        val m = Transform.matrix(rx, ry, rz)
        // Centre, then the rotation's columns: normal (Z), the plane's X and Y.
        renderer.cutPlane = center?.let { floatArrayOf(it[0], it[1], it[2], m[2], m[5], m[8], m[0], m[3], m[6], m[1], m[4], m[7]) }
        redraw()
    }

    /** Performs the cut with Native.CUT_* [flags]; the pieces are selected one by one in the list, the first here. */
    fun cut(flags: Int, groove: FloatArray = FloatArray(0)) {
        val c = cutCenter ?: return
        if (selected < 0) return
        val k = connector
        val n = Native.cutObject(selected, c[0], c[1], c[2], cutRx, cutRy, cutRz, flags,
            if (groove.isEmpty()) cutConnectors.flatMap { it.asList() }.toFloatArray() else FloatArray(0),
            floatArrayOf(k.size, k.depth, k.sizeTolerance, k.depthTolerance, k.angle), intArrayOf(k.type, k.style, k.shape), groove)
        cutConnectors.clear()
        showConnectors()
        endTool()
        reload(select = Native.objectCount() - n)
        // Orca leaves the pieces where the object was (its arrange after a cut is disabled), so they can overlap.
        if (n > 1) notice = "Cut into $n objects. They stay where the object was and may overlap: Arrange spreads them out."
    }

    /** A one-off message for the status bubble (MainActivity shows it, then clears it). */
    var notice by mutableStateOf("")
    private var lastPoseEdit = 0L

    /** A pose gesture is under way: its later edits take no snapshot, so they don't change the model generation. */
    val posing get() = android.os.SystemClock.uptimeMillis() - lastPoseEdit <= 500
    private var lastPoseObject = -1

    fun changed() {
        revision++
        val (u, r) = Native.undoState().split('\t')
        undoSteps = u.toInt() to r.toInt()
    }

    /** Orca's Undo / Redo; keeps the selection when the object still exists. */
    fun undo(redo: Boolean = false) {
        val g = group
        val primary = selected
        if (!Native.undo(redo)) return
        reload(select = primary)
        // The group stays selected when its objects are all still there, as in Orca.
        if (g.isNotEmpty() && g.all { it < objectCount }) selectGroup(g, primary)
    }

    /** Re-reads the prime towers (several filaments) for the 3D view: the current plate's can be dragged. */
    fun refreshWipeTower() {
        val all = Native.wipeTowers().toList().chunked(6)
        val current = currentPlate
        renderer.wipeTower = all.firstOrNull { it[0].toInt() == current }?.drop(1)?.toFloatArray()
        renderer.otherWipeTowers = all.filter { it[0].toInt() != current }.map { it.drop(1).toFloatArray() }
        redraw()
    }

    /** Orca's prime tower drag, ended at world (x, y): the slice is out of date. */
    fun moveWipeTower(x: Float, y: Float) {
        Native.setWipeTower(x, y)
        refreshWipeTower() // kept on the bed by the native side
        changed()
    }

    /** Rebuilds the scene from the native model (after load, delete, duplicate). */
    fun reload(select: Int = -1) {
        renderer.clear()
        val n = Native.objectCount()
        for (i in 0 until n) renderer.add(Native.getMesh(i), Native.getVolumeOverlay(i), Native.getInstance(i))
        objectCount = n
        refreshBed() // loads and arrange may change the plates
        changed()
        select(if (select in 0 until n) select else -1)
        if (select < 0) renderer.fitView()
        redraw()
    }

    /** Number of plates and the current one (Orca slices the current plate). */
    var plateCount by mutableIntStateOf(1)
        private set
    var currentPlate by mutableIntStateOf(0)
        private set

    /** Takes the plates from the native side (bed size from the selected printer); frames them when empty. */
    fun refreshBed() {
        val p = Native.plates()
        plateCount = p[0].toInt()
        currentPlate = p[1].toInt()
        renderer.setPlates(List(plateCount) { i -> p.copyOfRange(2 + 4 * i, 6 + 4 * i) }, currentPlate)
        val bed = Native.bed()
        renderer.bedTexture = Native.bedTexture()
        // The excluded area's triangles, relative to the bed's corner, so the renderer can lay them on every plate.
        renderer.excludeArea = bed.copyOfRange(5, bed.size).also { a -> for (k in a.indices) a[k] -= bed[k % 2] }
        if (objectCount == 0) renderer.fitView()
        redraw()
    }

    /** Makes [plate] current and frames it; G-code of another plate is no longer the one to send. */
    fun selectPlate(plate: Int, frame: Boolean = true) {
        if (plate == currentPlate) return
        Native.selectPlate(plate)
        refreshBed()
        if (frame) frameCurrentPlate()
        plateSwitches++
        revision++
    }

    fun addPlate() {
        Native.addPlate()
        refreshBed()
        frameCurrentPlate()
        revision++
    }

    fun duplicatePlate(plate: Int) {
        Native.duplicatePlate(plate)
        reload()
    }

    fun deletePlate(plate: Int) {
        Native.deletePlate(plate)
        reload()
        frameCurrentPlate()
    }

    private fun frameCurrentPlate() {
        renderer.fitPlate()
        redraw()
    }

    /** Long press: adds [i] to the selection, or takes it away when it is selected. */
    fun toggleInGroup(i: Int) {
        if (selected < 0) return select(i)
        val m = members
        val next = if (i in m) m - i else m + i
        when (next.size) {
            0 -> select(-1)
            1 -> select(next.first())
            else -> selectGroup(next, if (i in next) i else next.last())
        }
    }

    /** Selects [objs] together, [primary] the one the single-object panels show. */
    fun selectGroup(objs: Set<Int>, primary: Int = objs.last()) {
        if (objs.size < 2) return select(objs.firstOrNull() ?: -1)
        // Only the transform tools work on a group, as Orca greys the others out.
        if (gizmo != GIZMO_MOVE && gizmo != GIZMO_ROTATE && gizmo != GIZMO_SCALE) showGizmo(GIZMO_MOVE)
        select(primary, keepGroup = true)
        group = objs
        renderer.group = objs
        redraw()
    }

    /** Each group member's transform now (column-major 4x4): the start of a group gesture. */
    fun groupMatrices(): Map<Int, FloatArray> = group.associateWith { renderer.state(it).copyOf(16) }

    /**
     * Puts world transform [world] on top of each member's start transform ([starts]): Orca's gizmos on a
     * multi-selection, one undo step per gesture. The native side drops each object onto the bed unless [allowSink].
     */
    fun applyGroup(starts: Map<Int, FloatArray>, world: FloatArray, allowSink: Boolean = false) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPoseEdit > 500 || lastPoseObject != GROUP_EDIT) Native.snapshot()
        lastPoseEdit = now
        lastPoseObject = GROUP_EDIT
        val m = FloatArray(16)
        for ((i, m0) in starts) {
            android.opengl.Matrix.multiplyMM(m, 0, world, 0, m0, 0)
            val state = runCatching { Native.setInstanceMatrix(i, m, allowSink) }.getOrNull() ?: continue
            renderer.setState(i, state)
            if (i == selected) pose = poseOf(state)
        }
        changed()
        redraw()
    }

    /** Runs [block]'s native edits as one undo step. */
    private inline fun batch(block: () -> Unit) {
        Native.batch(true)
        try { block() } finally { Native.batch(false) }
    }

    /** Group actions (Orca's right-click menu on a multi-selection). */
    fun deleteGroup() {
        val m = members
        batch { m.sortedDescending().forEach { Native.deleteObject(it) } }
        reload()
    }

    fun cloneGroup() {
        val m = members
        val first = Native.objectCount()
        batch { m.forEach { Native.cloneObject(it, 1) } }
        reload()
        selectGroup((first until Native.objectCount()).toSet())
    }

    fun assembleGroup(): String? = runCatching { reload(select = Native.assemble(members.toIntArray())) }.exceptionOrNull()?.message

    fun arrangeGroup(): String {
        val m = members
        val misfits = Native.arrangeObjects(m.toIntArray())
        reload()
        selectGroup(m)
        return if (misfits > 0) "$misfits object(s) did not fit on the plate" else "Arranged"
    }

    fun orientGroup() {
        val m = members
        batch { m.forEach { Native.orient(it) } }
        reload()
        selectGroup(m)
    }

    /** Orca mirrors a group about the group's centre: each object mirrored, then moved to its mirrored place. */
    fun mirrorGroup(axis: Int) {
        val m = members
        val c = renderer.gizmoCenter() ?: return
        batch {
            for (i in m) {
                val before = renderer.state(i)
                val target = c[axis] * 2 - (before[16 + axis] + before[19 + axis]) / 2
                Native.mirrorObject(i, axis)
                if (axis == 2) continue // dropped onto the bed anyway
                val st = Native.getInstance(i)
                val shift = target - (st[16 + axis] + st[19 + axis]) / 2
                val p = poseOf(st)
                Native.setInstance(i, if (axis == 0) p.x + shift else p.x, if (axis == 1) p.y + shift else p.y, p.z,
                    p.rx, p.ry, p.rz, p.sx, p.sy, p.sz, false)
            }
        }
        reload()
        selectGroup(m)
    }

    fun select(i: Int, keepGroup: Boolean = false) {
        if (!keepGroup && group.isNotEmpty()) { group = emptySet(); renderer.group = emptySet() }
        // Picking an object on another plate makes that plate current, as in Orca.
        if (i >= 0) Native.objectPlate(i).let { p -> if (p >= 0 && p != currentPlate) selectPlate(p, frame = false) }
        if (i != selected) { endSimplifyPreview(); textTarget = -1; svgTarget = -1 }
        if (gizmo == GIZMO_BRIM) refreshEarsFor(i)
        // Deselecting ends the tool: the next selection starts with Move, as in Orca.
        if (i < 0 && gizmo != GIZMO_MOVE) showGizmo(GIZMO_MOVE)
        selected = i
        renderer.selected = i
        pose = if (i >= 0) poseOf(renderer.state(i)) else null
        if (gizmo == GIZMO_CUT) resetCut()
        redraw()
    }

    /**
     * Applies a pose to the selected object; the native side drops it onto the bed.
     * [allowSink] (Z-arrow drags only) lets it sink partly below the bed, like Orca; any other edit puts it back on the bed.
     */
    fun applyPose(p: Pose, allowSink: Boolean = false) {
        val i = selected
        if (i < 0) return
        // One undo step per drag, held key or burst of field edits, like Orca's one snapshot per gizmo drag.
        // shortcut: gestures are told apart by a 0.5 s pause; pass explicit gesture start/end if that splits or merges steps.
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastPoseEdit > 500 || i != lastPoseObject) Native.snapshot()
        lastPoseEdit = now
        lastPoseObject = i
        val state = Native.setInstance(i, p.x, p.y, p.z, p.rx, p.ry, p.rz, p.sx, p.sy, p.sz, allowSink)
        renderer.setState(i, state)
        // Keep the caller's angles: re-deriving Euler angles from the matrix can flip between equivalent forms.
        pose = p.copy(x = state[22], y = state[23], z = state[24])
        changed()
        redraw()
    }

    /** Orca's "Scale to fit" on the selected object (one undo step). */
    fun scaleToFit() {
        val i = selected
        if (i < 0) return
        Native.snapshot()
        val state = Native.scaleToFit(i) ?: return
        renderer.setState(i, state)
        pose = poseOf(state)
        changed()
        redraw()
    }

    fun rename(i: Int, name: String) {
        Native.renameObject(i, name)
        changed()
    }

    fun deleteSelected() {
        if (selected < 0) return
        Native.deleteObject(selected)
        reload()
    }

    fun mirrorSelected(axis: Int) {
        if (selected < 0) return
        Native.mirrorObject(selected, axis)
        reload(select = selected)
    }

    /** Orca's Split: returns a message when nothing was split. */
    fun splitSelected(toParts: Boolean): String? {
        if (selected < 0) return null
        val n = runCatching { if (toParts) Native.splitToParts(selected) else Native.splitToObjects(selected) }
            .getOrElse { return it.message }
        if (n <= 1) return "The selected object couldn't be split."
        reload(select = if (toParts) selected else -1)
        return null
    }

    fun changeInstances(add: Boolean) {
        if (selected < 0) return
        Native.changeInstances(selected, add)
        reload(select = selected)
    }

    fun centerSelected() {
        if (selected < 0) return
        Native.centerObject(selected)
        reload(select = selected)
    }

    fun convertSelected(fromMeter: Boolean) {
        if (selected < 0) return
        reload(select = Native.convertUnits(selected, fromMeter))
    }

    /** Orca's Clone: [count] copies as new objects, each in a free spot; the last copy ends selected. */
    fun cloneSelected(count: Int) {
        if (selected < 0 || count < 1) return
        reload(select = Native.cloneObject(selected, count))
    }

    /** Orca's Set number of instances. */
    fun setInstances(count: Int) {
        if (selected < 0 || count < 1) return
        Native.setInstances(selected, count)
        reload(select = selected)
    }

    /** Orca's Printable toggle; unprintable objects are drawn grey and left out of the slice. */
    fun setPrintable(printable: Boolean) {
        if (selected < 0) return
        Native.setPrintable(selected, printable)
        reload(select = selected)
    }

    fun duplicateSelected() {
        if (selected < 0) return
        reload(select = Native.duplicateObject(selected))
    }

    private fun poseOf(s: FloatArray) = Pose(s[22], s[23], s[24], s[25], s[26], s[27], s[28], s[29], s[30])
}

/** lastPoseObject of a group gesture. */
private const val GROUP_EDIT = -2

const val GIZMO_MOVE = 0
const val GIZMO_ROTATE = 1
const val GIZMO_SCALE = 2
const val GIZMO_CUT = 3

/**
 * Orca's connector settings (GLGizmoCut3D): type Plug/Dowel/Snap, style Prism/Frustum, shape Triangle/Square/Hexagon/
 * Circle (CutConnector* enums), size (diameter) and depth in mm, their tolerances, rotation in degrees. Defaults are Orca's.
 */
data class ConnectorSpec(
    val type: Int = 0, val style: Int = 0, val shape: Int = 3, val size: Float = 2.5f, val depth: Float = 3f,
    val sizeTolerance: Float = 0f, val depthTolerance: Float = 0.1f, val angle: Float = 0f,
)
const val GIZMO_MEASURE = 4
const val GIZMO_SIMPLIFY = 5
const val GIZMO_BOOLEAN = 6
const val GIZMO_TEXT = 7
const val GIZMO_SVG = 8
const val GIZMO_BRIM = 9
const val GIZMO_FLATTEN = 10
/** Orca's Variable layer height (a main toolbar mode there, not a gizmo): no handles on the model. */
const val GIZMO_LAYERS = 11
/** Orca's painting gizmos: support, seam and fuzzy skin painting (Native.paint* type = gizmo - GIZMO_SUPPORT). */
const val GIZMO_SUPPORT = 12
const val GIZMO_SEAM = 13
const val GIZMO_FUZZY = 14
/** Orca's colour painting (GLGizmoMmuSegmentation): brush state = filament number. */
const val GIZMO_COLOR = 15
fun isPaintGizmo(g: Int) = g in GIZMO_SUPPORT..GIZMO_COLOR

/** Orca's emboss style as the text tool edits it; defaults are Orca's (10 mm text, 1 mm deep, a part, centred). */
data class TextSpec(val text: String = "Text", val font: String = defaultFont(), val size: Float = 10f, val depth: Float = 1f,
                    val boldness: Float = 0f, val skew: Float = 0f, val angle: Float = 0f, val charGap: Int = 0,
                    val lineGap: Int = 0, val align: Int = 1, val type: Int = 0) {
    fun floats() = floatArrayOf(size, depth, boldness, skew, angle)
    fun ints() = intArrayOf(charGap, lineGap, align, type)

    companion object {
        /** From Native.getText. */
        fun of(r: Array<String>): TextSpec {
            val v = r[2].split('\t')
            return TextSpec(r[0], r[1], v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toFloat(), v[4].toFloat(),
                v[5].toInt(), v[6].toInt(), v[7].toInt(), v[8].toInt())
        }
    }
}

/** TrueType fonts the system ships (Orca lists the OS fonts too). */
fun systemFonts(): List<java.io.File> =
    java.io.File("/system/fonts").listFiles { f -> f.name.endsWith(".ttf", true) || f.name.endsWith(".otf", true) }
        ?.sortedBy { it.name }.orEmpty()

fun defaultFont(): String = systemFonts().let { fonts ->
    (fonts.firstOrNull { it.name == "Roboto-Regular.ttf" } ?: fonts.firstOrNull { it.name.startsWith("Roboto") } ?: fonts.firstOrNull())
        ?.path ?: "/system/fonts/Roboto-Regular.ttf"
}

/** Orca's SVG tool options: width 0 means the file's own size; Orca's default depth is 10 mm. */
data class SvgSpec(val path: String = "", val width: Float = 0f, val depth: Float = 10f, val angle: Float = 0f, val type: Int = 0) {
    fun floats() = floatArrayOf(width, depth, angle)

    companion object {
        fun of(r: Array<String>): SvgSpec {
            val v = r[1].split('\t')
            return SvgSpec(r[0], v[0].toFloat(), v[1].toFloat(), v[2].toFloat(), v[3].toInt())
        }
    }
}
