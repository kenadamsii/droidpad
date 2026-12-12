package com.kenadams.armeasure

import com.google.ar.core.Anchor
import java.util.Locale

/** Measurement modes. */
enum class Mode { DISTANCE, HEIGHT }

/** Shared mutable UI state, written on the main thread, read (volatile) by the GL thread. */
class AppState {
    @Volatile var mode: Mode = Mode.DISTANCE
    @Volatile var imperial: Boolean = false
}

/**
 * A single measured 3D point pinned to the world by an ARCore anchor. The GL thread keeps
 * [world] in sync with the anchor's latest pose each frame; readers see a consistent array
 * because the reference is swapped, not mutated in place.
 */
class MeasurePoint(val anchor: Anchor, initialWorld: FloatArray) {
    @Volatile var world: FloatArray = initialWorld.copyOf()
}

/** A finished measurement: two world-pinned points and the computed value in meters. */
class Measurement(
    val type: Mode,
    val points: List<MeasurePoint>,
    val valueMeters: Double,
    val timestamp: Long
)

/** Callbacks from the GL thread to the main thread when hits are resolved. */
interface HitListener {
    fun onDistanceHit(anchor: Anchor, world: FloatArray)
    fun onHeightHit(topAnchor: Anchor, topWorld: FloatArray, floorAnchor: Anchor, floorWorld: FloatArray)
    fun onNoFloorHit()
    fun onTrackingChanged(tracking: Boolean)
    fun onSessionError(message: String)
}

/** Thread-safe snapshot of camera state: GL thread swaps in fresh immutable arrays. */
class CameraState {
    @Volatile var viewMatrix: FloatArray = FloatArray(16)
    @Volatile var projMatrix: FloatArray = FloatArray(16)
    @Volatile var cameraPosition: FloatArray = FloatArray(3)
    @Volatile var tracking: Boolean = false
}

/** Unit formatting shared by the overlay and the readout. */
object Units {
    private const val METERS_TO_FEET = 3.280839895013123

    fun format(meters: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.2f ft", meters * METERS_TO_FEET)
        else String.format(Locale.US, "%.2f m", meters)
}
