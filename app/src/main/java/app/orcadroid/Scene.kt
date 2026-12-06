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
    /** Pose of the selected object, or null. */
    var pose by mutableStateOf<Pose?>(null)
        private set
    var objectCount by mutableIntStateOf(0)
        private set
    /** Bumped on every change to what would be sliced; G-code from an older revision is stale. */
    var revision by mutableIntStateOf(0)
        private set

    /** Steps available on the undo and redo stacks. */
    var undoSteps by mutableStateOf(0 to 0)
        private set

    /** Orca's transform gizmo shown on the selection: GIZMO_MOVE, GIZMO_ROTATE or GIZMO_SCALE (keys M, R, S). */
    var gizmo by mutableIntStateOf(GIZMO_MOVE)
        private set

    fun showGizmo(g: Int) {
        endSimplifyPreview()
        gizmo = g
        renderer.gizmo = g
        if (g == GIZMO_CUT) resetCut() else renderer.cutPlane = null
        clearMeasure()
        redraw()
    }

    /** Cut plane: a point on it (world mm) and its tilt about X and Y (radians), as Orca's cut gizmo. */
    var cutCenter by mutableStateOf<FloatArray?>(null)
        private set
    var cutRx by mutableStateOf(0f)
        private set
    var cutRy by mutableStateOf(0f)
        private set

    /** Measure tool: the selected features (up to two, Native.measureFeature floats) and their measurement. */
    var measureFeatures by mutableStateOf<List<FloatArray>>(emptyList())
        private set
    var measureResult by mutableStateOf<FloatArray?>(null)
        private set

    /** Orca's measure selection: the first tap picks feature 1, the second feature 2, a third starts over. */
    fun measureTap(px: Float, py: Float) {
        val (o, d) = renderer.ray(px, py)
        val f = Native.measureFeature(o[0], o[1], o[2], d[0], d[1], d[2])
        if (f.isEmpty()) return
        measureFeatures = if (measureFeatures.size >= 2) listOf(f) else measureFeatures + listOf(f)
        measureResult = if (measureFeatures.size == 2) Native.measure(measureFeatures[0], measureFeatures[1]) else null
        renderer.setMeasure(measureFeatures, measureResult)
        redraw()
    }

    /** Text tool settings (TextPanel edits them); a tap on the object adds the text there. */
    var textSpec by mutableStateOf(TextSpec())
    var textError by mutableStateOf<String?>(null)

    fun textTap(px: Float, py: Float) {
        val (o, d) = renderer.ray(px, py)
        val i = selected
        val t = textSpec
        textError = runCatching {
            Native.addText(i, t.text, t.font, t.size, t.depth, t.type, o[0], o[1], o[2], d[0], d[1], d[2])
            reload(select = i)
        }.exceptionOrNull()?.message
    }

    fun clearMeasure() {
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
        renderer.setMesh(i, mesh)
        redraw()
    }

    /** Puts the real mesh back after a preview that was not applied. */
    fun endSimplifyPreview() {
        val i = simplifyPreviewObject
        simplifyPreviewObject = -1
        if (i in 0 until renderer.count()) { renderer.setMesh(i, Native.getMesh(i)); redraw() }
    }

    fun applySimplify() {
        val i = selected
        Native.simplifyApply(i)
        simplifyPreviewObject = -1
        showGizmo(GIZMO_MOVE)
        reload(select = i)
    }

    /** Orca starts the plane level through the middle of the object. */
    fun resetCut() = setCut(renderer.gizmoCenter(), 0f, 0f)

    fun setCut(center: FloatArray?, rx: Float, ry: Float) {
        cutCenter = center
        cutRx = rx
        cutRy = ry
        val m = Transform.matrix(rx, ry, 0f)
        renderer.cutPlane = center?.let { floatArrayOf(it[0], it[1], it[2], m[2], m[5], m[8]) }
        redraw()
    }

    /** Performs the cut with Native.CUT_* [flags]; the pieces are selected one by one in the list, the first here. */
    fun cut(flags: Int) {
        val c = cutCenter ?: return
        if (selected < 0) return
        val n = Native.cutObject(selected, c[0], c[1], c[2], cutRx, cutRy, flags)
        showGizmo(GIZMO_MOVE)
        reload(select = Native.objectCount() - n)
    }
    private var lastPoseEdit = 0L
    private var lastPoseObject = -1

    fun changed() {
        revision++
        val (u, r) = Native.undoState().split('\t')
        undoSteps = u.toInt() to r.toInt()
    }

    /** Orca's Undo / Redo; keeps the selection when the object still exists. */
    fun undo(redo: Boolean = false) {
        if (Native.undo(redo)) reload(select = selected)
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
        if (objectCount == 0) renderer.fitView()
        redraw()
    }

    /** Makes [plate] current and frames it; G-code of another plate is no longer the one to send. */
    fun selectPlate(plate: Int, frame: Boolean = true) {
        if (plate == currentPlate) return
        Native.selectPlate(plate)
        refreshBed()
        if (frame) frameCurrentPlate()
        revision++
    }

    fun addPlate() {
        Native.addPlate()
        refreshBed()
        frameCurrentPlate()
        revision++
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

    fun select(i: Int) {
        // Picking an object on another plate makes that plate current, as in Orca.
        if (i >= 0) Native.objectPlate(i).let { p -> if (p >= 0 && p != currentPlate) selectPlate(p, frame = false) }
        if (i != selected) endSimplifyPreview()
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

    fun rename(i: Int, name: String) {
        Native.renameObject(i, name)
        changed()
    }

    fun deleteSelected() {
        if (selected < 0) return
        Native.deleteObject(selected)
        reload()
    }

    fun duplicateSelected() {
        if (selected < 0) return
        reload(select = Native.duplicateObject(selected))
    }

    private fun poseOf(s: FloatArray) = Pose(s[22], s[23], s[24], s[25], s[26], s[27], s[28], s[29], s[30])
}

const val GIZMO_MOVE = 0
const val GIZMO_ROTATE = 1
const val GIZMO_SCALE = 2
const val GIZMO_CUT = 3
const val GIZMO_MEASURE = 4
const val GIZMO_SIMPLIFY = 5
const val GIZMO_BOOLEAN = 6
const val GIZMO_TEXT = 7

/** Orca's emboss style, reduced to what the text tool offers: Orca's defaults are 10 mm text, 1 mm deep, a part. */
data class TextSpec(val text: String = "Text", val font: String = defaultFont(), val size: Float = 10f, val depth: Float = 1f,
                    val type: Int = 0)

/** TrueType fonts the system ships (Orca lists the OS fonts too). */
fun systemFonts(): List<java.io.File> =
    java.io.File("/system/fonts").listFiles { f -> f.name.endsWith(".ttf", true) || f.name.endsWith(".otf", true) }
        ?.sortedBy { it.name }.orEmpty()

fun defaultFont(): String = systemFonts().let { fonts ->
    (fonts.firstOrNull { it.name == "Roboto-Regular.ttf" } ?: fonts.firstOrNull { it.name.startsWith("Roboto") } ?: fonts.firstOrNull())
        ?.path ?: "/system/fonts/Roboto-Regular.ttf"
}
