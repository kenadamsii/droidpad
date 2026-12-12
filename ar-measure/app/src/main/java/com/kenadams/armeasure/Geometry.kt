package com.kenadams.armeasure

/**
 * Projection helpers. ARCore matrices are column-major (OpenGL convention):
 * element (row, col) lives at m[col * 4 + row].
 */
object Geometry {

    /**
     * Projects a world-space point to screen pixels using the given view and projection
     * matrices. Writes (screenX, screenY) into [out] and returns true if the point is in
     * front of the camera; returns false if it is behind the camera (do not draw).
     */
    fun projectToScreen(
        view: FloatArray,
        proj: FloatArray,
        world: FloatArray,
        screenWidth: Float,
        screenHeight: Float,
        out: FloatArray
    ): Boolean {
        // World -> view space.
        val wx = world[0]; val wy = world[1]; val wz = world[2]
        val vx = view[0] * wx + view[4] * wy + view[8] * wz + view[12]
        val vy = view[1] * wx + view[5] * wy + view[9] * wz + view[13]
        val vz = view[2] * wx + view[6] * wy + view[10] * wz + view[14]
        val vw = view[3] * wx + view[7] * wy + view[11] * wz + view[15]

        // View -> clip space.
        val cx = proj[0] * vx + proj[4] * vy + proj[8] * vz + proj[12] * vw
        val cy = proj[1] * vx + proj[5] * vy + proj[9] * vz + proj[13] * vw
        val cw = proj[3] * vx + proj[7] * vy + proj[11] * vz + proj[15] * vw

        if (cw <= 1e-5f) return false

        val ndcX = cx / cw
        val ndcY = cy / cw
        // GL NDC has y-up; screen has y-down.
        out[0] = (ndcX + 1f) * 0.5f * screenWidth
        out[1] = (1f - ndcY) * 0.5f * screenHeight
        return true
    }

    /** Euclidean distance between two world points, in meters. */
    fun distance(a: FloatArray, b: FloatArray): Double {
        val dx = (a[0] - b[0]).toDouble()
        val dy = (a[1] - b[1]).toDouble()
        val dz = (a[2] - b[2]).toDouble()
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }
}
