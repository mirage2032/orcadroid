package app.orcadroid

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Touch mapping of Orca's mouse controls:
 *  1 finger on empty space    -> orbit (left-drag)
 *  1 finger on selected object -> slide it on the bed (move gizmo)
 *  2 fingers                  -> pan + pinch zoom (right/middle drag, wheel), selection or not: objects change
 *                                only through the tools' handles and panels
 *  tap                        -> select / deselect (click)
 *  double tap                 -> fit view
 *  long press                 -> add the object to the selection, or take it away (Orca's Ctrl+click), haptic;
 *                                on empty space Orca's right-click menu
 */
@SuppressLint("ViewConstructor")
class ModelView(context: Context, private val scene: Scene) : GLSurfaceView(context) {
    /** A long press on empty space, at view pixels: Orca's right-click menu there. */
    var onEmptyLongPress: ((Float, Float) -> Unit)? = null
    /** A long press on object [obj] outside a multi-selection: Orca's right click on an object. */
    var onObjectLongPress: ((obj: Int, x: Float, y: Float) -> Unit)? = null
    private val renderer = scene.renderer
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private enum class Mode { NONE, ORBIT, PAN, DRAG_OBJECT, DRAG_AXIS, DRAG_ROTATE, DRAG_SCALE, DRAG_CUT, DRAG_TOWER, TWO_FINGER, AIM, PAINT }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    // Gesture start values.
    private var axis = -1
    /** The grabber taken (Renderer.axisAt): the axis itself for move and rotate, an index for scale, CUT_* for cut. */
    private var handle = -1
    /** A scale grabber's place when the finger went down. */
    private var startGrabber: FloatArray? = null
    /** A rotation drag's dial and the finger's angle on it when it went down. */
    private var dial: ModelRenderer.Dial? = null
    private var startAngle = 0f
    /** The cut plane's rotation (rx, ry, rz) when the finger went down. */
    private var startRotation = FloatArray(3)
    private var startPose: Pose? = null
    private var startCenter: FloatArray? = null
    /** The cut plane (Renderer.cutPlane) when the finger went down. */
    private var startCut: FloatArray? = null
    /** Group gestures: each member's transform when the finger went down; null with one object selected. */
    private var groupStarts: Map<Int, FloatArray>? = null
    private var startSpan = 1f
    private var startDistance = 1f
    private var lastCx = 0f
    private var lastCy = 0f

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (renderer.preview) return true // toolpaths are not selectable
            if (renderer.gizmo == GIZMO_MEASURE && scene.selected >= 0) { scene.measureTap(e.x, e.y); return true }
            if (renderer.gizmo == GIZMO_TEXT && scene.selected >= 0) { scene.textTap(e.x, e.y); return true }
            if (renderer.gizmo == GIZMO_SVG && scene.selected >= 0) { scene.svgTap(e.x, e.y); return true }
            if (renderer.gizmo == GIZMO_BRIM && scene.selected >= 0) { scene.brimTap(e.x, e.y); return true }
            if (renderer.gizmo == GIZMO_CUT && scene.selected >= 0 && scene.editingConnectors) { scene.cutTap(e.x, e.y); return true }
            if (renderer.gizmo == GIZMO_FLATTEN && scene.selected >= 0) { scene.flattenTap(e.x, e.y); return true }
            if (renderer.axisAt(e.x, e.y) >= 0) return true // a tap on a gizmo arrow keeps the selection
            val hit = renderer.pick(e.x, e.y)
            if (isPaintGizmo(renderer.gizmo) && hit == scene.selected) return true // the tap painted (or filled) there
            // A tap selects just that object (a group goes back to one); tapping the lone selected object deselects.
            scene.select(if (hit == scene.selected && scene.group.isEmpty()) -1 else hit)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            renderer.fitView()
            requestRender()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (moved || renderer.preview) return
            // Measure: hold, slide onto a corner or edge (highlighted as it would be picked), lift to pick it.
            if (renderer.gizmo == GIZMO_MEASURE && scene.selected >= 0) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                mode = Mode.AIM
                scene.measureAim(e.x, e.y)
                return
            }
            val hit = renderer.pick(e.x, e.y)
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
            // On an object: its menu, or while several are selected, add or remove it (the menu's "Select multiple" starts that).
            if (hit >= 0) onObjectLongPress.takeIf { scene.group.isEmpty() }?.invoke(hit, e.x, e.y) ?: scene.toggleInGroup(hit)
            else onEmptyLongPress?.invoke(e.x, e.y) // Orca's right click on empty space
        }
    })

    init {
        setEGLContextClientVersion(3)
        // 24-bit depth as Orca's canvas: 16 bits fight over the 0.45 mm between a bed model and the grid. MSAA at the
        // Graphics preference's samples (Orca's "opengl_antialiasing_samples", read at start as Orca does), fewer when the
        // device has no such surface.
        val msaa = renderer.graphics.msaa
        setEGLConfigChooser { egl, display ->
            fun choose(samples: Int): javax.microedition.khronos.egl.EGLConfig? {
                val e = javax.microedition.khronos.egl.EGL10.EGL_NONE
                val attrs = intArrayOf(0x3024, 8, 0x3023, 8, 0x3022, 8, 0x3021, 8, 0x3025, 24, 0x3040, 0x40) + // RGBA, depth, ES 3
                    (if (samples > 0) intArrayOf(0x3032, 1, 0x3031, samples) else intArrayOf()) + e // sample buffers, samples
                val n = IntArray(1)
                val configs = arrayOfNulls<javax.microedition.khronos.egl.EGLConfig>(64)
                if (!egl.eglChooseConfig(display, attrs, configs, configs.size, n)) return null
                // Exactly 8 bits per channel, as the size chooser GLSurfaceView had: EGL sorts deeper colours first.
                val v = IntArray(1)
                fun attr(c: javax.microedition.khronos.egl.EGLConfig, a: Int) = if (egl.eglGetConfigAttrib(display, c, a, v)) v[0] else -1
                return configs.take(n[0]).filterNotNull().firstOrNull { c -> listOf(0x3024, 0x3023, 0x3022, 0x3021).all { attr(c, it) == 8 } }
            }
            generateSequence(msaa.takeIf { it >= 2 }) { (it / 2).takeIf { s -> s >= 2 } }.firstNotNullOfOrNull { choose(it) }
                ?: choose(0) ?: error("No 8-bit RGBA surface with a 24-bit depth buffer")
        }
        preserveEGLContextOnPause = true // keep meshes on the GPU across app switches where the driver allows
        setRenderer(renderer)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        detector.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x; downY = e.y; lastX = e.x; lastY = e.y
                moved = false
                // Gizmo arrows win over the object: they sit on top of it.
                // While placing connectors the plane takes taps, not drags (Orca: no plane drag while editing them).
                axis = if (scene.selected >= 0) renderer.axisAt(e.x, e.y, cutPlaneMoves = !scene.editingConnectors) else -1
                // Mouse: right or middle drag pans, like Orca on the desktop.
                val panButtons = e.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY)
                if (panButtons != 0) axis = -1
                if (isPaintGizmo(renderer.gizmo)) axis = -1
                mode = when {
                    panButtons != 0 -> Mode.PAN
                    // Painting: a finger on the object paints, elsewhere it turns the view (Orca: left drag paints).
                    isPaintGizmo(renderer.gizmo) -> if (scene.paintStart(e.x, e.y)) Mode.PAINT else Mode.ORBIT
                    axis >= 0 && renderer.gizmo == GIZMO_CUT -> Mode.DRAG_CUT
                    renderer.gizmo == GIZMO_CUT || renderer.gizmo == GIZMO_MEASURE || renderer.gizmo == GIZMO_TEXT || renderer.gizmo == GIZMO_SVG || renderer.gizmo == GIZMO_BRIM || renderer.gizmo == GIZMO_FLATTEN ||
                        renderer.gizmo == GIZMO_SIMPLIFY || renderer.gizmo == GIZMO_BOOLEAN -> Mode.ORBIT // the object stays put
                    axis >= 0 && renderer.gizmo == GIZMO_ROTATE -> Mode.DRAG_ROTATE
                    axis >= 0 && renderer.gizmo == GIZMO_SCALE -> Mode.DRAG_SCALE
                    axis >= 0 -> Mode.DRAG_AXIS
                    scene.selected >= 0 && renderer.pick(e.x, e.y) in scene.members -> Mode.DRAG_OBJECT
                    // Orca: the prime tower is dragged straight away; an object in front of it wins.
                    renderer.wipeTowerAt(e.x, e.y) && renderer.pick(e.x, e.y) < 0 -> Mode.DRAG_TOWER
                    else -> Mode.ORBIT
                }
                towerStart = if (mode == Mode.DRAG_TOWER) renderer.wipeTower?.copyOf() else null
                if (mode == Mode.DRAG_TOWER) { renderer.wipeTowerActive = true; requestRender() }
                startPose = scene.pose
                groupStarts = if (scene.group.isNotEmpty()) scene.groupMatrices() else null
                startCenter = if (renderer.gizmo == GIZMO_CUT) scene.cutCenter?.copyOf() else renderer.gizmoCenter()
                startCut = renderer.cutPlane?.copyOf()
                startRotation = floatArrayOf(scene.cutRx, scene.cutRy, scene.cutRz)
                handle = axis
                if (mode == Mode.DRAG_SCALE) renderer.grabbers().getOrNull(handle)?.let { g ->
                    axis = g.axis; startCenter = g.pivot; startGrabber = g.pos
                }
                dial = if (mode == Mode.DRAG_ROTATE || mode == Mode.DRAG_CUT) renderer.dialFor(handle) else null
                dial?.let { d -> renderer.ray(e.x, e.y).let { (o, dir) -> d.at(o, dir) }?.let { startAngle = it.first } ?: run { dial = null } }
                renderer.dial = dial
                if (handle >= 0) { renderer.activeHandle = handle; requestRender() }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                if (mode == Mode.PAINT) scene.paintStop() // a second finger turns a stroke into a view gesture
                mode = Mode.TWO_FINGER
                moved = true
                startSpan = span(e).coerceAtLeast(1f); lastSpan = span(e)
                startDistance = renderer.distance
                lastCx = (e.getX(0) + e.getX(1)) / 2
                lastCy = (e.getY(0) + e.getY(1)) / 2
            }
            MotionEvent.ACTION_MOVE -> {
                if (mode == Mode.AIM) { scene.measureAim(e.x, e.y); return true }
                if (mode == Mode.PAINT) { scene.paintMove(e.x, e.y); return true }
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) moved = true
                if (moved) onMove(e)
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_POINTER_UP -> endGesture() // lifting one of two fingers ends the gesture
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (mode == Mode.AIM) scene.measureAimEnd(commit = e.actionMasked == MotionEvent.ACTION_UP)
                endGesture()
            }
        }
        return true
    }

    /** Mouse wheel zooms; the button events are taken so a right click is not turned into Back. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val g = renderer.graphics
                val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL) * if (g.reverseZoom) -1f else 1f
                zoomTo(renderer.distance * (1f - 0.1f * v), e.x, e.y)
                renderer.moving = true
                removeCallbacks(settle); postDelayed(settle, SETTLE_MS) // the wheel has no "up": full quality once it rests
                requestRender()
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> return true
        }
        return super.onGenericMotionEvent(e)
    }

    private var towerStart: FloatArray? = null
    private var lastSpan = 0f // two fingers' spread at the last move, to tell a resting pinch from a moving one

    /**
     * Draws in full again once the view stops moving (the preview draws coarser while it moves): at the end of the
     * gesture, or when a held finger rests for [SETTLE_MS].
     */
    private val settle = Runnable { renderer.moving = false; requestRender() }
    private companion object { const val SETTLE_MS = 150L }

    private fun endGesture() {
        if (renderer.moving) { removeCallbacks(settle); settle.run() }
        if (mode == Mode.DRAG_TOWER) {
            renderer.wipeTowerActive = false
            renderer.wipeTower?.let { t -> if (moved) scene.moveWipeTower(t[0], t[1]) }
            requestRender()
        }
        if (mode == Mode.PAINT) scene.paintStop()
        mode = Mode.NONE
        if (renderer.activeHandle >= 0 || renderer.dial != null) {
            renderer.activeHandle = -1; renderer.dial = null; renderer.gizmoAngle = 0f; requestRender()
        }
    }

    /** A rotation drag's angle: the finger's on the dial now less where it went down, snapped by its distance. */
    private fun turned(e: MotionEvent): Float? {
        val d = dial ?: return null
        val (o, dir) = renderer.ray(e.x, e.y)
        val (angle, distance) = d.at(o, dir) ?: return null
        return d.snap(angle - startAngle, distance)
    }

    private fun onMove(e: MotionEvent) {
        if (mode == Mode.ORBIT || mode == Mode.PAN || mode == Mode.TWO_FINGER) {
            // A resting finger still reports sub-pixel moves: only a real move counts, so the full frame stays.
            val real = if (mode == Mode.TWO_FINGER) e.pointerCount >= 2 && (abs(span(e) - lastSpan) +
                abs((e.getX(0) + e.getX(1)) / 2 - lastCx) + abs((e.getY(0) + e.getY(1)) / 2 - lastCy) > 1.5f)
            else abs(e.x - lastX) + abs(e.y - lastY) > 1.5f
            if (mode == Mode.TWO_FINGER && e.pointerCount >= 2) lastSpan = span(e)
            if (real) {
                renderer.moving = true
                removeCallbacks(settle); postDelayed(settle, SETTLE_MS)
            }
        }
        when (mode) {
            Mode.ORBIT -> {
                val k = 0.3f * renderer.graphics.orbitMult // Orca's "camera_orbit_mult"
                renderer.yaw -= (e.x - lastX) * k
                renderer.pitch = (renderer.pitch + (e.y - lastY) * k).coerceIn(-89f, 89f)
            }
            Mode.PAN -> pan(e.x - lastX, e.y - lastY)
            Mode.DRAG_OBJECT -> {
                // Screen-aligned: finger left/right = camera right, finger up/down = away from/toward the camera,
                // at one constant mm-per-pixel rate. A bed-plane hit test explodes at shallow camera angles.
                val p = startPose ?: return
                val c = renderer.gizmoCenter() ?: return
                val yaw = Math.toRadians(renderer.yaw.toDouble())
                val right = floatArrayOf(-sin(yaw).toFloat(), cos(yaw).toFloat(), 0f)
                val away = floatArrayOf(-cos(yaw).toFloat(), -sin(yaw).toFloat(), 0f)
                val s = renderer.screenPerMm(c, right)
                val mmPerPx = 1f / hypot(s[0], s[1]).coerceAtLeast(1e-3f)
                val dx = (e.x - downX) * mmPerPx
                val dy = -(e.y - downY) * mmPerPx
                val mx = dx * right[0] + dy * away[0]
                val my = dx * right[1] + dy * away[1]
                groupStarts?.let { g -> scene.applyGroup(g, GroupXf.move(mx, my, 0f)); return }
                scene.applyPose(p.copy(x = p.x + mx, y = p.y + my))
            }
            Mode.DRAG_TOWER -> {
                // As objects: screen-aligned at a constant mm-per-pixel rate.
                val t = towerStart ?: return
                val c = floatArrayOf(t[0] + t[2] / 2, t[1] + t[3] / 2, 0f)
                val yaw = Math.toRadians(renderer.yaw.toDouble())
                val right = floatArrayOf(-sin(yaw).toFloat(), cos(yaw).toFloat(), 0f)
                val away = floatArrayOf(-cos(yaw).toFloat(), -sin(yaw).toFloat(), 0f)
                val s = renderer.screenPerMm(c, right)
                val mmPerPx = 1f / hypot(s[0], s[1]).coerceAtLeast(1e-3f)
                val dx = (e.x - downX) * mmPerPx
                val dy = -(e.y - downY) * mmPerPx
                renderer.wipeTower = t.copyOf().also { it[0] += dx * right[0] + dy * away[0]; it[1] += dx * right[1] + dy * away[1] }
            }
            Mode.DRAG_AXIS -> {
                // Move along one world axis by the finger's travel along that axis's on-screen direction.
                val p = startPose ?: return
                val c = renderer.gizmoCenter() ?: return
                val s = renderer.screenPerMm(c, floatArrayOf(0f, 0f, 0f).also { it[axis] = 1f })
                val len2 = s[0] * s[0] + s[1] * s[1]
                if (len2 < 0.01f) return // axis points at the camera: no usable screen direction
                val t = ((e.x - downX) * s[0] + (e.y - downY) * s[1]) / len2
                groupStarts?.let { g ->
                    scene.applyGroup(g, GroupXf.move(if (axis == 0) t else 0f, if (axis == 1) t else 0f, if (axis == 2) t else 0f), allowSink = axis == 2)
                    return
                }
                scene.applyPose(
                    when (axis) {
                        0 -> p.copy(x = p.x + t)
                        1 -> p.copy(y = p.y + t)
                        else -> p.copy(z = p.z + t)
                    },
                    allowSink = axis == 2,
                )
            }
            Mode.DRAG_CUT -> {
                val c = startCenter ?: return
                val start = startCut ?: return
                if (handle == CUT_ROTATE_X || handle == CUT_ROTATE_Y || handle == CUT_ROTATE_Z) {
                    // GLGizmoCut3D::dragging_grabber_rotation: the finger's point on the plane across the turning axis
                    // sets the angle (the cone follows it), snapped near the dial's marks; the plane turns about its own
                    // axis from where it was. Measured from where the finger went down (Orca from the grabber's rest
                    // direction, a small jump at the start).
                    val theta = turned(e) ?: return
                    val r = Transform.rotateLocal(startRotation, handle - CUT_ROTATE_X, theta)
                    scene.setCut(c, r[0], r[1], r[2])
                    return
                }
                // The sphere, stalk or plane slide the plane along its normal; a dovetail's slide grabbers along its X
                // or Y: by the finger's travel along that direction on screen.
                val d = when (handle) { CUT_MOVE_X -> start.copyOfRange(6, 9); CUT_MOVE_Y -> start.copyOfRange(9, 12); else -> start.copyOfRange(3, 6) }
                val s = renderer.screenPerMm(c, d)
                val len2 = s[0] * s[0] + s[1] * s[1]
                if (len2 < 0.01f) return
                val t = ((e.x - downX) * s[0] + (e.y - downY) * s[1]) / len2
                scene.setCut(FloatArray(3) { c[it] + d[it] * t }, scene.cutRx, scene.cutRy)
            }
            Mode.DRAG_ROTATE -> {
                // GLGizmoRotate::on_dragging: the finger's point on the ring's plane sets the angle, snapped near the dial's
                // marks; turned about the world axis through the box centre (from where the finger went down).
                val p = startPose ?: return
                val c = startCenter ?: return
                val theta = turned(e) ?: return
                renderer.gizmoAngle = theta
                // A group turns as one about its common centre: each member turned, and carried round it.
                groupStarts?.let { g -> scene.applyGroup(g, GroupXf.rotate(c, axis, theta)); return }
                val r = Transform.rotateWorld(p, axis, theta)
                // Orca turns about the bounding box centre; the instance origin may be elsewhere.
                val off = Transform.rotateVector(floatArrayOf(p.x - c[0], p.y - c[1], p.z - c[2]), axis, theta)
                scene.applyPose(r.copy(x = c[0] + off[0], y = c[1] + off[1], z = c[2] + off[2]))
            }
            Mode.DRAG_SCALE -> {
                // Scale along the object's own axis (all three at a corner) by how far the finger moved along the line
                // from the box centre to the grabber, about the centre, as GLGizmoScale3D without Ctrl.
                val p = startPose ?: return
                val c = startCenter ?: return
                val cp = renderer.project(c)
                val d = renderer.localAxis(axis)
                val h = renderer.project(startGrabber ?: return).let { q -> floatArrayOf(q[0] - cp[0], q[1] - cp[1]) }
                val h2 = h[0] * h[0] + h[1] * h[1]
                if (h2 < 1f) return // the grabber is over the centre on screen
                val start = ((downX - cp[0]) * h[0] + (downY - cp[1]) * h[1]).coerceAtLeast(0.2f * h2)
                val ratio = (((e.x - cp[0]) * h[0] + (e.y - cp[1]) * h[1]) / start).coerceIn(0.01f, 100f)
                // A group stretches along the dragged world axis about its centre, as Orca (rotated members skew).
                if (axis == UNIFORM) { // Orca's corner handles: all three axes together, about the centre
                    groupStarts?.let { g -> scene.applyGroup(g, GroupXf.scale(c, ratio, ratio, ratio)); return }
                    val r = ratio.coerceIn(0.001f / minOf(p.sx, p.sy, p.sz), 100f / maxOf(p.sx, p.sy, p.sz))
                    scene.applyPose(p.copy(sx = p.sx * r, sy = p.sy * r, sz = p.sz * r,
                        x = c[0] + (p.x - c[0]) * r, y = c[1] + (p.y - c[1]) * r, z = c[2] + (p.z - c[2]) * r))
                    return
                }
                groupStarts?.let { g ->
                    val k = FloatArray(3) { if (it == axis) ratio else 1f }
                    scene.applyGroup(g, GroupXf.scale(c, k[0], k[1], k[2]))
                    return
                }
                val s = floatArrayOf(p.sx, p.sy, p.sz).also { it[axis] = (it[axis] * ratio).coerceIn(0.001f, 100f) }
                // Stretch about the bounding box centre: move the origin along the axis by the same ratio.
                val v = floatArrayOf(p.x - c[0], p.y - c[1], p.z - c[2])
                val along = (v[0] * d[0] + v[1] * d[1] + v[2] * d[2]) * (s[axis] / floatArrayOf(p.sx, p.sy, p.sz)[axis] - 1f)
                scene.applyPose(p.copy(sx = s[0], sy = s[1], sz = s[2], x = p.x + along * d[0], y = p.y + along * d[1], z = p.z + along * d[2]))
            }
            Mode.TWO_FINGER -> if (e.pointerCount >= 2) {
                val cx = (e.getX(0) + e.getX(1)) / 2
                val cy = (e.getY(0) + e.getY(1)) / 2
                zoomTo(startDistance / (span(e) / startSpan), cx, cy)
                pan(cx - lastCx, cy - lastCy)
                lastCx = cx; lastCy = cy
            }
            Mode.NONE, Mode.AIM, Mode.PAINT -> {} // aiming and painting are handled in onTouchEvent
        }
        requestRender()
    }

    /**
     * Zooms to [distance]; with Orca's "Zoom to mouse position" the point under ([x], [y]) (the pointer, or the pinch's
     * centre) stays there, else the view's centre does.
     */
    private fun zoomTo(distance: Float, x: Float, y: Float) {
        val old = renderer.distance
        renderer.distance = distance.coerceIn(10f, 5000f)
        if (!renderer.graphics.zoomToMouse) return
        // At the new distance a pixel spans r times the millimetres: what sat o pixels from the centre now sits o / r.
        val r = renderer.distance / old
        val ox = x - width / 2f; val oy = y - height / 2f
        pan(ox - ox / r, oy - oy / r)
    }

    /** Moves the orbit target in the camera's screen plane. */
    private fun pan(dx: Float, dy: Float) {
        val k = renderer.distance / height * 0.75f // mm per pixel, roughly, at the target
        val yaw = Math.toRadians(renderer.yaw.toDouble())
        val pitch = Math.toRadians(renderer.pitch.toDouble())
        // Camera right vector and screen-up vector projected into the world.
        val rightX = -sin(yaw).toFloat()
        val rightY = cos(yaw).toFloat()
        val upX = (-sin(pitch) * cos(yaw)).toFloat()
        val upY = (-sin(pitch) * sin(yaw)).toFloat()
        val upZ = cos(pitch).toFloat()
        renderer.target[0] -= (rightX * dx - upX * dy) * k
        renderer.target[1] -= (rightY * dx - upY * dy) * k
        renderer.target[2] += upZ * dy * k
    }

    private fun span(e: MotionEvent) = hypot(e.getX(1) - e.getX(0), e.getY(1) - e.getY(0))
}
