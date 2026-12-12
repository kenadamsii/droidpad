package com.kenadams.armeasure

import kotlin.math.sqrt

/** Measurement math. */
object Geometry {

    /** Euclidean distance between two world points, in meters. */
    fun distance(a: FloatArray, b: FloatArray): Double {
        val dx = (a[0] - b[0]).toDouble()
        val dy = (a[1] - b[1]).toDouble()
        val dz = (a[2] - b[2]).toDouble()
        return sqrt(dx * dx + dy * dy + dz * dz)
    }
}
