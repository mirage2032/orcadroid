package app.orcadroid

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.sin

/**
 * GLES 3 viewer, Z-up world in millimetres: the objects through Orca's GL layer (Native.prepareRender), the plate grid,
 * gizmos, tool overlays and mesh previews drawn here with Orca's shaders, and the G-code preview (libvgcode).
 * Scene data is set from the UI thread; GL objects are only touched on the GL thread.
 */
class ModelRenderer : GLSurfaceView.Renderer {
    /**
     * One of Orca's shaders, as its GLShadersManager loaded it (Native.shaderProgram), its uniforms set by name as
     * GLShaderProgram::set_uniform does. Matrices as Orca's: view_model_matrix, projection_matrix, view_normal_matrix
     * and volume_world_matrix (unused ones are skipped by GL).
     */
    private class OrcaShader(val id: Int) {
        private val locations = HashMap<String, Int>()
        private fun loc(name: String) = locations.getOrPut(name) { glGetUniformLocation(id, name) }
        fun set(name: String, v: Boolean) = glUniform1i(loc(name), if (v) 1 else 0)
        fun set(name: String, v: Int) = glUniform1i(loc(name), v)
        fun set(name: String, vararg v: Float) = when (v.size) {
            1 -> glUniform1f(loc(name), v[0]); 2 -> glUniform2fv(loc(name), 1, v, 0)
            3 -> glUniform3fv(loc(name), 1, v, 0); else -> glUniform4fv(loc(name), 1, v, 0)
        }
        fun mat(name: String, m: FloatArray) = glUniformMatrix4fv(loc(name), 1, false, m, 0)
        fun color(r: Float, g: Float, b: Float, a: Float = 1f) = glUniform4f(loc("uniform_color"), r, g, b, a)
        fun use(projection: FloatArray) { glUseProgram(id); glUniformMatrix4fv(loc("projection_matrix"), 1, false, projection, 0) }
        fun model(view: FloatArray, world: FloatArray) {
            val vm = FloatArray(16).also { Matrix.multiplyMM(it, 0, view, 0, world, 0) }
            glUniformMatrix4fv(loc("view_model_matrix"), 1, false, vm, 0)
            glUniformMatrix4fv(loc("volume_world_matrix"), 1, false, world, 0)
            // Normals: the inverse transpose of view_model's 3x3, as Orca computes view_normal_matrix.
            val inv = FloatArray(16)
            val n = if (Matrix.invertM(inv, 0, vm, 0)) FloatArray(9) { k -> inv[(k % 3) * 4 + k / 3] } else FloatArray(9) { k -> vm[(k / 3) * 4 + k % 3] }
            glUniformMatrix3fv(loc("view_normal_matrix"), 1, false, n, 0)
        }
    }
    private lateinit var gouraud: OrcaShader
    private lateinit var gouraudLight: OrcaShader
    private lateinit var flat: OrcaShader
    private lateinit var printbed: OrcaShader
    private lateinit var thumbnail: OrcaShader

    /** [pending]: part triangles (6 floats/vertex); [pendingOverlay]: modifiers etc., 10 floats/vertex with RGBA. */
    private class Obj(var pending: FloatArray?, var pendingOverlay: FloatArray?, val state: FloatArray) {
        /** Shows a mesh the model does not have (simplify preview): drawn here, not by Orca's GLVolumes. */
        var preview = false
        var vbo = 0
        var vertexCount = 0
        var overlayVbo = 0
        var overlayCount = 0
    }

    private val lock = Any()
    private val objs = ArrayList<Obj>()
    private val vbosToDelete = ArrayList<Int>()
    @Volatile var selected = -1
    /** Each object's filament colour (RGB), for its thumbnail. */
    @Volatile var objectColors: List<FloatArray> = emptyList()
    /** Orca's multi-selection: all selected objects when more than one, else empty. */
    @Volatile var group: Set<Int> = emptySet()
    private var previews = BooleanArray(0)
    /** Set once the app's resources (Orca's shaders among them) are unpacked: nothing is drawn before. */
    @Volatile var resourcesReady = false
    private var shadersLoaded = false
    /** The grabber being dragged, drawn highlighted (the others hidden where Orca hides them); -1 for none. What axisAt
     *  returned: the axis (0..2) for move and rotate, an index in grabbers() for scale, a CUT_* handle for cut. */
    @Volatile var activeHandle = -1
    /** Which of Orca's gizmos the selection shows: GIZMO_MOVE, GIZMO_ROTATE or GIZMO_SCALE. */
    @Volatile var gizmo = GIZMO_MOVE
    /** Cut gizmo plane: point x, y, z, unit normal, then the plane's own X and Y axes; null when the cut gizmo is off. */
    @Volatile var cutPlane: FloatArray? = null
    /** Measure tool: corners of the face touched last (x y z each), ringed so a finger can aim at them. */
    @Volatile var measureCorners = FloatArray(0)
    /** Measure tool: the feature a long-press would pick, drawn in yellow while aiming. */
    @Volatile var measureHover: FloatArray? = null
    /** On-screen radius of those rings, in pixels. */
    @Volatile var markerPx = 30f
    /** Pixels per dp (the screen's density): Orca's gizmo sizes are in desktop pixels, here in dp. */
    @Volatile var dp = 1f
    /** The cut gizmo's dovetail grabbers: 0 none (planar cut), 1 turn about the normal and slide along X, 2 also along Y. */
    @Volatile var cutDovetail = 0
    /** While a rotate ring is dragged: how far it has turned (radians), which moves its grabber round, as in Orca. */
    @Volatile var gizmoAngle = 0f
    /** The angle dial a rotation drag shows (Orca's scale, snap marks and reference radius); null when none. */
    @Volatile var dial: Dial? = null
    /** Dovetail preview drawn in place of the selected object: (triangles, upper half's float count), see Native.groovePreview. */
    @Volatile var cutShape: Pair<FloatBuffer, Int>? = null
    // Cut connectors: world x, y, z, radius each, drawn as rings on the cut plane.
    @Volatile var cutConnectors = FloatArray(0)
    // Measure tool: selected features, their measurement, and the plane highlight's buffer (rebuilt on change).
    private var measureFeatures: List<FloatArray> = emptyList()
    private var measureResult: FloatArray? = null
    private var measurePlaneData: List<FloatArray> = emptyList()
    private var measurePlaneVbos: List<Pair<Int, Int>> = emptyList()
    private var measureDirty = false

    // Brim ears of the selected object (world x, y, z, radius each), drawn in the brim ears tool.
    @Volatile private var brimEars = FloatArray(0)
    fun setBrimEars(e: FloatArray) { brimEars = e }

    fun setMeasure(features: List<FloatArray>, result: FloatArray?) = synchronized(lock) {
        measureFeatures = features
        measureResult = result
        // Plane triangles follow the 12 feature floats and a count; x y z per vertex, given a constant normal here.
        measurePlaneData = features.map { f ->
            if (f.size <= 12) FloatArray(0) else {
                val tri = f.copyOfRange(13, 13 + f[12].toInt())
                FloatArray(tri.size * 2) { i -> if (i % 6 < 3) tri[i / 6 * 3 + i % 6] else if (i % 6 == 5) 1f else 0f }
            }
        }
        measureDirty = true
    }

    // Orbit camera around [target]; mutated on the UI thread under [lock].
    var yaw = -60f
    var pitch = 35f
    var distance = 380f
    val target = floatArrayOf(100f, 100f, 0f)
    /** Printable area: min x, min y, max x, max y (mm). */
    private var bed = floatArrayOf(0f, 0f, 200f, 200f)
    private var bedDirty = true
    private var width = 1
    private var height = 1
    private var sized = false // until the surface reports its size, fitView() is redone on resize
    private var refitOnResize = false

    private var program = 0
    private var bedVbo = 0
    private var bedLineVertices = 0
    private var currentPlateVertices = 0 // the grid VBO starts with the current plate's lines
    /** The bed's excluded area (Orca's bed_exclude_area) as x,y triangles from the bed's corner, drawn on every plate. */
    var excludeArea = FloatArray(0)
        set(v) = synchronized(lock) { field = v; bedDirty = true }
    private var excludeVbo = 0
    private var excludeVertices = 0
    private var currentExcludeVertices = 0
    /** Every plate's area (min x, min y, max x, max y) and the current plate's index. */
    private var plates = listOf(floatArrayOf(0f, 0f, 200f, 200f))
    private var currentPlate = 0
    private var ringVbo = 0
    private var ringVertices = 0
    private var cubeVbo = 0
    private var sphereVbo = 0
    private var sphereVertices = 0
    private var coneVbo = 0
    private var coneVertices = 0
    private var cubeVertices = 0
    private var overlays: List<Pair<Int, Int>> = emptyList()

    fun clear() = synchronized(lock) {
        objs.forEach { o -> listOf(o.vbo, o.overlayVbo).filter { it != 0 }.forEach { vbosToDelete += it } }
        objs.clear()
    }

    /** Re-reads object i's mesh when the GL context was lost and its buffer with it (called on the GL thread). */
    var meshSource: ((Int) -> FloatArray)? = null
    var overlaySource: ((Int) -> FloatArray)? = null

    /** Camera direction in degrees: yaw 0 looks from +X, -90 from the front (-Y); pitch 89 from the top. */
    fun setView(yawDeg: Float, pitchDeg: Float) = synchronized(lock) { yaw = yawDeg; pitch = pitchDeg }

    fun add(mesh: FloatArray, overlay: FloatArray, state: FloatArray) = synchronized(lock) { objs += Obj(mesh, overlay, state.copyOf()) }

    /** Replaces object i's displayed mesh (6 floats per vertex): a [preview] (simplify), or the model's again. */
    fun setMesh(i: Int, mesh: FloatArray, preview: Boolean) = synchronized(lock) {
        objs.getOrNull(i)?.let { o -> if (o.vbo > 0) vbosToDelete += o.vbo; o.vbo = 0; o.pending = mesh; o.preview = preview }
    }

    fun setState(i: Int, state: FloatArray) = synchronized(lock) { state.copyInto(objs[i].state) }

    fun state(i: Int): FloatArray = synchronized(lock) { objs[i].state.copyOf() }

    /** Screen position (pixels) of a world point. */
    fun project(p: FloatArray): FloatArray {
        val v = FloatArray(4)
        Matrix.multiplyMV(v, 0, viewProj(), 0, floatArrayOf(p[0], p[1], p[2], 1f), 0)
        return floatArrayOf((v[0] / v[3] + 1f) / 2f * width, (1f - v[1] / v[3]) / 2f * height)
    }

    /** Pixels per millimetre along world [dir] at world point [p]. */
    fun screenPerMm(p: FloatArray, dir: FloatArray): FloatArray {
        val a = project(p)
        val b = project(floatArrayOf(p[0] + dir[0], p[1] + dir[1], p[2] + dir[2]))
        return floatArrayOf(b[0] - a[0], b[1] - a[1])
    }

    /** Centre of the selected object's bounding box, where the move gizmo sits; null without selection. */
    fun gizmoCenter(): FloatArray? = groupBox()?.let { b -> floatArrayOf((b[0] + b[3]) / 2, (b[1] + b[4]) / 2, (b[2] + b[5]) / 2) }

    /** Bounding box (min xyz, max xyz) of the selection: the group's together, or the selected object's. */
    fun groupBox(): FloatArray? = synchronized(lock) {
        val members = group.ifEmpty { setOf(selected) }.mapNotNull { objs.getOrNull(it)?.state }
        if (members.isEmpty()) return null
        FloatArray(6) { k -> if (k < 3) members.minOf { it[16 + k] } else members.maxOf { it[16 + k] } }
    }

    /** Arrow length in mm: a constant fraction of the view, so the gizmo keeps its on-screen size. */
    fun arrowLength() = distance * 0.15f

    /** Millimetres one dp covers at world point [p] (Orca's grabbers keep a fixed size on screen). */
    fun mmPerDp(p: FloatArray): Float {
        val e = eye()
        val d = kotlin.math.sqrt((0..2).sumOf { ((e[it] - p[it]) * (e[it] - p[it])).toDouble() }).toFloat()
        return dp * 2f * kotlin.math.tan(Math.toRadians(FOV_Y / 2.0)).toFloat() / height * d
    }

    /** GLGizmoRotate's ring radius: 5 mm past the selection's bounding sphere (here its box's half diagonal). */
    fun ringRadius(): Float = groupBox()?.let { b ->
        5f + 0.5f * kotlin.math.sqrt((0..2).sumOf { ((b[3 + it] - b[it]) * (b[3 + it] - b[it])).toDouble() }).toFloat()
    } ?: arrowLength()

    /** A grabber of the move, rotate or scale gizmo: the [axis] it works on (0..2, or UNIFORM), where it is, and the
     *  [pivot] it acts about (the box centre). */
    class Grabber(val axis: Int, val pos: FloatArray, val pivot: FloatArray)

    /** The rotate rings' own frames (GLGizmoRotate::local_transform): the grabber's rest direction u, then v, with u x v
     *  along the ring's axis, so angles from u towards v turn about the axis. */
    private val ringFrames = arrayOf(
        floatArrayOf(0f, -1f, 0f) to floatArrayOf(0f, 0f, -1f),
        floatArrayOf(0f, 0f, 1f) to floatArrayOf(1f, 0f, 0f),
        floatArrayOf(1f, 0f, 0f) to floatArrayOf(0f, 1f, 0f))

    /** The selection's grabbers, in Orca's places: GLGizmoMove3D one per world axis 20 dp past the box's side;
     *  GLGizmoRotate3D one per ring at 1.15 its radius (the dragged ring's turned by [gizmoAngle]); GLGizmoScale3D on the
     *  object's own box: both sides of X and Y at the bottom, Z on top, the four bottom corners (uniform). */
    fun grabbers(): List<Grabber> {
        val b = groupBox() ?: return emptyList()
        val c = FloatArray(3) { (b[it] + b[3 + it]) / 2 }
        return when (gizmo) {
            GIZMO_MOVE -> (0..2).map { k ->
                Grabber(k, FloatArray(3) { c[it] + if (it == k) (b[3 + k] - b[k]) / 2 + 20 * mmPerDp(c) else 0f }, c)
            }
            GIZMO_ROTATE -> (0..2).map { k ->
                val (u, v) = ringFrames[k]
                val a = if (activeHandle == k) gizmoAngle else 0f
                // While dragged the ring stays where the drag began (the box grows as the object turns).
                val o = dial?.center ?: c
                val r = 1.15f * (dial?.radius ?: ringRadius())
                Grabber(k, FloatArray(3) { o[it] + r * (cos(a) * u[it] + sin(a) * v[it]) }, o)
            }
            GIZMO_SCALE -> {
                // The object's own box and matrix; a group's world box.
                val st = synchronized(lock) { if (group.isEmpty()) objs.getOrNull(selected)?.state else null }
                val lo = st?.copyOfRange(31, 34) ?: b.copyOfRange(0, 3)
                val hi = st?.copyOfRange(34, 37) ?: b.copyOfRange(3, 6)
                fun world(x: Float, y: Float, z: Float): FloatArray {
                    if (st == null) return floatArrayOf(x, y, z)
                    return FloatArray(3) { st[it] * x + st[4 + it] * y + st[8 + it] * z + st[12 + it] }
                }
                val m = FloatArray(3) { (lo[it] + hi[it]) / 2 }
                val pivot = world(m[0], m[1], m[2])
                listOf(
                    0 to floatArrayOf(lo[0], m[1], lo[2]), 0 to floatArrayOf(hi[0], m[1], lo[2]),
                    1 to floatArrayOf(m[0], lo[1], lo[2]), 1 to floatArrayOf(m[0], hi[1], lo[2]),
                    2 to floatArrayOf(m[0], m[1], hi[2]),
                    UNIFORM to floatArrayOf(lo[0], lo[1], lo[2]), UNIFORM to floatArrayOf(hi[0], lo[1], lo[2]),
                    UNIFORM to floatArrayOf(hi[0], hi[1], lo[2]), UNIFORM to floatArrayOf(lo[0], hi[1], lo[2]),
                ).map { (k, p) -> Grabber(k, world(p[0], p[1], p[2]), pivot) }
            }
            else -> emptyList()
        }
    }

    /** A rotation drag's dial: [center], its frame [u], [v] (turning from u towards v is positive), [radius] where its
     *  scale is drawn, and the finger distances that snap the angle (Orca: to 45° in [coarse], 5° in [fine]). */
    class Dial(val center: FloatArray, val u: FloatArray, val v: FloatArray, val radius: Float,
               val coarse: ClosedFloatingPointRange<Float>, val fine: ClosedFloatingPointRange<Float>) {
        /** The finger's point on the dial's plane: its angle from u and its distance from the centre; null edge-on. */
        fun at(o: FloatArray, d: FloatArray): Pair<Float, Float>? {
            val n = floatArrayOf(u[1] * v[2] - u[2] * v[1], u[2] * v[0] - u[0] * v[2], u[0] * v[1] - u[1] * v[0])
            fun dot(a: FloatArray, b: FloatArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
            val dn = dot(d, n)
            if (kotlin.math.abs(dn) < 1e-6f) return null
            val t = dot(FloatArray(3) { center[it] - o[it] }, n) / dn
            val q = FloatArray(3) { o[it] + d[it] * t - center[it] }
            val x = dot(q, u); val y = dot(q, v)
            return kotlin.math.atan2(y, x) to kotlin.math.hypot(x, y)
        }

        /** [theta] snapped as GLGizmoRotate::on_dragging, by where the finger is ([distance] from the centre). */
        fun snap(theta: Float, distance: Float): Float {
            val step = when (distance) { in coarse -> 2 * Math.PI.toFloat() / 8; in fine -> 2 * Math.PI.toFloat() / 72; else -> return theta }
            return step * kotlin.math.round(theta / step)
        }
    }

    /** The dial of grabber [handle] of the current gizmo, as it stands now (taken when a drag starts). */
    fun dialFor(handle: Int): Dial? {
        if (gizmo == GIZMO_ROTATE && handle in 0..2) {
            val b = groupBox() ?: return null
            val (u, v) = ringFrames[handle]
            val r = ringRadius()
            return Dial(FloatArray(3) { (b[it] + b[3 + it]) / 2 }, u, v, r, r / 3..2 * r / 3, r..1.1f * r)
        }
        if (gizmo != GIZMO_CUT || handle !in listOf(CUT_ROTATE_X, CUT_ROTATE_Y, CUT_ROTATE_Z)) return null
        val p = cutPlane ?: return null
        val g = cutGrabbers(p)
        val (u, v) = when (handle) { CUT_ROTATE_X -> g.y to g.n; CUT_ROTATE_Y -> g.n to g.x; else -> g.x to g.y }
        // GLGizmoCut3D: the scale at m_grabber_radius (0.85 of the stalk), coarse snaps inside a third of it, fine near the stalk's length.
        val r = 0.85f * g.length
        return Dial(g.center, u, v, r, r / 3..2 * r / 3, 0.85f * g.length..1.15f * g.length)
    }

    /** Camera position in world coordinates. */
    fun eye(): FloatArray = synchronized(lock) {
        val p = Math.toRadians(pitch.toDouble())
        val y = Math.toRadians(yaw.toDouble())
        floatArrayOf(target[0] + (distance * cos(p) * cos(y)).toFloat(), target[1] + (distance * cos(p) * sin(y)).toFloat(),
            target[2] + (distance * sin(p)).toFloat())
    }

    /** Unit direction of the selected object's own axis k in the world (the scale gizmo's handles follow it). */
    fun localAxis(k: Int): FloatArray = synchronized(lock) {
        if (k == UNIFORM) { // the corner handle: along the diagonal of the three axes
            val a = (0..2).map { localAxis(it) }
            val v = FloatArray(3) { i -> a[0][i] + a[1][i] + a[2][i] }
            val n = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).coerceAtLeast(1e-9f)
            return floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
        }
        if (group.isNotEmpty()) return floatArrayOf(0f, 0f, 0f).also { it[k] = 1f } // a group scales along the world axes
        val s = objs.getOrNull(selected)?.state ?: return floatArrayOf(0f, 0f, 0f).also { it[k] = 1f }
        val v = floatArrayOf(s[4 * k], s[4 * k + 1], s[4 * k + 2])
        val n = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).coerceAtLeast(1e-9f)
        floatArrayOf(v[0] / n, v[1] / n, v[2] / n)
    }

    /** The grabber within reach of a touch, or -1: for move and rotate its axis (0..2), for scale its index in
     *  grabbers(), for cut a CUT_* handle. For the cut gizmo, a touch on the plane itself is its move handle too
     *  (GLGizmoCut3D's CutPlane), unless [cutPlaneMoves] is off. */
    fun axisAt(px: Float, py: Float, cutPlaneMoves: Boolean = true): Int {
        val reach = 0.05f * minOf(width, height) // finger-sized, ~70 px on a phone
        fun pointDistance(p: FloatArray) = project(p).let { q -> kotlin.math.hypot(px - q[0], py - q[1]) }
        fun segment(a: FloatArray, b: FloatArray) = project(a).let { s -> project(b).let { e -> segmentDistance(px, py, s[0], s[1], e[0], e[1]) } }
        val candidates: List<Pair<Int, Float>> = when (gizmo) {
            GIZMO_CUT -> {
                val p = cutPlane ?: return -1
                cutGrabbers(p).handles().map { (h, segments) -> h to segments.minOf { (a, b) -> segment(a, b) } }
            }
            GIZMO_ROTATE -> {
                val c = gizmoCenter() ?: return -1
                val r = ringRadius()
                grabbers().map { g ->
                    // The ring's outline on screen, or its grabber.
                    val (u, v) = ringFrames[g.axis]
                    val pts = (0..48).map { i ->
                        val t = 2 * Math.PI * i / 48
                        project(FloatArray(3) { k -> c[k] + r * (u[k] * cos(t).toFloat() + v[k] * sin(t).toFloat()) })
                    }
                    g.axis to minOf(pts.zipWithNext { a, b -> segmentDistance(px, py, a[0], a[1], b[0], b[1]) }.min(), pointDistance(g.pos))
                }
            }
            GIZMO_MOVE -> grabbers().map { g ->
                // The connection line and the cone past it.
                val tip = FloatArray(3) { g.pos[it] + if (it == g.axis) 24 * mmPerDp(g.pos) else 0f }
                g.axis to segment(g.pivot, tip)
            }
            GIZMO_SCALE -> grabbers().mapIndexed { i, g -> i to pointDistance(g.pos) }
            else -> emptyList()
        }
        candidates.filter { it.second < reach }.minByOrNull { it.second }?.let { return it.first }
        if (gizmo == GIZMO_CUT && cutPlaneMoves) {
            // shortcut: the plane's inscribed circle (the square it is drawn as turns with the view's frame()).
            val p = cutPlane ?: return -1
            val (o, d) = ray(px, py)
            val dn = d[0] * p[3] + d[1] * p[4] + d[2] * p[5]
            if (kotlin.math.abs(dn) > 1e-6f) {
                val t = ((p[0] - o[0]) * p[3] + (p[1] - o[1]) * p[4] + (p[2] - o[2]) * p[5]) / dn
                val r = FloatArray(3) { o[it] + d[it] * t - p[it] }
                if (t > 0 && kotlin.math.sqrt(r[0] * r[0] + r[1] * r[1] + r[2] * r[2]) <= cutPlaneSize() / 2) return CUT_MOVE
            }
        }
        return -1
    }

    /** The cut plane's drawn side: 1.3 times the selected object's largest extent. */
    private fun cutPlaneSize(): Float = synchronized(lock) { objs.getOrNull(selected)?.state }?.let { st ->
        1.3f * maxOf(st[19] - st[16], st[20] - st[17], st[21] - st[18])
    } ?: arrowLength()

    /** Where the cut gizmo's grabbers are (GLGizmoCut3D::render_cut_plane_grabbers): the plane's [center], its frame
     *  [x], [y], [n] (normal), the stalk's [length] along the normal to its [top], the grabbers' half [size], and which
     *  dovetail grabbers show ([dovetail], as cutDovetail). */
    class CutGrabbers(val center: FloatArray, val x: FloatArray, val y: FloatArray, val n: FloatArray, val length: Float,
                      val size: Float, val dovetail: Int) {
        val top = at(n, length)
        fun at(d: FloatArray, t: Float, from: FloatArray = center) = FloatArray(3) { from[it] + d[it] * t }

        /** The two cones of a tilt handle, as (base, outward direction): about X they point along the plane's Y, and back. */
        fun cones(handle: Int): List<Pair<FloatArray, FloatArray>> {
            val side = if (handle == CUT_ROTATE_X) y else x
            return listOf(1f, -1f).map { k -> at(side, k * 1.25f * size, top) to FloatArray(3) { k * side[it] } }
        }

        /** The dovetail's turning sphere, 1.75 stalks along -Y (3/4 the size of the others). */
        val turn = at(y, -1.75f * length)
        /** The dovetail's slide grabbers: a cube 3/4 of a stalk along the plane's X (or Y), and a cone past it. */
        fun slide(d: FloatArray) = at(d, 0.75f * length)

        /** Every grabber shown, as handle to the segments a touch is measured against. */
        fun handles(): List<Pair<Int, List<Pair<FloatArray, FloatArray>>>> = buildList {
            add(CUT_MOVE to listOf(center to at(n, length + size)))
            for (h in listOf(CUT_ROTATE_X, CUT_ROTATE_Y))
                add(h to cones(h).map { (base, dir) -> at(dir, 0.9f * size, base).let { it to it } })
            if (dovetail > 0) {
                add(CUT_ROTATE_Z to listOf(turn to turn))
                add(CUT_MOVE_X to listOf(slide(x) to at(x, 0.75f * length + 2.8f * size)))
            }
            if (dovetail > 1) add(CUT_MOVE_Y to listOf(slide(y) to at(y, 0.75f * length + 2.8f * size)))
        }
    }

    /** The grabbers of cut plane [p] (Renderer.cutPlane). Orca's sizes: the stalk half the object's bounding radius,
     *  the grabbers 11 px. shortcut: the stalk is at least 50 dp long, so the grabbers stay apart for a finger. */
    fun cutGrabbers(p: FloatArray): CutGrabbers {
        val c = floatArrayOf(p[0], p[1], p[2])
        val radius = synchronized(lock) { objs.getOrNull(selected)?.state }?.let { st ->
            0.5f * kotlin.math.sqrt((0..2).sumOf { ((st[19 + it] - st[16 + it]) * (st[19 + it] - st[16 + it])).toDouble() }).toFloat()
        } ?: arrowLength()
        val mm = mmPerDp(c)
        return CutGrabbers(c, p.copyOfRange(6, 9), p.copyOfRange(9, 12), p.copyOfRange(3, 6), maxOf(0.5f * radius, 50 * mm),
            11.2f * mm, cutDovetail)
    }

    fun count(): Int = synchronized(lock) { objs.size }

    /** Camera view and projection matrices (column-major). */
    fun viewAndProj(): Pair<FloatArray, FloatArray> = synchronized(lock) {
        val eye = eye()
        val view = FloatArray(16)
        val proj = FloatArray(16)
        Matrix.setLookAtM(view, 0, eye[0], eye[1], eye[2], target[0], target[1], target[2], 0f, 0f, 1f)
        Matrix.perspectiveM(proj, 0, FOV_Y, width.toFloat() / height, max(1f, distance / 100), distance * 10)
        // Lens shift: the view's centre moves to the middle of the area the floating UI leaves free.
        val (right, bottom) = insets
        if (width > 0 && height > 0) { proj[8] = right / width; proj[9] = -bottom / height }
        view to proj
    }

    fun viewProj(): FloatArray {
        val (view, proj) = viewAndProj()
        return FloatArray(16).also { Matrix.multiplyMM(it, 0, proj, 0, view, 0) }
    }

    /** Pixels covered by floating UI on the right (tool rail) and bottom (tool card); the camera centres on the rest. */
    @Volatile var insets = 0f to 0f
    /** Object and triangles (x y z, normal, RGBA) drawn translucent over it, e.g. Mesh Boolean's chosen parts; null for none. */
    @Volatile var highlight: Pair<Int, FloatArray>? = null
    /** Dark theme: Orca's dark canvas. */
    @Volatile var dark = false
    /** The plate texture file (Native.bedTexture: the printer maker's logo), "" for none; loaded on the GL thread. */
    var bedTexture = ""
        set(v) { synchronized(lock) { if (v != field) { field = v; textureDirty = true } } }
    private var textureDirty = false
    private var textureId = 0

    /** Preview tab: draw the sliced toolpaths (Orca's libvgcode) instead of the objects. */
    @Volatile var preview = false

    /** World-space ray (origin, direction) through a screen pixel. */
    fun ray(px: Float, py: Float): Pair<FloatArray, FloatArray> {
        val inv = FloatArray(16).also { Matrix.invertM(it, 0, viewProj(), 0) }
        val x = 2f * px / width - 1f
        val y = 1f - 2f * py / height
        fun unproject(z: Float): FloatArray {
            val v = FloatArray(4)
            Matrix.multiplyMV(v, 0, inv, 0, floatArrayOf(x, y, z, 1f), 0)
            return floatArrayOf(v[0] / v[3], v[1] / v[3], v[2] / v[3])
        }
        val near = unproject(-1f)
        val far = unproject(1f)
        return near to floatArrayOf(far[0] - near[0], far[1] - near[1], far[2] - near[2])
    }

    /** Index of the object under the screen point (triangle-accurate, native), or -1. */
    fun pick(px: Float, py: Float): Int {
        val (o, d) = ray(px, py)
        return Native.pick(o[0], o[1], o[2], d[0], d[1], d[2])
    }

    /** The prime tower (several filaments): x, y (front-left corner), width, depth, height; null when there is none. */
    @Volatile var wipeTower: FloatArray? = null
    /** Drawn in the selection colour while it is dragged. */
    @Volatile var wipeTowerActive = false
    /** The other plates' prime towers, drawn only (Orca shows one on each plate holding objects). */
    @Volatile var otherWipeTowers: List<FloatArray> = emptyList()

    /** Whether the screen point is over the prime tower (ray against its box). */
    fun wipeTowerAt(px: Float, py: Float): Boolean {
        val t = wipeTower ?: return false
        val (o, d) = ray(px, py)
        val lo = floatArrayOf(t[0], t[1], 0f)
        val hi = floatArrayOf(t[0] + t[2], t[1] + t[3], t[4])
        var near = 0f
        var far = Float.MAX_VALUE
        for (k in 0..2) {
            if (kotlin.math.abs(d[k]) < 1e-9f) { if (o[k] < lo[k] || o[k] > hi[k]) return false; continue }
            val a = (lo[k] - o[k]) / d[k]
            val b = (hi[k] - o[k]) / d[k]
            near = maxOf(near, minOf(a, b))
            far = minOf(far, maxOf(a, b))
        }
        return near <= far
    }

    /** Orca's plates; the view frames and the preview sits on the [current] one. */
    fun setPlates(areas: List<FloatArray>, current: Int) = synchronized(lock) {
        plates = areas
        currentPlate = current.coerceIn(0, areas.size - 1)
        bed = areas[currentPlate]
        bedDirty = true
    }

    /** Frames the current plate. */
    fun fitPlate(): Unit = synchronized(lock) {
        refitOnResize = false
        target[0] = (bed[0] + bed[2]) / 2; target[1] = (bed[1] + bed[3]) / 2; target[2] = 0f
        distance = 1.9f * maxOf(bed[2] - bed[0], bed[3] - bed[1])
    }

    /** Frames all objects (or the bed when empty). */
    fun fitView(): Unit = synchronized(lock) {
        refitOnResize = !sized
        if (objs.isEmpty()) {
            target[0] = (bed[0] + bed[2]) / 2; target[1] = (bed[1] + bed[3]) / 2; target[2] = 0f
            distance = 1.9f * maxOf(bed[2] - bed[0], bed[3] - bed[1])
            return@synchronized
        }
        val mn = FloatArray(3) { Float.MAX_VALUE }
        val mx = FloatArray(3) { -Float.MAX_VALUE }
        objs.forEach { o -> for (k in 0..2) { mn[k] = minOf(mn[k], o.state[16 + k]); mx[k] = maxOf(mx[k], o.state[19 + k]) } }
        for (k in 0..2) target[k] = (mn[k] + mx[k]) / 2
        // Fit the bounding sphere into the narrower field of view (horizontal on a portrait phone).
        val radius = 0.5f * kotlin.math.sqrt((0..2).sumOf { ((mx[it] - mn[it]) * (mx[it] - mn[it])).toDouble() }).toFloat()
        val halfFov = kotlin.math.atan(kotlin.math.tan(Math.toRadians(FOV_Y / 2.0)) * minOf(1.0, width.toDouble() / height))
        distance = max(30f, 1.15f * radius / sin(halfFov).toFloat())
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        Native.prepareSurfaceCreated() // first: it drops the old context's objects by id
        program = buildProgram()
        shadersLoaded = false
        lowFbo = 0 // the old context's framebuffer went with it
        postFbo = 0; ssaoShader = null; fxaaShader = null
        samples = IntArray(1).also { glGetIntegerv(GL_SAMPLES, it, 0) }[0]
        synchronized(lock) {
            textureId = 0
            textureDirty = bedTexture.isNotEmpty()
            // A new GL context: every old buffer id is gone; re-upload lazily in onDrawFrame.
            bedDirty = true
            bedVbo = 0
            vbosToDelete.clear()
            objs.forEach { it.vbo = 0; it.overlayVbo = 0 }
        }
        // Orca's handle shapes (Native.gizmoMesh), in unit frames.
        ringVbo = upload(Native.gizmoMesh(Native.SHAPE_RING).also { ringVertices = it.size / 6 })
        cubeVbo = upload(Native.gizmoMesh(Native.SHAPE_CUBE).also { cubeVertices = it.size / 6 })
        sphereVbo = upload(Native.gizmoMesh(Native.SHAPE_SPHERE).also { sphereVertices = it.size / 6 })
        coneVbo = upload(Native.gizmoMesh(Native.SHAPE_CONE).also { coneVertices = it.size / 6 })
        Native.previewSurfaceCreated()
        glEnable(GL_DEPTH_TEST)
    }

    override fun onSurfaceChanged(gl: GL10?, w: Int, h: Int) {
        synchronized(lock) {
            width = max(1, w); height = max(1, h); sized = true
            if (refitOnResize) fitView()
        }
        glViewport(0, 0, w, h)
    }

    private data class Item(val vbo: Int, val count: Int, val state: FloatArray, val rgb: FloatArray)

    /**
     * Orca's G-code thumbnails (GLCanvas3D::render_thumbnail_internal): the current plate's objects seen from Orca's "iso"
     * camera, zoomed to fit, on a transparent background. One RGBA image per (width, height) pair in [sizes], rows bottom
     * first as glReadPixels gives them (what Orca's encoders expect). GL thread only. Empty when the plate has no object.
     * [plate] defaults to the current one; project saving renders every plate.
     */
    fun renderThumbnails(sizes: IntArray, color: FloatArray = floatArrayOf(0.95f, 0.55f, 0.15f), plate: Int = currentPlate): List<ByteArray> {
        if (!shadersLoaded) return emptyList()
        val items = synchronized(lock) {
            val b = plates.getOrNull(plate) ?: return emptyList()
            // Each object in its filament's colour, as the 3D view (objectColors follows objs); [color] when unknown.
            objs.withIndex().filter { (_, o) ->
                val cx = (o.state[16] + o.state[19]) / 2; val cy = (o.state[17] + o.state[20]) / 2
                o.vbo != 0 && cx >= b[0] && cx <= b[2] && cy >= b[1] && cy <= b[3]
            }.map { (i, o) -> Item(o.vbo, o.vertexCount, o.state.copyOf(), objectColors.getOrNull(i) ?: color) }
        }
        if (items.isEmpty()) return emptyList()
        val lo = FloatArray(3) { k -> items.minOf { it.state[16 + k] } }
        val hi = FloatArray(3) { k -> items.maxOf { it.state[19 + k] } }
        val c = FloatArray(3) { (lo[it] + hi[it]) / 2 }
        val r = 0.5f * kotlin.math.sqrt((0..2).sumOf { ((hi[it] - lo[it]) * (hi[it] - lo[it])).toDouble() }).toFloat().coerceAtLeast(1f)
        // Camera::set_default_orientation: zenith 45°, azimuth 45°, i.e. from (-0.5, -0.5, 0.707).
        val fov = 30f
        val dist = r / kotlin.math.sin(Math.toRadians(fov / 2.0)).toFloat()
        val view = FloatArray(16); val proj = FloatArray(16); val vp = FloatArray(16); val mvp = FloatArray(16)
        Matrix.setLookAtM(view, 0, c[0] - 0.5f * dist, c[1] - 0.5f * dist, c[2] + 0.7071f * dist, c[0], c[1], c[2], 0f, 0f, 1f)
        val out = ArrayList<ByteArray>()
        val ids = IntArray(3)
        glGenFramebuffers(1, ids, 0); glGenRenderbuffers(2, ids, 1)
        glBindFramebuffer(GL_FRAMEBUFFER, ids[0])
        // Orca's thumbnail shader, lit (ban_light off), as render_thumbnail_internal.
        // shortcut: an object's parts on other filaments are drawn in the object's colour.
        glUseProgram(thumbnail.id)
        thumbnail.set("ban_light", false); thumbnail.set("emission_factor", 0f)
        glEnableVertexAttribArray(0); glEnableVertexAttribArray(1); glDisableVertexAttribArray(2)
        for (k in 0 until sizes.size / 2) {
            val w = sizes[2 * k].coerceIn(1, 1024); val h = sizes[2 * k + 1].coerceIn(1, 1024)
            glBindRenderbuffer(GL_RENDERBUFFER, ids[1]); glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, w, h)
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, ids[1])
            glBindRenderbuffer(GL_RENDERBUFFER, ids[2]); glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT24, w, h)
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, ids[2])
            glViewport(0, 0, w, h)
            glClearColor(0f, 0f, 0f, 0f)
            glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
            Matrix.perspectiveM(proj, 0, fov, w.toFloat() / h, dist / 20f, dist * 3f)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            // Zoom to the objects' projected box, scaling and shifting in clip space with a 5 % margin.
            // shortcut: Camera::zoom_to_volumes fits the convex hulls, tighter for objects that do not fill their box.
            var x0 = 1e9f; var x1 = -1e9f; var y0 = 1e9f; var y1 = -1e9f
            val p = FloatArray(4)
            for (corner in 0 until 8) {
                val v = floatArrayOf(if (corner and 1 != 0) hi[0] else lo[0], if (corner and 2 != 0) hi[1] else lo[1], if (corner and 4 != 0) hi[2] else lo[2], 1f)
                Matrix.multiplyMV(p, 0, vp, 0, v, 0)
                x0 = minOf(x0, p[0] / p[3]); x1 = maxOf(x1, p[0] / p[3]); y0 = minOf(y0, p[1] / p[3]); y1 = maxOf(y1, p[1] / p[3])
            }
            val zoom = 0.95f * 2f / maxOf(x1 - x0, y1 - y0, 1e-3f)
            val fit = floatArrayOf(zoom, 0f, 0f, 0f, 0f, zoom, 0f, 0f, 0f, 0f, 1f, 0f, -zoom * (x0 + x1) / 2, -zoom * (y0 + y1) / 2, 0f, 1f)
            Matrix.multiplyMM(mvp, 0, fit, 0, proj, 0)
            thumbnail.use(mvp)
            for ((vbo, count, state, rgb) in items) {
                thumbnail.color(rgb[0], rgb[1], rgb[2])
                thumbnail.model(view, state)
                glBindBuffer(GL_ARRAY_BUFFER, vbo)
                glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
                glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
                glDrawArrays(GL_TRIANGLES, 0, count)
            }
            val px = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder())
            glReadPixels(0, 0, w, h, GL_RGBA, GL_UNSIGNED_BYTE, px)
            out += ByteArray(w * h * 4).also { px.get(it) }
        }
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glDeleteRenderbuffers(2, ids, 1); glDeleteFramebuffers(1, ids, 0)
        glViewport(0, 0, width, height)
        return out
    }

    /**
     * The view is being turned, panned or zoomed: the preview then draws only as coarse as this device needs to keep
     * [FRAME_MS] for the lines in view. Moving frames are timed, giving the GPU's time per line drawn ([msPerLine], a
     * property of the device, kept between gestures); each frame takes the smallest [stride] (runs of that many moves of a
     * path drawn as one line, libvgcode's) at which the lines in view fit in [FRAME_MS], so a light print is never
     * simplified. Past a stride of 4, it also draws at half width and height into [lowFbo], stretched to the screen.
     * A still view is drawn in full. Set from the UI thread.
     */
    @Volatile var moving = false
    private var msPerLine = 0f    // GPU time per line drawn, 0 until measured
    private var shownLines = 0    // lines in view at the last frame, before the stride
    private var gestureFrames = 0 // moving frames since the gesture began
    private var stride = 1
    private var lowRes = false

    /** Picks this moving frame's [stride] and [lowRes] from what the last frames measured. GL thread. */
    private fun chooseQuality() {
        val predict = { s: Int -> msPerLine * shownLines / s }
        stride = (1..4).firstOrNull { predict(it) <= FRAME_MS } ?: 4
        // Half resolution only when 4 is not enough: it lowers the pixels, which lines in view hardly depend on.
        lowRes = if (lowRes) predict(4) > 0.5f * FRAME_MS else predict(4) > FRAME_MS
    }

    /** Learns from [ms], the GPU time of a moving frame that drew [shown] lines at [stride]. GL thread. */
    private fun timeMovingFrame(ms: Float, shown: Int) {
        // The first frames of a gesture run on a GPU still clocked for idle: not counted.
        if (gestureFrames++ < 2 || shown == 0) return
        val sample = ms / ((shown + stride - 1) / stride)
        msPerLine = if (msPerLine == 0f) sample else 0.7f * msPerLine + 0.3f * sample
    }
    private var lowFbo = 0
    private var lowSize = 0 to 0
    private val lowIds = IntArray(3) // framebuffer, colour and depth renderbuffers

    /** Binds the half-size framebuffer (made or resized as needed); returns its size. GL thread. */
    private fun bindLowFramebuffer(): Pair<Int, Int> {
        val size = max(1, width / 2) to max(1, height / 2)
        if (lowFbo == 0 || lowSize != size) {
            if (lowFbo != 0) { glDeleteFramebuffers(1, lowIds, 0); glDeleteRenderbuffers(2, lowIds, 1) }
            glGenFramebuffers(1, lowIds, 0); glGenRenderbuffers(2, lowIds, 1)
            glBindRenderbuffer(GL_RENDERBUFFER, lowIds[1])
            glRenderbufferStorage(GL_RENDERBUFFER, GL_RGBA8, size.first, size.second)
            glBindRenderbuffer(GL_RENDERBUFFER, lowIds[2])
            glRenderbufferStorage(GL_RENDERBUFFER, GL_DEPTH_COMPONENT16, size.first, size.second)
            glBindFramebuffer(GL_FRAMEBUFFER, lowIds[0])
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_RENDERBUFFER, lowIds[1])
            glFramebufferRenderbuffer(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_RENDERBUFFER, lowIds[2])
            lowFbo = lowIds[0]; lowSize = size
        }
        glBindFramebuffer(GL_FRAMEBUFFER, lowFbo)
        glViewport(0, 0, size.first, size.second)
        return size
    }

    /** Called on the GL thread at each frame, for overlays that follow the camera (labels on the model). */
    @Volatile var onFrame: (() -> Unit)? = null

    /** Orca's Graphics preferences (Preferences: Graphics); MSAA is the surface's, chosen by ModelView at start. */
    @Volatile var graphics = Graphics()
    /** Frames drawn, and the last frame's CPU and GPU milliseconds while render timings are shown: the FPS overlay's. */
    @Volatile var frames = 0L
    @Volatile var cpuMs = 0f
    @Volatile var gpuMs = 0f
    private var frameStart = 0L
    private var samples = 0 // the surface's MSAA samples

    override fun onDrawFrame(gl: GL10?) {
        val g = graphics
        if (g.fpsCap > 0) { // the FPS cap: a frame asked for sooner waits for its turn
            val wait = 1_000_000_000L / g.fpsCap - (System.nanoTime() - frameStart)
            if (wait > 0) Thread.sleep(wait / 1_000_000, (wait % 1_000_000).toInt())
        }
        frameStart = System.nanoTime()
        // GLCanvas3D::render: SSAO in realistic view, then FXAA, as screen-space passes over the frame drawn into textures.
        val ssao = shadersLoaded && g.ssao && g.realisticIn(preview)
        val post = shadersLoaded && (ssao || g.fxaa)
        if (post) bindPostFramebuffer()
        // The half-size moving preview is blitted to the screen: not into the passes' texture, nor a multisampled surface.
        drawFrame(lowResAllowed = !post && samples == 0)
        if (post) postProcess(ssao, g.fxaa)
        if (g.timings) {
            // shortcut: Orca times each part of the frame with GPU queries; this gives the frame's totals, the GPU's as the
            // time until glFinish returns.
            val cpu = System.nanoTime()
            glFinish()
            cpuMs = (cpu - frameStart) / 1e6f; gpuMs = (System.nanoTime() - frameStart) / 1e6f
        }
        frames++
    }

    private var postFbo = 0
    private var postSize = 0 to 0
    private val postIds = IntArray(5) // framebuffer A, its colour and depth textures; framebuffer B, its colour texture
    private var ssaoShader: OrcaShader? = null
    private var fxaaShader: OrcaShader? = null

    /** Binds the full-size framebuffer the passes read (made or resized as needed). GL thread. */
    private fun bindPostFramebuffer() {
        val size = width to height
        if (postFbo == 0 || postSize != size) {
            if (postFbo != 0) { glDeleteFramebuffers(1, postIds, 0); glDeleteFramebuffers(1, postIds, 3); glDeleteTextures(2, postIds, 1); glDeleteTextures(1, postIds, 4) }
            glGenFramebuffers(1, postIds, 0); glGenFramebuffers(1, postIds, 3); glGenTextures(2, postIds, 1); glGenTextures(1, postIds, 4)
            fun texture(id: Int, internal: Int, format: Int, type: Int, filter: Int) {
                glBindTexture(GL_TEXTURE_2D, id)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, filter); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, filter)
                glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE); glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
                glTexImage2D(GL_TEXTURE_2D, 0, internal, width, height, 0, format, type, null)
            }
            texture(postIds[1], GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, GL_LINEAR)
            texture(postIds[2], GL_DEPTH_COMPONENT24, GL_DEPTH_COMPONENT, GL_UNSIGNED_INT, GL_NEAREST)
            texture(postIds[4], GL_RGBA8, GL_RGBA, GL_UNSIGNED_BYTE, GL_LINEAR)
            glBindTexture(GL_TEXTURE_2D, 0)
            glBindFramebuffer(GL_FRAMEBUFFER, postIds[0])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, postIds[1], 0)
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_DEPTH_ATTACHMENT, GL_TEXTURE_2D, postIds[2], 0)
            glBindFramebuffer(GL_FRAMEBUFFER, postIds[3])
            glFramebufferTexture2D(GL_FRAMEBUFFER, GL_COLOR_ATTACHMENT0, GL_TEXTURE_2D, postIds[4], 0)
            postFbo = postIds[0]; postSize = size
        }
        glBindFramebuffer(GL_FRAMEBUFFER, postFbo)
        glViewport(0, 0, width, height)
    }

    /**
     * GLCanvas3D::_render_ssao_pass and _render_fxaa_pass with Orca's shaders: the frame in [postFbo] to the screen,
     * through B when both run. GL thread.
     */
    private fun postProcess(ssao: Boolean, fxaa: Boolean) {
        val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
        val quad = ByteBuffer.allocateDirect(20 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .put(floatArrayOf(-1f, -1f, 0f, 0f, 0f, 1f, -1f, 0f, 1f, 0f, -1f, 1f, 0f, 0f, 1f, 1f, 1f, 0f, 1f, 1f)).position(0)
        fun draw(sh: OrcaShader) {
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            val pos = glGetAttribLocation(sh.id, "v_position"); val tex = glGetAttribLocation(sh.id, "v_tex_coord")
            glEnableVertexAttribArray(pos); glVertexAttribPointer(pos, 3, GL_FLOAT, false, 20, quad)
            glEnableVertexAttribArray(tex); glVertexAttribPointer(tex, 2, GL_FLOAT, false, 20, (quad.duplicate() as FloatBuffer).position(3))
            glDrawArrays(GL_TRIANGLE_STRIP, 0, 4)
            glDisableVertexAttribArray(tex)
        }
        fun orca(name: String) = Native.shaderProgram(name).takeIf { it != 0 }?.let { OrcaShader(it) }
        glDisable(GL_DEPTH_TEST); glDisable(GL_BLEND)
        var source = postIds[1]
        if (ssao) {
            val sh = ssaoShader ?: orca("ssao")?.also { ssaoShader = it }
            glBindFramebuffer(GL_FRAMEBUFFER, if (fxaa) postIds[3] else 0)
            if (sh != null) {
                val (view, proj) = viewAndProj()
                sh.use(identity); sh.model(identity, identity)
                sh.set("color_texture", 0); sh.set("depth_texture", 1); sh.set("is_outline", false)
                sh.set("inv_tex_size", 1f / width, 1f / height)
                sh.set("z_far", distance * 10)
                sh.mat("inv_projection_matrix", FloatArray(16).also { Matrix.invertM(it, 0, proj, 0) })
                val up = floatArrayOf(view[8], view[9], view[10]).let { u -> val l = kotlin.math.sqrt(u[0] * u[0] + u[1] * u[1] + u[2] * u[2]); FloatArray(3) { u[it] / l } }
                sh.set("up_view", up[0], up[1], up[2])
                glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, postIds[2])
                glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, postIds[1])
                draw(sh)
                glActiveTexture(GL_TEXTURE1); glBindTexture(GL_TEXTURE_2D, 0); glActiveTexture(GL_TEXTURE0)
            }
            source = postIds[4]
        }
        if (fxaa) {
            val sh = fxaaShader ?: orca("fxaa")?.also { fxaaShader = it }
            glBindFramebuffer(GL_FRAMEBUFFER, 0)
            if (sh != null) {
                sh.use(identity); sh.model(identity, identity)
                sh.set("uniform_texture", 0); sh.set("inv_tex_size", 1f / width, 1f / height)
                glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, source)
                draw(sh)
            }
        }
        glBindTexture(GL_TEXTURE_2D, 0)
        glBindFramebuffer(GL_FRAMEBUFFER, 0)
        glEnable(GL_DEPTH_TEST)
    }

    private fun drawFrame(lowResAllowed: Boolean) {
        onFrame?.invoke()
        if (!shadersLoaded) {
            if (!resourcesReady) { glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT); return }
            fun orca(name: String) = OrcaShader(Native.shaderProgram(name).also { check(it != 0) { "Orca's $name shader did not load" } })
            gouraud = orca("gouraud"); gouraudLight = orca("gouraud_light"); flat = orca("flat"); printbed = orca("printbed")
            thumbnail = orca("thumbnail")
            shadersLoaded = true
        }
        // A new plate texture, read outside the lock (rasterizing takes a moment; the UI thread takes the lock too).
        synchronized(lock) { if (textureDirty) { textureDirty = false; bedTexture } else null }?.let { path ->
            if (textureId != 0) glDeleteTextures(1, intArrayOf(textureId), 0)
            textureId = if (path.isEmpty()) 0 else loadTexture(path)
        }
        val toDraw = synchronized(lock) {
            if (bedDirty) {
                if (bedVbo != 0) vbosToDelete += bedVbo
                val cur = gridLines(plates[currentPlate])
                val others = plates.filterIndexed { i, _ -> i != currentPlate }.map { gridLines(it) }
                currentPlateVertices = cur.size / 3
                bedVbo = upload((listOf(cur) + others).reduce { a, b -> a + b }.also { bedLineVertices = it.size / 3 })
                if (excludeVbo != 0) { vbosToDelete += excludeVbo; excludeVbo = 0 }
                val ex = listOf(currentPlate) + plates.indices.filter { it != currentPlate }
                val tris = ex.map { excludeTriangles(excludeArea, plates[it]) }
                currentExcludeVertices = tris.first().size / 3
                excludeVertices = tris.sumOf { it.size } / 3
                if (excludeVertices > 0) excludeVbo = upload(tris.reduce { a, b -> a + b })
                bedDirty = false
            }
            vbosToDelete.forEach { glDeleteBuffers(1, intArrayOf(it), 0) }
            vbosToDelete.clear()
            objs.forEachIndexed { i, o ->
                (o.pending ?: if (o.vbo == 0) meshSource?.invoke(i) else null)?.let { mesh ->
                    o.vbo = upload(mesh)
                    o.vertexCount = mesh.size / 6
                    o.pending = null
                }
                (o.pendingOverlay ?: if (o.overlayVbo == 0) overlaySource?.invoke(i) else null)?.let { mesh ->
                    o.overlayVbo = if (mesh.isEmpty()) -1 else upload(mesh) // -1: none, do not ask again
                    o.overlayCount = mesh.size / 10
                    o.pendingOverlay = null
                }
            }
            overlays = objs.map { it.overlayVbo to it.overlayCount }
            if (measureDirty) {
                measurePlaneVbos.forEach { if (it.first != 0) vbosToDelete += it.first }
                measurePlaneVbos = measurePlaneData.map { if (it.isEmpty()) 0 to 0 else upload(it) to it.size / 6 }
                measureDirty = false
            }
            previews = BooleanArray(objs.size) { objs[it].preview }
            objs.map { it.vbo to it.vertexCount to it.state.copyOf(16) }
        }
        val (view, proj) = viewAndProj()
        val vp = FloatArray(16).also { Matrix.multiplyMM(it, 0, proj, 0, view, 0) }
        // Moving the preview: everything below goes to the half-size framebuffer, stretched to the screen at the end.
        val timed = preview && moving
        if (timed) chooseQuality() else gestureFrames = 0
        val low = if (timed && lowRes && lowResAllowed) bindLowFramebuffer() else null
        if (dark) glClearColor(0.17f, 0.18f, 0.19f, 1f) else glClearColor(0.92f, 0.92f, 0.94f, 1f)
        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        val identity = FloatArray(16).also { Matrix.setIdentityM(it, 0) }

        // Orca's order: the bed model and axes, then the plate (grid, logo) over them, then the objects.
        Native.prepareBed(view, proj, dark, bottom = pitch <= 0)
        // Bed grid: lines in Orca's flat shader.
        flat.use(proj); flat.model(view, identity)
        if (dark) flat.color(0.45f, 0.47f, 0.5f) else flat.color(0.55f, 0.55f, 0.6f)
        glBindBuffer(GL_ARRAY_BUFFER, bedVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
        glDisableVertexAttribArray(1)
        glDrawArrays(GL_LINES, 0, currentPlateVertices)
        if (dark) flat.color(0.3f, 0.31f, 0.33f) else flat.color(0.75f, 0.75f, 0.8f) // other plates: lighter, like Orca's unselected plates
        glDrawArrays(GL_LINES, currentPlateVertices, bedLineVertices - currentPlateVertices)
        if (excludeVertices > 0) {
            // PartPlate::render_exclude_area: translucent, without writing depth; Orca's colours.
            glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA); glDepthMask(false)
            glBindBuffer(GL_ARRAY_BUFFER, excludeVbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
            flat.color(0.9f, 0.86f, 0.82f, 0.7f)
            glDrawArrays(GL_TRIANGLES, 0, currentExcludeVertices)
            flat.color(0.6f, 0.6f, 0.6f, 0.3f)
            glDrawArrays(GL_TRIANGLES, currentExcludeVertices, excludeVertices - currentExcludeVertices)
            glDepthMask(true); glDisable(GL_BLEND)
        }
        // PartPlate::render_logo, third-party printers: the texture over the selected plate, after the grid, not from below.
        // shortcut: drawn over the plate's bounding box (Orca fills the bed's outline; their textures fit that box).
        val plate = plates.getOrNull(currentPlate)
        if (textureId != 0 && plate != null && pitch > 0) {
            // Orca's printbed shader as PartPlate sets it for a third-party texture: the texture as is.
            printbed.use(proj); printbed.model(view, identity)
            printbed.set("svg_source", false); printbed.set("transparent_background", false); printbed.set("in_texture", 0)
            glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA); glDepthMask(false)
            glActiveTexture(GL_TEXTURE0); glBindTexture(GL_TEXTURE_2D, textureId)
            // x, y, z, u, v: the image's top edge at the back of the plate (append_expolygon_triangles' flipped v).
            val (x0, y0, x1, y1) = plate.toList()
            val quad = floatArrayOf(x0, y0, 0.02f, 0f, 1f, x1, y0, 0.02f, 1f, 1f, x1, y1, 0.02f, 1f, 0f, x0, y1, 0.02f, 0f, 0f)
            val buf = ByteBuffer.allocateDirect(quad.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(quad).position(0)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            glEnableVertexAttribArray(0); glEnableVertexAttribArray(ATTR_TEX)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 20, buf)
            glVertexAttribPointer(ATTR_TEX, 2, GL_FLOAT, false, 20, (buf.duplicate() as FloatBuffer).position(3))
            glDrawArrays(GL_TRIANGLE_FAN, 0, 4)
            glDisableVertexAttribArray(ATTR_TEX)
            glBindTexture(GL_TEXTURE_2D, 0)
            glDepthMask(true); glDisable(GL_BLEND)
        }

        if (preview) {
            // Print adds the plate origin back for the G-code processor (set_xy_offset): toolpaths already sit on their plate.
            val t0 = System.nanoTime()
            val shown = Native.previewRender(view, proj, if (timed) stride else 1)
            shownLines = shown
            glBindVertexArray(0) // libvgcode leaves its own vertex array and program bound
            glEnable(GL_DEPTH_TEST)
            if (low != null) {
                glBindFramebuffer(GL_READ_FRAMEBUFFER, lowFbo)
                glBindFramebuffer(GL_DRAW_FRAMEBUFFER, 0)
                glBlitFramebuffer(0, 0, low.first, low.second, 0, 0, width, height, GL_COLOR_BUFFER_BIT, GL_LINEAR)
                glBindFramebuffer(GL_FRAMEBUFFER, 0)
                glViewport(0, 0, width, height)
            }
            // shortcut: glFinish waits for the GPU, so the time is the draw's own; it costs the CPU/GPU overlap of
            // moving frames only, where the CPU side is small.
            if (timed) { glFinish(); timeMovingFrame((System.nanoTime() - t0) / 1e6f, shown) }
            return
        }

        // Objects: Orca's GLVolumes (Native.prepareRender). The app draws only meshes the model does not have, in place of
        // the selected object: a simplify preview, or a dovetail's two halves (Native.groovePreview).
        val cutting = cutPlane?.takeIf { gizmo == GIZMO_CUT }
        val shape = cutShape?.takeIf { cutting != null }
        val states = FloatArray(16 * toDraw.size).also { a -> toDraw.forEachIndexed { i, (_, m) -> m.copyInto(a, 16 * i) } }
        val flags = IntArray(toDraw.size) { i ->
            (if (i == selected || i in group) Native.PREPARE_SELECTED else 0) or
                (if (previews.getOrElse(i) { false } || (i == selected && shape != null)) Native.PREPARE_OWN else 0)
        }
        val cut = cutting?.let { p -> floatArrayOf(p[3], p[4], p[5], p[0] * p[3] + p[1] * p[4] + p[2] * p[5]) }
        Native.prepareRender(view, proj, states, flags, cut, dark)
        fun own(i: Int) = flags[i] and Native.PREPARE_OWN != 0

        // The previews: Orca's gouraud shader with GLVolumeCollection::render's uniforms, nothing clipped or darkened.
        val g = gouraud
        g.use(proj)
        g.set("z_range", -Float.MAX_VALUE, Float.MAX_VALUE)
        g.set("clipping_plane", 0f, 0f, 1f, Float.MAX_VALUE) // ClipsNothing
        g.set("slope.actived", false); g.set("is_outline", false); g.set("use_static_light", false)
        g.set("translucent_filament", false); g.set("shadow_intensity", 0f); g.set("extruder_printable_heights", 0f, 0f, 0f)
        g.set("use_color_clip_plane", false); g.set("print_volume.type", -1)
        glEnableVertexAttribArray(1)
        toDraw.forEachIndexed { i, (vboCount, model) ->
            val (vbo, count) = vboCount
            if (vbo == 0 || !own(i)) return@forEachIndexed
            g.model(view, model)
            if (shape != null && i == selected) {
                // GLGizmoCut3D's colours, as the planar cut's: the upper half cyan, the lower magenta.
                val (buf, upperFloats) = shape
                glBindBuffer(GL_ARRAY_BUFFER, 0)
                for ((first, floats, c) in listOf(Triple(0, upperFloats, CUT_UPPER), Triple(upperFloats, buf.capacity() - upperFloats, CUT_LOWER))) {
                    if (floats <= 0) continue
                    g.color(c[0], c[1], c[2])
                    buf.position(first); glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, buf)
                    buf.position(first + 3); glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, buf)
                    glDrawArrays(GL_TRIANGLES, 0, floats / 6)
                }
                return@forEachIndexed
            }
            g.color(SELECTED[0], SELECTED[1], SELECTED[2])
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            glDrawArrays(GL_TRIANGLES, 0, count)
        }

        // The prime tower as a box on the plate, as Orca shows it in Prepare (draggable).
        (otherWipeTowers.map { it to false } + listOfNotNull(wipeTower?.let { it to wipeTowerActive })).forEach { (t, active) ->
            val m = FloatArray(16).also { Matrix.setIdentityM(it, 0) }
            Matrix.translateM(m, 0, t[0] + t[2] / 2, t[1] + t[3] / 2, t[4] / 2)
            Matrix.scaleM(m, 0, t[2], t[3], t[4])
            if (active) g.color(SELECTED[0], SELECTED[1], SELECTED[2]) else g.color(0.6f, 0.66f, 0.74f)
            g.model(view, m)
            glBindBuffer(GL_ARRAY_BUFFER, cubeVbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            glDrawArrays(GL_TRIANGLES, 0, cubeVertices)
        }

        // Modifiers, negative parts and support volumes: translucent in Orca's colours, over the solid parts.
        // shortcut: they carry a colour per vertex, which Orca's shaders do not take; drawn by the app's own shader.
        glUseProgram(program)
        val uMvp = glGetUniformLocation(program, "uMvp")
        val uModel = glGetUniformLocation(program, "uModel")
        val mvp = FloatArray(16)
        glEnable(GL_BLEND)
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
        glDepthMask(false)
        glEnableVertexAttribArray(2)
        toDraw.forEachIndexed { i, (_, model) ->
            val (vbo, count) = overlays.getOrNull(i) ?: return@forEachIndexed
            if (vbo <= 0 || !own(i)) return@forEachIndexed // Orca's GLVolumes draw modifiers too
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            glUniformMatrix4fv(uModel, 1, false, model, 0)
            glBindBuffer(GL_ARRAY_BUFFER, vbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 40, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 40, 12)
            glVertexAttribPointer(2, 4, GL_FLOAT, false, 40, 24)
            glDrawArrays(GL_TRIANGLES, 0, count)
        }
        // Highlighted parts (Mesh Boolean's two volumes), over their own surface: pulled forward so they win the depth test.
        highlight?.takeIf { (obj, data) -> obj == selected && data.isNotEmpty() }?.let { (obj, data) ->
            val model = toDraw.getOrNull(obj)?.second ?: return@let
            Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
            glUniformMatrix4fv(uMvp, 1, false, mvp, 0)
            glUniformMatrix4fv(uModel, 1, false, model, 0)
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().put(data)
            glEnable(GL_POLYGON_OFFSET_FILL)
            glPolygonOffset(-2f, -2f)
            glDepthFunc(GL_LEQUAL)
            buf.position(0); glVertexAttribPointer(0, 3, GL_FLOAT, false, 40, buf)
            buf.position(3); glVertexAttribPointer(1, 3, GL_FLOAT, false, 40, buf)
            buf.position(6); glVertexAttribPointer(2, 4, GL_FLOAT, false, 40, buf)
            glDrawArrays(GL_TRIANGLES, 0, data.size / 10)
            glDepthFunc(GL_LESS)
            glDisable(GL_POLYGON_OFFSET_FILL)
        }
        glDisableVertexAttribArray(2)
        glDepthMask(true)
        glDisable(GL_BLEND)

        // Gizmo at the selection's centre, drawn over the model so it stays grabbable.
        val c = gizmoCenter() ?: return
        cutPlane?.takeIf { gizmo == GIZMO_CUT }?.let { p ->
            // Cut plane: a translucent square through the object (Orca's flat shader), hidden where the part above it is in front.
            val size = cutPlaneSize()
            flat.use(proj); flat.model(view, frame(floatArrayOf(p[0], p[1], p[2]), floatArrayOf(p[3], p[4], p[5]), 0.01f, size))
            glBindBuffer(GL_ARRAY_BUFFER, cubeVbo)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glEnable(GL_BLEND)
            glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
            glDepthMask(false)
            flat.color(0.9f, 0.9f, 0.95f, 0.45f)
            glDrawArrays(GL_TRIANGLES, 0, cubeVertices)
            glDepthMask(true)
            glDisable(GL_BLEND)
        }
        glClear(GL_DEPTH_BUFFER_BIT)
        // Handles in Orca's gouraud_light shader, as GLGizmoBase::render_grabbers.
        val h = gouraudLight
        h.use(proj)
        h.set("emission_factor", 0.1f)
        glEnableVertexAttribArray(1)
        fun color(axis: Int) = (if (axis == activeHandle) floatArrayOf(1f, 0.9f, 0.1f) else if (axis == UNIFORM) floatArrayOf(0.75f, 0.75f, 0.75f) else AXIS_COLORS[axis]).also { h.color(it[0], it[1], it[2]) }
        fun attribs() {
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
        }
        fun draw(m: FloatArray, vertices: Int) {
            h.model(view, m)
            glDrawArrays(GL_TRIANGLES, 0, vertices)
        }
        // GL_LINES in Orca's flat shader (its grabber connections, the dial): world points, one colour.
        fun lines(points: FloatArray, rgb: FloatArray) {
            if (lineBuffer.capacity() < points.size)
                lineBuffer = ByteBuffer.allocateDirect(points.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            val buf = lineBuffer
            buf.clear(); buf.put(points); buf.position(0)
            flat.use(proj); flat.model(view, identity); flat.color(rgb[0], rgb[1], rgb[2])
            glBindBuffer(GL_ARRAY_BUFFER, 0)
            glDisableVertexAttribArray(1)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, buf)
            glLineWidth(1.5f * dp)
            glDrawArrays(GL_LINES, 0, points.size / 3)
            glEnableVertexAttribArray(1)
            h.use(proj)
        }
        fun cube(p: FloatArray, sizeMm: Float, up: FloatArray = floatArrayOf(0f, 0f, 1f)) {
            glBindBuffer(GL_ARRAY_BUFFER, cubeVbo); attribs()
            draw(frame(p, up, sizeMm, sizeMm), cubeVertices)
        }
        fun cone(base: FloatArray, dir: FloatArray, length: Float, radius: Float) {
            glBindBuffer(GL_ARRAY_BUFFER, coneVbo); attribs()
            draw(frame(base, dir, length, radius), coneVertices)
        }
        val yellow = floatArrayOf(1f, 0.9f, 0.1f)
        // The dragged rotation's dial (GLGizmoRotate render_scale, render_snap_radii, render_reference_radius): a circle,
        // a tick every 5° (longer every 10°), the 45° snap marks inside, and the line it turns from.
        dial?.let { d ->
            val pts = ArrayList<Float>()
            fun pt(r: Float, a: Double) = FloatArray(3) { d.center[it] + r * (cos(a).toFloat() * d.u[it] + sin(a).toFloat() * d.v[it]) }
            fun seg(r1: Float, r2: Float, a: Double) { pts.addAll(pt(r1, a).asList()); pts.addAll(pt(r2, a).asList()) }
            val r = d.radius
            for (i in 0 until 64) { pts.addAll(pt(r, 2 * Math.PI * i / 64).asList()); pts.addAll(pt(r, 2 * Math.PI * (i + 1) / 64).asList()) }
            for (i in 0 until 72) seg(r, r * (if (i % 2 == 0) 1.1f else 1.05f), 2 * Math.PI * i / 72)
            for (i in 0 until 8) seg(r / 3, 2 * r / 3, 2 * Math.PI * i / 8)
            seg(0f, r, 0.0)
            lines(pts.toFloatArray(), floatArrayOf(1f, 1f, 1f))
        }
        if (gizmo == GIZMO_ROTATE) {
            // GLGizmoRotate3D: a ring around each world axis, a grey line out to its cube grabber. The dragged one alone.
            val r = dial?.radius ?: ringRadius()
            for (g in grabbers()) {
                if (activeHandle >= 0 && activeHandle != g.axis) continue
                val c = g.pivot
                val (u, v) = ringFrames[g.axis]
                val m = FloatArray(16)
                Matrix.setIdentityM(m, 0)
                for (k in 0..2) { m[k] = u[k] * r; m[4 + k] = v[k] * r; m[8 + k] = (if (k == g.axis) 1f else 0f) * r; m[12 + k] = c[k] }
                glBindBuffer(GL_ARRAY_BUFFER, ringVbo); attribs()
                color(g.axis)
                draw(m, ringVertices)
                lines(c + g.pos, if (activeHandle == g.axis) yellow else floatArrayOf(0.6f, 0.6f, 0.6f))
                color(g.axis)
                cube(g.pos, 16 * mmPerDp(g.pos))
            }
            return
        }
        if (gizmo == GIZMO_BRIM) {
            // Orca draws each ear as a disc on the bed; here a ring of the ear's radius.
            val e = brimEars
            glBindBuffer(GL_ARRAY_BUFFER, ringVbo); attribs()
            h.color(0.1f, 0.6f, 0.95f)
            for (k in 0 until e.size / 4) {
                val r = e[4 * k + 3]
                draw(frame(floatArrayOf(e[4 * k], e[4 * k + 1], 0.05f), floatArrayOf(0f, 0f, 1f), r, r), ringVertices)
            }
            return
        }
        if (gizmo == GIZMO_MEASURE) {
            // Measure tool: the two selected features (first orange, second teal), and the measured distance in white.
            val (features, result, planes) = synchronized(lock) { Triple(measureFeatures, measureResult, measurePlaneVbos) }
            val s = arrowLength() * 0.04f
            val colors = listOf(floatArrayOf(0.95f, 0.45f, 0.15f), floatArrayOf(0.1f, 0.7f, 0.7f))
            // Snap rings at the touched face's corners: facing the camera, a fixed size on screen, over the model.
            val corners = measureCorners
            if (corners.isNotEmpty()) {
                val eye = eye()
                val mmPerPx = 2f * kotlin.math.tan(Math.toRadians(FOV_Y / 2.0)).toFloat() / height
                glBindBuffer(GL_ARRAY_BUFFER, ringVbo); attribs()
                glDisable(GL_DEPTH_TEST)
                for (k in 0 until corners.size / 3) {
                    val p = corners.copyOfRange(3 * k, 3 * k + 3)
                    val to = FloatArray(3) { eye[it] - p[it] }
                    val dist = kotlin.math.sqrt(to[0] * to[0] + to[1] * to[1] + to[2] * to[2])
                    if (dist < 1e-3f) continue
                    val r = markerPx * mmPerPx * dist
                    // Dark ring inside a white one: visible on light and dark faces alike.
                    h.color(1f, 1f, 1f)
                    draw(frame(p, FloatArray(3) { to[it] / dist }, r * 1.08f, r * 1.08f), ringVertices)
                    h.color(0.15f, 0.15f, 0.15f)
                    draw(frame(p, FloatArray(3) { to[it] / dist }, r, r), ringVertices)
                }
                glEnable(GL_DEPTH_TEST)
            }
            fun box(a: FloatArray, b: FloatArray, w: Float) {
                val d = FloatArray(3) { b[it] - a[it] }
                val len = kotlin.math.sqrt(d[0] * d[0] + d[1] * d[1] + d[2] * d[2])
                if (len < 1e-4f) return
                draw(frame(FloatArray(3) { (a[it] + b[it]) / 2 }, FloatArray(3) { d[it] / len }, len, w), cubeVertices)
            }
            val hover = measureHover
            (features + listOfNotNull(hover)).forEachIndexed { i, f ->
                val col = if (f === hover) floatArrayOf(1f, 0.85f, 0.1f) else colors[i]
                h.color(col[0], col[1], col[2])
                val p1 = f.copyOfRange(1, 4)
                val p2 = f.copyOfRange(4, 7)
                when (f[0].toInt()) {
                    1 -> { glBindBuffer(GL_ARRAY_BUFFER, cubeVbo); attribs(); draw(frame(p1, floatArrayOf(0f, 0f, 1f), 2 * s, 2 * s), cubeVertices) }
                    2 -> { glBindBuffer(GL_ARRAY_BUFFER, cubeVbo); attribs(); box(p1, p2, s) }
                    4 -> { glBindBuffer(GL_ARRAY_BUFFER, ringVbo); attribs(); draw(frame(p1, p2, f[7], f[7]), ringVertices) }
                    8 -> planes.getOrNull(i)?.takeIf { it.first != 0 }?.let { (vbo, n) ->
                        // A plane: translucent and unlit, in the flat shader.
                        flat.use(proj); flat.model(view, identity); flat.color(col[0], col[1], col[2], 0.6f)
                        glBindBuffer(GL_ARRAY_BUFFER, vbo); attribs()
                        glEnable(GL_BLEND); glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA)
                        glDrawArrays(GL_TRIANGLES, 0, n)
                        glDisable(GL_BLEND)
                        h.use(proj)
                    }
                }
            }
            result?.takeIf { it[2] != 0f }?.let { r ->
                glBindBuffer(GL_ARRAY_BUFFER, cubeVbo); attribs()
                h.color(0.1f, 0.1f, 0.1f)
                box(r.copyOfRange(4, 7), r.copyOfRange(7, 10), s * 0.5f)
            }
            return
        }
        cutPlane?.takeIf { gizmo == GIZMO_CUT }?.let { p ->
            val cc = cutConnectors
            if (cc.isNotEmpty()) {
                glBindBuffer(GL_ARRAY_BUFFER, ringVbo); attribs()
                h.color(0.95f, 0.45f, 0.15f)
                for (k in 0 until cc.size / 4)
                    draw(frame(floatArrayOf(cc[4 * k], cc[4 * k + 1], cc[4 * k + 2]), floatArrayOf(p[3], p[4], p[5]), cc[4 * k + 3], cc[4 * k + 3]), ringVertices)
            }
            // GLGizmoCut3D::render_cut_plane_grabbers: a stalk along the normal with a sphere on top, and at the top a pair
            // of cones for each tilt (red: about the plane's X axis, green: about its Y); for a dovetail, a blue sphere
            // to turn the plane about its normal and grabbers to slide it along its X (and Y). The dragged one is
            // highlighted and alone, as in Orca.
            val g = cutGrabbers(p)
            fun shown(handle: Int) = activeHandle < 0 || activeHandle == handle
            fun tint(handle: Int, rgb: FloatArray) = (if (activeHandle == handle) yellow else rgb).let { h.color(it[0], it[1], it[2]) }
            val grey = floatArrayOf(0.6f, 0.6f, 0.6f)
            val planeColour = floatArrayOf(0.8f, 0.8f, 0.85f)
            if (shown(CUT_MOVE)) {
                lines(g.center + g.top, if (activeHandle == CUT_MOVE) yellow else grey)
                tint(CUT_MOVE, grey)
                glBindBuffer(GL_ARRAY_BUFFER, sphereVbo); attribs()
                draw(frame(g.top, g.n, g.size, g.size), sphereVertices)
            }
            for (handle in listOf(CUT_ROTATE_X, CUT_ROTATE_Y)) {
                if (!shown(handle)) continue
                if (activeHandle == handle) lines(g.center + g.top, AXIS_COLORS[handle - 1])
                tint(handle, AXIS_COLORS[handle - 1])
                for ((base, dir) in g.cones(handle)) cone(base, dir, 1.8f * g.size, 0.75f * g.size)
            }
            if (g.dovetail > 0 && shown(CUT_ROTATE_Z)) {
                val s = 0.75f * g.size
                if (activeHandle == CUT_ROTATE_Z) {
                    lines(g.center + g.turn, grey)
                    tint(CUT_ROTATE_Z, AXIS_COLORS[2])
                    for (k in listOf(1f, -1f)) cone(g.at(g.x, k * 1.25f * s, g.turn), FloatArray(3) { k * g.x[it] }, 1.8f * s, 0.75f * s)
                }
                tint(CUT_ROTATE_Z, if (activeHandle == CUT_ROTATE_Z) AXIS_COLORS[2] else planeColour)
                glBindBuffer(GL_ARRAY_BUFFER, sphereVbo); attribs()
                draw(frame(g.turn, g.n, s, s), sphereVertices)
            }
            for ((handle, d) in listOf(CUT_MOVE_X to g.x, CUT_MOVE_Y to g.y)) {
                if (g.dovetail < (if (handle == CUT_MOVE_X) 1 else 2) || !shown(handle)) continue
                val at = g.slide(d)
                lines(g.center + at, grey)
                tint(handle, if (activeHandle == handle) AXIS_COLORS[handle - CUT_MOVE_X] else planeColour)
                cube(at, g.size, g.n)
                cone(g.at(d, g.size, at), d, 1.8f * g.size, 0.5f * g.size)
            }
            return
        }
        if (gizmo == GIZMO_SCALE) {
            // GLGizmoScale3D: cubes on the box (X and Y at both sides, Z on top, grey uniform ones at the bottom corners)
            // and the bottom outline through the corners. The dragged one highlighted.
            val gs = grabbers()
            if (gs.size == 9) for ((a, b, k) in listOf(Triple(5, 6, 1), Triple(6, 7, 1), Triple(7, 8, 0), Triple(8, 5, 0)))
                lines(gs[a].pos + gs[b].pos, AXIS_COLORS[k])
            val up = localAxis(2)
            gs.forEachIndexed { i, gr ->
                val rgb = if (i == activeHandle) yellow else if (gr.axis == UNIFORM) floatArrayOf(0.75f, 0.75f, 0.75f) else AXIS_COLORS[gr.axis]
                h.color(rgb[0], rgb[1], rgb[2])
                cube(gr.pos, 16 * mmPerDp(gr.pos), up)
            }
            return
        }
        if (gizmo != GIZMO_MOVE) return // Simplify, Boolean: no handles, as in Orca
        // GLGizmoMove3D: a line from the centre to each axis's grabber, a cone (PosZ extension: 9 dp wide, 24 long).
        for (g in grabbers()) {
            val dir = floatArrayOf(0f, 0f, 0f).also { it[g.axis] = 1f }
            lines(g.pivot + g.pos, if (activeHandle == g.axis) yellow else AXIS_COLORS[g.axis])
            color(g.axis)
            val mm = mmPerDp(g.pos)
            cone(g.pos, dir, 24 * mm, 9 * mm)
        }
    }

    /** lines()'s client-side vertices, kept between frames (grown as needed). GL thread. */
    private var lineBuffer: FloatBuffer = ByteBuffer.allocateDirect(4).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** upload()'s staging buffer: 4 MB, reused. GL thread. */
    private val staging: FloatBuffer = ByteBuffer.allocateDirect(4 shl 20).order(ByteOrder.nativeOrder()).asFloatBuffer()

    /** A VBO of [data], copied in [staging]-sized pieces: a whole second copy of a multi-million-triangle mesh (200+ MB) does
     *  not fit in the app's heap next to [data]. */
    private fun upload(data: FloatArray): Int {
        val id = IntArray(1).also { glGenBuffers(1, it, 0) }[0]
        glBindBuffer(GL_ARRAY_BUFFER, id)
        glBufferData(GL_ARRAY_BUFFER, data.size * 4, null, GL_STATIC_DRAW)
        var at = 0
        while (at < data.size) {
            val n = minOf(staging.capacity(), data.size - at)
            staging.clear(); staging.put(data, at, n); staging.position(0)
            glBufferSubData(GL_ARRAY_BUFFER, at * 4, n * 4, staging)
            at += n
        }
        return id
    }

    /** A plate texture as Orca's PartPlateList::load_logo_texture: SVG rasterized at up to 2048 px, PNG as is; mipmapped. */
    private fun loadTexture(path: String): Int {
        val maxSize = IntArray(1).also { glGetIntegerv(GL_MAX_TEXTURE_SIZE, it, 0) }[0]
        val (w, h, rgba) = if (path.endsWith(".svg", ignoreCase = true)) {
            val px = Native.rasterizeSvg(path, minOf(maxSize, 2048)) ?: return 0
            Triple(px[0], px[1], ByteBuffer.allocateDirect((px.size - 2) * 4).order(ByteOrder.LITTLE_ENDIAN).also { it.asIntBuffer().put(px, 2, px.size - 2) })
        } else {
            val bmp = android.graphics.BitmapFactory.decodeFile(path) ?: return 0
            val argb = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
            val out = ByteBuffer.allocateDirect(argb.size * 4)
            for (c in argb) out.put((c shr 16).toByte()).put((c shr 8).toByte()).put(c.toByte()).put((c ushr 24).toByte())
            Triple(bmp.width, bmp.height, out).also { bmp.recycle() }
        }
        rgba.position(0)
        val id = IntArray(1).also { glGenTextures(1, it, 0) }[0]
        glBindTexture(GL_TEXTURE_2D, id)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_RGBA, w, h, 0, GL_RGBA, GL_UNSIGNED_BYTE, rgba)
        glGenerateMipmap(GL_TEXTURE_2D)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, GL_LINEAR_MIPMAP_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
        glBindTexture(GL_TEXTURE_2D, 0)
        return id
    }

    /** The app's own shader (VERTEX, FRAGMENT). */
    private fun buildProgram(): Int {
        fun shader(type: Int, src: String): Int = glCreateShader(type).also {
            glShaderSource(it, src)
            glCompileShader(it)
            val ok = IntArray(1).also { s -> glGetShaderiv(it, GL_COMPILE_STATUS, s, 0) }
            check(ok[0] != 0) { glGetShaderInfoLog(it) }
        }
        val p = glCreateProgram()
        glAttachShader(p, shader(GL_VERTEX_SHADER, VERTEX))
        glAttachShader(p, shader(GL_FRAGMENT_SHADER, FRAGMENT))
        glLinkProgram(p)
        val ok = IntArray(1).also { glGetProgramiv(p, GL_LINK_STATUS, it, 0) }
        check(ok[0] != 0) { glGetProgramInfoLog(p) }
        return p
    }

    companion object {
        const val FOV_Y = 40f
        /** GPU time a moving preview frame aims to stay under: 60 frames a second with room for the rest. */
        private const val FRAME_MS = 12f
        /** Vertex attribute slot of texture coordinates (Orca's v_tex_coord, as Native.shaderProgram binds it). */
        private const val ATTR_TEX = 2
        /** Selection: light orange, not green/blue, so it does not read as a gizmo axis. */
        private val SELECTED = floatArrayOf(1.0f, 0.78f, 0.45f)
        /** GLGizmoCut3D's UPPER_PART_COLOR and LOWER_PART_COLOR. */
        private val CUT_UPPER = floatArrayOf(0f, 1f, 1f)
        private val CUT_LOWER = floatArrayOf(1f, 0f, 1f)
        val AXIS_COLORS = arrayOf(floatArrayOf(0.85f, 0.15f, 0.15f), floatArrayOf(0.15f, 0.7f, 0.2f), floatArrayOf(0.15f, 0.35f, 0.9f))

        /** Model matrix placing the unit cube (centred, side 1) at [c], [along] mm along unit [d] and [across] mm wide. */
        fun frame(c: FloatArray, d: FloatArray, along: Float, across: Float): FloatArray {
            // Any unit vector not parallel to d, then two perpendiculars.
            val h = if (kotlin.math.abs(d[2]) < 0.9f) floatArrayOf(0f, 0f, 1f) else floatArrayOf(1f, 0f, 0f)
            fun cross(a: FloatArray, b: FloatArray) = floatArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
            fun unit(v: FloatArray) = kotlin.math.sqrt(v[0] * v[0] + v[1] * v[1] + v[2] * v[2]).let { n -> FloatArray(3) { v[it] / n } }
            val e1 = unit(cross(d, h))
            val e2 = cross(d, e1)
            return floatArrayOf(e1[0] * across, e1[1] * across, e1[2] * across, 0f, e2[0] * across, e2[1] * across, e2[2] * across, 0f,
                d[0] * along, d[1] * along, d[2] * along, 0f, c[0], c[1], c[2], 1f)
        }

        /** The excluded area's triangles ([area]: x,y from the bed's corner) laid on plate [b], just above the bed. */
        fun excludeTriangles(area: FloatArray, b: FloatArray) =
            FloatArray(area.size / 2 * 3) { k -> when (k % 3) { 0 -> b[0] + area[k / 3 * 2]; 1 -> b[1] + area[k / 3 * 2 + 1]; else -> 0.01f } }

        /** Bed outline plus a line every 10 mm, as x,y,z line pairs. */
        fun gridLines(b: FloatArray): FloatArray {
            val out = ArrayList<Float>()
            for (axis in 0..1) {
                val lo = b[axis]; val hi = b[axis + 2]
                val (oLo, oHi) = b[1 - axis] to b[3 - axis]
                val lines = listOf(lo, hi) + generateSequence(kotlin.math.ceil(lo / 10f) * 10f) { it + 10f }.takeWhile { it < hi }
                for (v in lines) out += if (axis == 0) listOf(v, oLo, 0f, v, oHi, 0f) else listOf(oLo, v, 0f, oHi, v, 0f)
            }
            return out.toFloatArray()
        }

        /** Distance in pixels from point p to segment a-b. */
        fun segmentDistance(px: Float, py: Float, ax: Float, ay: Float, bx: Float, by: Float): Float {
            val dx = bx - ax
            val dy = by - ay
            val len2 = dx * dx + dy * dy
            val t = if (len2 < 1e-6f) 0f else (((px - ax) * dx + (py - ay) * dy) / len2).coerceIn(0f, 1f)
            return kotlin.math.hypot(px - (ax + t * dx), py - (ay + t * dy))
        }
        /** The app's own shader, for what has a colour per vertex (volume overlays, Mesh Boolean's highlight). */
        const val VERTEX = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNrm;
layout(location = 2) in vec4 aColor;
uniform mat4 uMvp;
uniform mat4 uModel;
out vec3 vN;
out vec4 vColor;
void main() { vN = mat3(uModel) * aNrm; vColor = aColor; gl_Position = uMvp * vec4(aPos, 1.0); }
"""
        const val FRAGMENT = """#version 300 es
precision mediump float;
in vec3 vN;
in vec4 vColor;
out vec4 outColor;
void main() {
    float d = abs(dot(normalize(vN), normalize(vec3(0.3, 0.5, 1.0))));
    outColor = vec4(vColor.rgb * (0.35 + 0.65 * d), vColor.a);
}
"""
    }
}

/** The scale gizmo's uniform (corner) handle, after the X, Y, Z handles 0..2. */
const val UNIFORM = 3
/** The cut gizmo's handles: the stalk and sphere (slide the plane along its normal), the cones turning it about its X and Y axes. */
const val CUT_MOVE = 0
const val CUT_ROTATE_X = 1
const val CUT_ROTATE_Y = 2
/** Dovetail only: turn the plane about its normal, slide it along its own X or Y. */
const val CUT_ROTATE_Z = 3
const val CUT_MOVE_X = 4
const val CUT_MOVE_Y = 5
