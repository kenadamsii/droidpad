package com.kenadams.armeasure

import java.util.Locale

/**
 * Measurement modes.
 *
 * DISTANCE/HEIGHT: two tapped points. ROOM: tap floor corners in order,
 * finish for width x length + area + perimeter. OBJECT: depth-API bounding
 * box (width x height x thickness) around the screen-center hit.
 */
enum class Mode { DISTANCE, HEIGHT, ROOM, OBJECT }

/** Unit formatting shared by the readout and history. */
object Units {
    private const val METERS_TO_FEET = 3.280839895013123
    private const val SQ_METERS_TO_SQ_FEET = METERS_TO_FEET * METERS_TO_FEET

    fun format(meters: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.2f ft", meters * METERS_TO_FEET)
        else String.format(Locale.US, "%.2f m", meters)

    /** Plain number in the active unit system (no suffix), e.g. multi-dim readouts. */
    fun num(meters: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.2f", meters * METERS_TO_FEET)
        else String.format(Locale.US, "%.2f", meters)

    /** Area formatting (square meters -> square feet when imperial). */
    fun formatArea(squareMeters: Double, imperial: Boolean): String =
        if (imperial) String.format(Locale.US, "%.1f sq ft", squareMeters * SQ_METERS_TO_SQ_FEET)
        else String.format(Locale.US, "%.2f m\u00b2", squareMeters)
}
