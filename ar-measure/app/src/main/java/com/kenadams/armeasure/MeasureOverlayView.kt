package com.kenadams.armeasure

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Transparent overlay drawn above the GLSurfaceView. It renders the measurement state
 * (pending points, completed measurements, live line) using screen projections computed
 * by [MainActivity] from the latest camera state. All mutation happens on the main thread.
 */
class MeasureOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    /** Immutable snapshot of what to draw; replaced wholesale on the main thread. */
    data class OverlayState(
        val pendingPoints: List<FloatArray> = emptyList(),
        val livePoint: FloatArray? = null,
        val completed: List<CompletedLine> = emptyList()
    )

    /** A completed measurement as screen coordinates: both endpoints + value label. */
    data class CompletedLine(
        val a: FloatArray,
        val b: FloatArray,
        val label: String
    )

    var state: OverlayState = OverlayState()
        set(value) {
            field = value
            invalidate()
        }

    private val pointPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC93C") // gold
        style = Paint.Style.FILL
    }
    private val pointRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#0B1120")
        style = Paint.Style.STROKE
        strokeWidth = 6f
    }
    private val livePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFC93C")
        style = Paint.Style.STROKE
        strokeWidth = 5f
        pathEffect = DashPathEffect(floatArrayOf(18f, 14f), 0f)
        strokeCap = Paint.Cap.ROUND
    }
    private val donePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = 6f
        strokeCap = Paint.Cap.ROUND
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 40f
        textAlign = Paint.Align.CENTER
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }

    private val linePath = Path()

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // Completed measurement lines + labels.
        for (line in state.completed) {
            linePath.reset()
            linePath.moveTo(line.a[0], line.a[1])
            linePath.lineTo(line.b[0], line.b[1])
            canvas.drawPath(linePath, donePaint)
            val mx = (line.a[0] + line.b[0]) / 2f
            val my = (line.a[1] + line.b[1]) / 2f
            canvas.drawText(line.label, mx, my - 24f, labelPaint)
        }

        // Live dashed line from first pending point to latest camera position.
        val first = state.pendingPoints.firstOrNull()
        if (first != null && state.livePoint != null) {
            linePath.reset()
            linePath.moveTo(first[0], first[1])
            linePath.lineTo(state.livePoint[0], state.livePoint[1])
            canvas.drawPath(linePath, livePaint)
        }

        // Placed points (pending + endpoints of completed lines are drawn as dots too).
        val all = ArrayList<FloatArray>(state.pendingPoints.size)
        all.addAll(state.pendingPoints)
        for (line in state.completed) {
            all.add(line.a)
            all.add(line.b)
        }
        val r = max(14f, width * 0.02f)
        for (p in all) {
            canvas.drawCircle(p[0], p[1], r, pointPaint)
            canvas.drawCircle(p[0], p[1], r, pointRingPaint)
        }
    }
}
