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

    /** Inverse of matrix(): rx, ry, rz. ry from -m20, then rx and rz (shortcut: gimbal lock at ry = ±90° folds rz into
     *  rx, as Eigen does). */
    private fun euler(m: FloatArray) = floatArrayOf(atan2(m[7], m[8]), asin((-m[6]).coerceIn(-1f, 1f)), atan2(m[3], m[0]))

    /** [p] turned by [theta] about world [axis] (on top of its rotation), as Orca's rotate gizmo does. */
    fun rotateWorld(p: Pose, axis: Int, theta: Float): Pose {
        val (rx, ry, rz) = euler(mul(axisMatrix(axis, theta), matrix(p.rx, p.ry, p.rz)))
        return p.copy(rx = rx, ry = ry, rz = rz)
    }

    /** Rotation [r] (rx, ry, rz) turned by [theta] about its own [axis], as GLGizmoCut3D's m_rotation_m * rotation. */
    fun rotateLocal(r: FloatArray, axis: Int, theta: Float): FloatArray = euler(mul(matrix(r[0], r[1], r[2]), axisMatrix(axis, theta)))

    fun rotateVector(v: FloatArray, axis: Int, theta: Float): FloatArray {
        val m = axisMatrix(axis, theta)
        return FloatArray(3) { i -> m[i * 3] * v[0] + m[i * 3 + 1] * v[1] + m[i * 3 + 2] * v[2] }
    }
}

/** World transforms (column-major 4x4) for a group: moved, turned or stretched about a centre, as Orca's gizmos. */
object GroupXf {
    fun move(dx: Float, dy: Float, dz: Float) = FloatArray(16).also { android.opengl.Matrix.setIdentityM(it, 0); android.opengl.Matrix.translateM(it, 0, dx, dy, dz) }

    private fun about(c: FloatArray, inner: FloatArray): FloatArray {
        val t = move(c[0], c[1], c[2])
        val back = move(-c[0], -c[1], -c[2])
        val a = FloatArray(16)
        val out = FloatArray(16)
        android.opengl.Matrix.multiplyMM(a, 0, inner, 0, back, 0)
        android.opengl.Matrix.multiplyMM(out, 0, t, 0, a, 0)
        return out
    }

    /** Turned by [theta] radians about world [axis] through [c]. */
    fun rotate(c: FloatArray, axis: Int, theta: Float) = about(c, FloatArray(16).also {
        android.opengl.Matrix.setRotateM(it, 0, Math.toDegrees(theta.toDouble()).toFloat(),
            if (axis == 0) 1f else 0f, if (axis == 1) 1f else 0f, if (axis == 2) 1f else 0f)
    })

    /** Stretched by [sx], [sy], [sz] along the world axes about [c]. */
    fun scale(c: FloatArray, sx: Float, sy: Float, sz: Float) = about(c, FloatArray(16).also {
        android.opengl.Matrix.setIdentityM(it, 0); android.opengl.Matrix.scaleM(it, 0, sx, sy, sz)
    })
}
