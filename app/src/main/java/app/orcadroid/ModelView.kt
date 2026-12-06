package app.orcadroid

import android.annotation.SuppressLint
import android.content.Context
import android.opengl.GLSurfaceView
import android.view.GestureDetector
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.ViewConfiguration
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Touch mapping of Orca's mouse controls:
 *  1 finger on empty space    -> orbit (left-drag)
 *  1 finger on selected object -> slide it on the bed (move gizmo)
 *  2 fingers                  -> pan + pinch zoom (right/middle drag, wheel);
 *                                with a selection: pinch = uniform scale, twist = rotate around Z
 *  tap                        -> select / deselect (click)
 *  double tap                 -> fit view
 *  long press                 -> select + haptic; the action panel replaces the right-click menu
 */
@SuppressLint("ViewConstructor")
class ModelView(context: Context, private val scene: Scene) : GLSurfaceView(context) {
    private val renderer = scene.renderer
    private val slop = ViewConfiguration.get(context).scaledTouchSlop

    private enum class Mode { NONE, ORBIT, PAN, DRAG_OBJECT, DRAG_AXIS, TWO_FINGER }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    // Gesture start values.
    private var axis = -1
    private var startPose: Pose? = null
    private var startSpan = 1f
    private var startAngle = 0f
    private var startDistance = 1f
    private var lastCx = 0f
    private var lastCy = 0f

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            if (renderer.preview) return true // toolpaths are not selectable
            if (renderer.axisAt(e.x, e.y) >= 0) return true // a tap on a gizmo arrow keeps the selection
            val hit = renderer.pick(e.x, e.y)
            scene.select(if (hit == scene.selected) -1 else hit)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            renderer.fitView()
            requestRender()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            if (moved || renderer.preview) return
            val hit = renderer.pick(e.x, e.y)
            if (hit >= 0) {
                performHapticFeedback(HapticFeedbackConstants.LONG_PRESS)
                scene.select(hit)
            }
        }
    })

    init {
        setEGLContextClientVersion(3)
        setEGLConfigChooser(8, 8, 8, 8, 16, 0)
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
                axis = if (scene.selected >= 0) renderer.axisAt(e.x, e.y) else -1
                // Mouse: right or middle drag pans, like Orca on the desktop.
                val panButtons = e.buttonState and (MotionEvent.BUTTON_SECONDARY or MotionEvent.BUTTON_TERTIARY)
                if (panButtons != 0) axis = -1
                mode = when {
                    panButtons != 0 -> Mode.PAN
                    axis >= 0 -> Mode.DRAG_AXIS
                    scene.selected >= 0 && renderer.pick(e.x, e.y) == scene.selected -> Mode.DRAG_OBJECT
                    else -> Mode.ORBIT
                }
                startPose = scene.pose
                if (axis >= 0) { renderer.activeAxis = axis; requestRender() }
            }
            MotionEvent.ACTION_POINTER_DOWN -> if (e.pointerCount == 2) {
                mode = Mode.TWO_FINGER
                moved = true
                startSpan = span(e).coerceAtLeast(1f)
                startAngle = angle(e)
                startDistance = renderer.distance
                startPose = scene.pose
                lastCx = (e.getX(0) + e.getX(1)) / 2
                lastCy = (e.getY(0) + e.getY(1)) / 2
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && hypot(e.x - downX, e.y - downY) > slop) moved = true
                if (moved) onMove(e)
                lastX = e.x; lastY = e.y
            }
            MotionEvent.ACTION_POINTER_UP -> endGesture() // lifting one of two fingers ends the gesture
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> endGesture()
        }
        return true
    }

    /** Mouse wheel zooms; the button events are taken so a right click is not turned into Back. */
    override fun onGenericMotionEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_SCROLL -> {
                val v = e.getAxisValue(MotionEvent.AXIS_VSCROLL)
                renderer.distance = (renderer.distance * (1f - 0.1f * v)).coerceIn(10f, 5000f)
                requestRender()
                return true
            }
            MotionEvent.ACTION_BUTTON_PRESS, MotionEvent.ACTION_BUTTON_RELEASE -> return true
        }
        return super.onGenericMotionEvent(e)
    }

    private fun endGesture() {
        mode = Mode.NONE
        if (renderer.activeAxis >= 0) { renderer.activeAxis = -1; requestRender() }
    }

    private fun onMove(e: MotionEvent) {
        when (mode) {
            Mode.ORBIT -> {
                renderer.yaw -= (e.x - lastX) * 0.3f
                renderer.pitch = (renderer.pitch + (e.y - lastY) * 0.3f).coerceIn(-89f, 89f)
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
                scene.applyPose(p.copy(x = p.x + dx * right[0] + dy * away[0], y = p.y + dx * right[1] + dy * away[1]))
            }
            Mode.DRAG_AXIS -> {
                // Move along one world axis by the finger's travel along that axis's on-screen direction.
                val p = startPose ?: return
                val c = renderer.gizmoCenter() ?: return
                val s = renderer.screenPerMm(c, floatArrayOf(0f, 0f, 0f).also { it[axis] = 1f })
                val len2 = s[0] * s[0] + s[1] * s[1]
                if (len2 < 0.01f) return // axis points at the camera: no usable screen direction
                val t = ((e.x - downX) * s[0] + (e.y - downY) * s[1]) / len2
                scene.applyPose(
                    when (axis) {
                        0 -> p.copy(x = p.x + t)
                        1 -> p.copy(y = p.y + t)
                        else -> p.copy(z = p.z + t)
                    },
                    allowSink = axis == 2,
                )
            }
            Mode.TWO_FINGER -> if (e.pointerCount >= 2) {
                val factor = span(e) / startSpan
                val p = startPose
                if (p != null) {
                    // Twisting fingers clockwise on screen turns the object clockwise seen from above.
                    val twist = angle(e) - startAngle
                    scene.applyPose(p.copy(scale = (p.scale * factor).coerceIn(0.01f, 100f), rz = p.rz - twist))
                } else {
                    renderer.distance = (startDistance / factor).coerceIn(10f, 5000f)
                    val cx = (e.getX(0) + e.getX(1)) / 2
                    val cy = (e.getY(0) + e.getY(1)) / 2
                    pan(cx - lastCx, cy - lastCy)
                    lastCx = cx; lastCy = cy
                }
            }
            Mode.NONE -> {}
        }
        requestRender()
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
    private fun angle(e: MotionEvent) = atan2(e.getY(1) - e.getY(0), e.getX(1) - e.getX(0))
}
