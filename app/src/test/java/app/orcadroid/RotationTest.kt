package app.orcadroid

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.math.PI

/** The rotation math the rotate and cut gizmos drag with: Euler angles back from matrices, and the dial's snapping. */
class RotationTest {
    private fun mul(a: FloatArray, b: FloatArray) = FloatArray(9) { i -> (0..2).sumOf { k -> (a[i / 3 * 3 + k] * b[k * 3 + i % 3]).toDouble() }.toFloat() }

    private fun Float.deg() = this * PI.toFloat() / 180f

    @Test
    fun rotateLocalTurnsAboutTheRotatedAxis() {
        // Away from gimbal lock (ry = ±90°), the angles found give back the composed matrix.
        val r = floatArrayOf(20f.deg(), -35f.deg(), 70f.deg())
        for (axis in 0..2) for (theta in listOf(-50f, 5f, 45f, 120f)) {
            val expected = mul(Transform.matrix(r[0], r[1], r[2]), Transform.axisMatrix(axis, theta.deg()))
            val (rx, ry, rz) = Transform.rotateLocal(r, axis, theta.deg())
            assertArrayEquals("axis $axis by $theta°", expected, Transform.matrix(rx, ry, rz), 1e-5f)
        }
    }

    @Test
    fun rotateLocalFromLevelIsThatAngle() {
        for (axis in 0..2) {
            val out = Transform.rotateLocal(floatArrayOf(0f, 0f, 0f), axis, 30f.deg())
            assertArrayEquals(FloatArray(3) { if (it == axis) 30f.deg() else 0f }, out, 1e-5f)
        }
    }

    @Test
    fun dialSnapsByDistance() {
        val dial = ModelRenderer.Dial(FloatArray(3), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), 30f, 10f..20f, 30f..33f)
        // GLGizmoRotate: 45° steps in the inner band, 5° at the ring, free elsewhere.
        assertEquals(45f.deg(), dial.snap(40f.deg(), 15f), 1e-5f)
        assertEquals(40f.deg(), dial.snap(41f.deg(), 31f), 1e-5f)
        assertEquals(41f.deg(), dial.snap(41f.deg(), 25f), 1e-5f)
    }

    @Test
    fun dialMeasuresTheFingersAngleOnItsPlane() {
        val dial = ModelRenderer.Dial(FloatArray(3), floatArrayOf(1f, 0f, 0f), floatArrayOf(0f, 1f, 0f), 30f, 10f..20f, 30f..33f)
        // A ray straight down onto (0, 10): a quarter turn from u, 10 mm out.
        val (angle, distance) = dial.at(floatArrayOf(0f, 10f, 50f), floatArrayOf(0f, 0f, -1f))!!
        assertEquals(90f.deg(), angle, 1e-5f)
        assertEquals(10f, distance, 1e-5f)
        // Edge-on: no point.
        assertEquals(null, dial.at(floatArrayOf(0f, 10f, 50f), floatArrayOf(1f, 0f, 0f)))
    }
}
