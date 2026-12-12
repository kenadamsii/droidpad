package com.kenadams.armeasure

import java.util.Locale

/** Measurement modes. */
enum class Mode { DISTANCE, HEIGHT }

/** Unit formatting shared by the readout and history. */
object Units {
    private const val METERS_TO_FEET = 3.280839895013123

    fun format(meters: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.2f ft", meters * METERS_TO_FEET)
        else String.format(Locale.US, "%.2f m", meters)
}
