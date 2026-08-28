package com.rubfer.rumbo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/**
 * The two bezel rings on the stats page.
 *
 * Both quantities are already on screen as numbers; the rings exist so the *shape* of the run is
 * readable without focusing — which is the only thing that works at a glance, mid-stride, on a
 * screen the size of a coin. Putting them on the bezel is what frees the middle of the face for
 * one big number.
 *
 *  - **Outer, accent** — progress through the current kilometre. Wraps every km.
 *  - **Inner, amber** — elapsed minutes past the hour. Wraps every 60 minutes.
 *
 * The hour wrap matters: a ring needs a known end or it means nothing. Elapsed time has no
 * natural finish line, so it borrows the clock's — a full ring is an hour of running, every time,
 * with nothing to configure.
 */
class RingsView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private companion object {
        /** Bezel inset and stroke, in dp, outer ring then inner. */
        const val OUTER_INSET_DP = 7f
        const val OUTER_STROKE_DP = 3f
        const val INNER_INSET_DP = 18.5f
        const val INNER_STROKE_DP = 2f
        /** Twelve o'clock, not three: both rings read as a clock face. */
        const val START_ANGLE = -90f
    }

    private val d = resources.displayMetrics.density

    private fun stroke(widthDp: Float, colour: String) = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = widthDp * d
        strokeCap = Paint.Cap.ROUND
        color = Color.parseColor(colour)
    }

    private val outerTrack = stroke(OUTER_STROKE_DP, "#FF1A1D22")
    private val outer = stroke(OUTER_STROKE_DP, "#FF3DDC84")
    private val innerTrack = stroke(INNER_STROKE_DP, "#FF1A1D22")
    private val inner = stroke(INNER_STROKE_DP, "#FFFFB020")

    private val oval = RectF()

    override fun onDraw(canvas: Canvas) {
        val s = GnssService.snapshot
        // Fractions, not totals: what each ring shows is where you are inside its own wrap.
        val kmFraction = ((s.distanceMeters % 1000.0) / 1000.0).toFloat().coerceIn(0f, 1f)
        val hourFraction = if (s.running) ((s.elapsedSec % 3600) / 3600f).coerceIn(0f, 1f) else 0f

        arc(canvas, OUTER_INSET_DP, OUTER_STROKE_DP, outerTrack, outer, kmFraction)
        arc(canvas, INNER_INSET_DP, INNER_STROKE_DP, innerTrack, inner, hourFraction)
    }

    private fun arc(
        canvas: Canvas, insetDp: Float, strokeDp: Float,
        track: Paint, progress: Paint, fraction: Float
    ) {
        val inset = (insetDp + strokeDp / 2) * d
        oval.set(inset, inset, width - inset, height - inset)
        canvas.drawArc(oval, 0f, 360f, false, track)
        if (fraction > 0f) canvas.drawArc(oval, START_ANGLE, 360f * fraction, false, progress)
    }
}
