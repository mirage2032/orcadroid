package app.orcadroid

import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Rotation helpers in Orca's Euler convention (Geometry::rotation_transform: R = Rz * Ry * Rx). */
object Transform {
    /** Row-major 3x3 rotation of a pose. */
    fun matrix(rx: Float, ry: Float, rz: Float): FloatArray {
        val (cx, sx) = cos(rx) to sin(rx)
        val (cy, sy) = cos(ry) to sin(ry)
        val (cz, sz) = cos(rz) to sin(rz)
        return floatArrayOf(
            cz * cy, cz * sy * sx - sz * cx, cz * sy * cx + sz * sx,
            sz * cy, sz * sy * sx + cz * cx, sz * sy * cx - cz * sx,
            -sy, cy * sx, cy * cx,
        )
    }

    /** Row-major rotation by [theta] radians about world axis [axis]. */
    fun axisMatrix(axis: Int, theta: Float): FloatArray = when (axis) {
        0 -> matrix(theta, 0f, 0f)
        1 -> matrix(0f, theta, 0f)
        else -> matrix(0f, 0f, theta)
    }

    private fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> (0..2).sumOf { k -> (a[i / 3 * 3 + k] * b[k * 3 + i % 3]).toDouble() }.toFloat() }

    /** [p] turned by [theta] about world [axis] (on top of its rotation), as Orca's rotate gizmo does. */
    fun rotateWorld(p: Pose, axis: Int, theta: Float): Pose {
        val m = mul(axisMatrix(axis, theta), matrix(p.rx, p.ry, p.rz))
        // Inverse of matrix(): ry from -m20, then rx and rz (shortcut: gimbal lock at ry = ±90° folds rz into rx, as Eigen does).
        val ry = asin((-m[6]).coerceIn(-1f, 1f))
        val rx = atan2(m[7], m[8])
        val rz = atan2(m[3], m[0])
        return p.copy(rx = rx, ry = ry, rz = rz)
    }

    fun rotateVector(v: FloatArray, axis: Int, theta: Float): FloatArray {
        val m = axisMatrix(axis, theta)
        return FloatArray(3) { i -> m[i * 3] * v[0] + m[i * 3 + 1] * v[1] + m[i * 3 + 2] * v[2] }
    }
}
