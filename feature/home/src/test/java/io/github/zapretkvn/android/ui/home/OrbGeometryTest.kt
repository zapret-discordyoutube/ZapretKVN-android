package io.github.zapretkvn.android.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class OrbGeometryTest {
    private fun rms(r: FloatArray) = sqrt(r.sumOf { it.toDouble() * it } / r.size).toFloat()

    @Test
    fun every_shape_stays_inside_the_box_and_none_is_much_smaller() {
        for (shape in OrbShape.entries) {
            val r = shape.samples
            assertEquals(OrbGeometry.SAMPLES, r.size)
            assertTrue("${shape.name} leaves the unit circle", r.all { it > 0.3f && it <= 1.0001f })
            // Same area within a hair; the triangle is capped by the circle and may be a little smaller.
            val area = rms(r)
            if (shape == OrbShape.Triangle) assertTrue(area in 0.75f..OrbGeometry.TARGET_RMS + 0.001f)
            else assertEquals(shape.name, OrbGeometry.TARGET_RMS, area, 0.002f)
        }
    }

    @Test
    fun corners_point_up_and_repeat_with_the_symmetry_of_the_shape() {
        val n = OrbGeometry.SAMPLES
        for ((shape, sides) in listOf(OrbShape.Pentagon to 5, OrbShape.Diamond to 4, OrbShape.Hexagon to 6, OrbShape.Triangle to 3)) {
            val r = shape.samples
            assertEquals("${shape.name}: the top sample is a corner", r.max(), r[0], 0.0001f)
            val step = n / sides
            for (i in 0 until n) assertEquals("${shape.name} symmetry at $i", r[i], r[(i + step) % n], 0.002f)
            // The middle of a side is nearer to the centre than a corner.
            assertTrue(r[step / 2] < r[0] - 0.02f)
        }
        // The rhombus is a diamond on its tip: corners up, right, down, left, flat sides between them.
        val d = OrbShape.Diamond.samples
        assertTrue(d[n / 8] < d[0] - 0.1f)
    }

    @Test
    fun the_flower_has_eight_petals_with_shallow_dips() {
        val r = OrbShape.Flower.samples
        val n = OrbGeometry.SAMPLES
        val petal = n / 8
        for (k in 0 until 8) assertEquals(r.max(), r[k * petal], 0.0001f)
        assertTrue(r[petal / 2] < r[0] * 0.9f && r[petal / 2] > r[0] * 0.8f)
    }

    @Test
    fun blend_walks_from_one_shape_to_the_other() {
        val a = OrbShape.Pentagon.samples
        val b = OrbShape.Flower.samples
        val out = FloatArray(OrbGeometry.SAMPLES)
        OrbGeometry.blend(a, b, 0f, out)
        assertTrue(out.contentEquals(a))
        OrbGeometry.blend(a, b, 1f, out)
        for (i in out.indices) assertEquals(b[i], out[i], 1e-6f)
        OrbGeometry.blend(a, b, 0.5f, out)
        for (i in out.indices) assertEquals((a[i] + b[i]) / 2, out[i], 1e-6f)
    }
}
