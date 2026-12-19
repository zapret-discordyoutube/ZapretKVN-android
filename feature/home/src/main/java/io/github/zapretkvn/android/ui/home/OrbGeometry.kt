package io.github.zapretkvn.android.ui.home

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * The shapes of the main button (owner 2026-12-19: «a pentagon, a rhombus and so on», «fast and not eating much CPU»).
 *
 * A shape is its radius at [SAMPLES] fixed angles around the centre, starting straight up and going clockwise. Every shape is
 * star-shaped around the centre, so two shapes morph by blending their radii angle by angle: one pass over a small float array, no
 * path matching and no allocation per frame. The arrays are built once (a few thousand operations) and kept.
 *
 * All shapes have the same area (RMS radius [TARGET_RMS]) so a morph never looks like a jump in size, and none leaves the unit circle,
 * so the drawing box never clips. Pure math: tested in OrbGeometryTest.
 */
internal object OrbGeometry {
    const val SAMPLES = 120
    const val TARGET_RMS = 0.84f

    /** Angle of sample [i] in radians: sample 0 points up (screen y grows downwards), the order is clockwise on screen. */
    fun angle(i: Int): Double = -PI / 2 + 2 * PI * i / SAMPLES

    /**
     * A regular polygon with one corner pointing up and rounded corners: the polygon of circumradius 1 - [rounding] grown by a disc of
     * radius [rounding] (a Minkowski sum), found along each sample ray by bisection.
     */
    fun polygon(sides: Int, rounding: Float): FloatArray {
        require(sides >= 3) { "a polygon needs at least 3 sides" }
        require(rounding in 0f..0.9f) { "rounding is a share of the radius" }
        val inner = 1.0 - rounding
        val vx = DoubleArray(sides) { inner * cos(-PI / 2 + 2 * PI * it / sides) }
        val vy = DoubleArray(sides) { inner * sin(-PI / 2 + 2 * PI * it / sides) }
        val out = FloatArray(SAMPLES)
        for (i in 0 until SAMPLES) {
            val ux = cos(angle(i))
            val uy = sin(angle(i))
            var lo = 0.0
            var hi = 1.5
            repeat(32) {
                val mid = (lo + hi) / 2
                if (distanceToPolygon(mid * ux, mid * uy, vx, vy) < rounding) lo = mid else hi = mid
            }
            out[i] = lo.toFloat()
        }
        return normalized(out)
    }

    /** A soft flower: [lobes] round petals, the dips [depth] of the radius deep; one petal points up. */
    fun scallop(lobes: Int, depth: Float): FloatArray {
        require(lobes >= 2) { "a flower needs at least 2 petals" }
        require(depth in 0f..0.6f) { "depth is a share of the radius" }
        val out = FloatArray(SAMPLES) { 1f - depth * (1f - cos(lobes * (angle(it) + PI / 2)).toFloat()) / 2f }
        return normalized(out)
    }

    /** Scales [raw] to the common area, then down if a sample would leave the unit circle. */
    fun normalized(raw: FloatArray): FloatArray {
        var squares = 0.0
        var peak = 0f
        for (r in raw) {
            squares += r.toDouble() * r
            peak = max(peak, r)
        }
        val rms = sqrt(squares / raw.size).toFloat()
        val scale = min(TARGET_RMS / rms, 1f / peak)
        return FloatArray(raw.size) { raw[it] * scale }
    }

    /** Blends [from] into [to] by [t] (0 = from, 1 = to) into [out]; t outside 0..1 overshoots, which a spring may ask for. */
    fun blend(from: FloatArray, to: FloatArray, t: Float, out: FloatArray) {
        for (i in out.indices) out[i] = from[i] + (to[i] - from[i]) * t
    }

    /** 0 inside the convex polygon (vertices in order), else the distance to its nearest edge. */
    private fun distanceToPolygon(x: Double, y: Double, vx: DoubleArray, vy: DoubleArray): Double {
        val n = vx.size
        var inside = true
        var best = Double.MAX_VALUE
        for (k in 0 until n) {
            val ax = vx[k]
            val ay = vy[k]
            val dx = vx[(k + 1) % n] - ax
            val dy = vy[(k + 1) % n] - ay
            if (dx * (y - ay) - dy * (x - ax) < 0) inside = false
            val t = (((x - ax) * dx + (y - ay) * dy) / (dx * dx + dy * dy)).coerceIn(0.0, 1.0)
            best = min(best, hypot(x - ax - t * dx, y - ay - t * dy))
        }
        return if (inside) 0.0 else best
    }
}

/** The shapes the button takes: one per state, and the cycle it runs through while a connection is being made. */
internal enum class OrbShape(val radii: () -> FloatArray) {
    Pentagon({ OrbGeometry.polygon(5, 0.22f) }),
    Diamond({ OrbGeometry.polygon(4, 0.20f) }),
    Hexagon({ OrbGeometry.polygon(6, 0.20f) }),
    Triangle({ OrbGeometry.polygon(3, 0.28f) }),
    Flower({ OrbGeometry.scallop(8, 0.14f) }),
    ;

    /** Built on first use and kept: the arrays never change. */
    val samples: FloatArray by lazy { radii() }

    companion object {
        /** While connecting, reconnecting or stopping: the button walks through these, one morph after another. */
        val busyCycle = listOf(Pentagon, Diamond, Hexagon, Triangle)
    }
}
