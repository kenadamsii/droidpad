package com.kenadams.armeasure

import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Room dimensions derived from tapped floor corners. */
data class RoomResult(
    val width: Double,
    val length: Double,
    val area: Double,
    val perimeter: Double,
)

/** Measurement math. */
object Geometry {

    /** Euclidean distance between two world points, in meters. */
    fun distance(a: FloatArray, b: FloatArray): Double {
        val dx = (a[0] - b[0]).toDouble()
        val dy = (a[1] - b[1]).toDouble()
        val dz = (a[2] - b[2]).toDouble()
        return sqrt(dx * dx + dy * dy + dz * dz)
    }

    /**
     * Room dimensions from tapped floor corners (world-space points).
     *
     * Projects onto the horizontal (XZ) plane, drops near-duplicate corners,
     * builds the convex hull, then reports:
     *  - width/length: the minimum-area enclosing rectangle (short x long side),
     *  - area: shoelace area of the tapped polygon (true floor area),
     *  - perimeter: sum of the hull edges (closed loop).
     * Returns zeros when fewer than 3 usable (non-collinear) corners remain.
     */
    fun roomDims(points: List<FloatArray>): RoomResult {
        val pts = points.map { doubleArrayOf(it[0].toDouble(), it[2].toDouble()) }
        val deduped = ArrayList<DoubleArray>(pts.size)
        for (p in pts) {
            if (deduped.all { q -> hypot(p[0] - q[0], p[1] - q[1]) > 0.01 }) {
                deduped += p
            }
        }
        if (deduped.size < 3) return RoomResult(0.0, 0.0, 0.0, 0.0)
        val hull = convexHull(deduped)
        if (hull.size < 3) return RoomResult(0.0, 0.0, 0.0, 0.0)

        var perimeter = 0.0
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            perimeter += hypot(a[0] - b[0], a[1] - b[1])
        }
        val area = abs(shoelace(hull))

        // Minimum-area enclosing rectangle: try every hull edge as a candidate
        // axis (rotating-calipers idea, brute force is fine for a few corners).
        var bestW = Double.MAX_VALUE
        var bestL = 0.0
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            val ex = b[0] - a[0]
            val ez = b[1] - a[1]
            val len = hypot(ex, ez)
            if (len < 1e-9) continue
            val ux = ex / len
            val uz = ez / len
            val vx = -uz
            val vz = ux
            var minU = Double.MAX_VALUE
            var maxU = -Double.MAX_VALUE
            var minV = Double.MAX_VALUE
            var maxV = -Double.MAX_VALUE
            for (p in hull) {
                val u = p[0] * ux + p[1] * uz
                val v = p[0] * vx + p[1] * vz
                if (u < minU) minU = u
                if (u > maxU) maxU = u
                if (v < minV) minV = v
                if (v > maxV) maxV = v
            }
            val w = maxU - minU
            val l = maxV - minV
            if (w * l < bestW * bestL) {
                bestW = w
                bestL = l
            }
        }
        if (bestW == Double.MAX_VALUE) return RoomResult(0.0, 0.0, area, perimeter)
        return RoomResult(
            width = min(bestW, bestL),
            length = max(bestW, bestL),
            area = area,
            perimeter = perimeter,
        )
    }

    /** Andrew's monotone-chain convex hull; collinear points dropped. */
    private fun convexHull(input: List<DoubleArray>): List<DoubleArray> {
        val pts = input.sortedWith(compareBy({ it[0] }, { it[1] }))
        fun cross(o: DoubleArray, a: DoubleArray, b: DoubleArray) =
            (a[0] - o[0]) * (b[1] - o[1]) - (a[1] - o[1]) * (b[0] - o[0])
        val lower = ArrayList<DoubleArray>()
        for (p in pts) {
            while (lower.size >= 2 &&
                cross(lower[lower.size - 2], lower[lower.size - 1], p) <= 0
            ) {
                lower.removeAt(lower.size - 1)
            }
            lower += p
        }
        val upper = ArrayList<DoubleArray>()
        for (p in pts.reversed()) {
            while (upper.size >= 2 &&
                cross(upper[upper.size - 2], upper[upper.size - 1], p) <= 0
            ) {
                upper.removeAt(upper.size - 1)
            }
            upper += p
        }
        // Drop each chain's last point (shared endpoint of the two chains).
        val hull = ArrayList<DoubleArray>(lower.size + upper.size - 2)
        hull += lower.subList(0, lower.size - 1)
        hull += upper.subList(0, upper.size - 1)
        return hull
    }

    /** Shoelace area of a simple polygon given as ordered vertices. */
    private fun shoelace(hull: List<DoubleArray>): Double {
        var s = 0.0
        for (i in hull.indices) {
            val a = hull[i]
            val b = hull[(i + 1) % hull.size]
            s += a[0] * b[1] - b[0] * a[1]
        }
        return s / 2.0
    }
}
