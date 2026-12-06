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

    private enum class Mode { NONE, ORBIT, DRAG_OBJECT, TWO_FINGER }

    private var mode = Mode.NONE
    private var lastX = 0f
    private var lastY = 0f
    private var downX = 0f
    private var downY = 0f
    private var moved = false

    // Gesture start values.
    private var dragStartBed: FloatArray? = null
    private var startPose: Pose? = null
    private var startSpan = 1f
    private var startAngle = 0f
    private var startDistance = 1f
    private var lastCx = 0f
    private var lastCy = 0f

    private val detector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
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
            if (moved) return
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
                val onSelected = scene.selected >= 0 && renderer.pick(e.x, e.y) == scene.selected
                mode = if (onSelected) Mode.DRAG_OBJECT else Mode.ORBIT
                dragStartBed = if (onSelected) renderer.bedPoint(e.x, e.y) else null
                startPose = scene.pose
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
            MotionEvent.ACTION_POINTER_UP -> mode = Mode.NONE // lifting one of two fingers ends the gesture
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> mode = Mode.NONE
        }
        return true
    }

    private fun onMove(e: MotionEvent) {
        when (mode) {
            Mode.ORBIT -> {
                renderer.yaw -= (e.x - lastX) * 0.3f
                renderer.pitch = (renderer.pitch + (e.y - lastY) * 0.3f).coerceIn(-89f, 89f)
            }
            Mode.DRAG_OBJECT -> {
                val start = dragStartBed ?: return
                val p = startPose ?: return
                val now = renderer.bedPoint(e.x, e.y) ?: return
                scene.applyPose(p.copy(x = p.x + now[0] - start[0], y = p.y + now[1] - start[1]))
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
