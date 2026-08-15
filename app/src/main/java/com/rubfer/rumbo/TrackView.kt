package com.rubfer.rumbo

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.tan

/**
 * Route map: OpenStreetMap tiles when there's a connection, breadcrumb-on-grid when there
 * isn't. Both use the same Web Mercator projection, so the track lines up with the tiles and
 * still looks right offline — an offline map that silently mis-projects would be worse than
 * no map at all.
 *
 * Tiles are cached to disk, so a route you've run before draws instantly with no network.
 */
class TrackView @JvmOverloads constructor(
    ctx: Context, attrs: AttributeSet? = null, defStyle: Int = 0
) : View(ctx, attrs, defStyle) {

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#FF3B30")
    }
    private val trackHalo = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 8f
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        color = Color.parseColor("#66000000")
    }
    private val startPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#FFFFFF") }
    private val herePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.parseColor("#3DDC84") }
    private val hereRing = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2.5f; color = Color.WHITE
    }
    private val hintPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8A9099"); textSize = 12f; textAlign = Paint.Align.CENTER
    }
    private val attribPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B0FFFFFF"); textSize = 8f; textAlign = Paint.Align.RIGHT
    }
    private val attribBg = Paint().apply { color = Color.parseColor("#66000000") }
    private val scalePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; strokeWidth = 2f
    }
    private val bgPaint = Paint().apply { color = Color.parseColor("#0B0D10") }
    private val gridPaint = Paint().apply { color = Color.parseColor("#1C2026"); strokeWidth = 1f }

    private val path = android.graphics.Path()

    /**
     * Points to draw instead of the live track — set when showing a finished run's summary.
     * Null means "follow the session in progress".
     */
    var overridePoints: List<DoubleArray>? = null
        set(value) { field = value; invalidate() }

    // ---------------------------------------------------------------- Web Mercator

    private fun worldX(lon: Double, z: Int) = (lon + 180.0) / 360.0 * TileCache.TILE_SIZE * (1 shl z)

    private fun worldY(lat: Double, z: Int): Double {
        val r = Math.toRadians(lat)
        return (1.0 - ln(tan(r) + 1.0 / cos(r)) / PI) / 2.0 * TileCache.TILE_SIZE * (1 shl z)
    }

    override fun onDraw(canvas: Canvas) {
        val pts = overridePoints ?: GnssService.trackSnapshot()
        val w = width.toFloat()
        val h = height.toFloat()

        canvas.drawRect(0f, 0f, w, h, bgPaint)

        if (pts.isEmpty()) {
            drawGrid(canvas, w, h)
            canvas.drawText("no track yet", w / 2, h / 2, hintPaint)
            return
        }

        var minLat = 90.0; var maxLat = -90.0
        var minLon = 180.0; var maxLon = -180.0
        for (p in pts) {
            if (p[0] < minLat) minLat = p[0]; if (p[0] > maxLat) maxLat = p[0]
            if (p[1] < minLon) minLon = p[1]; if (p[1] > maxLon) maxLon = p[1]
        }

        val pad = 16f
        val z = chooseZoom(minLat, maxLat, minLon, maxLon, w - 2 * pad, h - 2 * pad)

        // Centre the bounding box; origin is the world pixel at the view's top-left.
        val cx = (worldX(minLon, z) + worldX(maxLon, z)) / 2
        val cy = (worldY(minLat, z) + worldY(maxLat, z)) / 2
        val originX = cx - w / 2
        val originY = cy - h / 2

        val drewTiles = drawTiles(canvas, z, originX, originY, w, h)
        if (!drewTiles) drawGrid(canvas, w, h)

        if (pts.size >= 2) {
            path.reset()
            path.moveTo((worldX(pts[0][1], z) - originX).toFloat(), (worldY(pts[0][0], z) - originY).toFloat())
            for (i in 1 until pts.size) {
                path.lineTo(
                    (worldX(pts[i][1], z) - originX).toFloat(),
                    (worldY(pts[i][0], z) - originY).toFloat()
                )
            }
            canvas.drawPath(path, trackHalo)
            canvas.drawPath(path, trackPaint)
        }

        val first = pts[0]
        canvas.drawCircle(
            (worldX(first[1], z) - originX).toFloat(),
            (worldY(first[0], z) - originY).toFloat(), 4f, startPaint
        )

        val last = pts[pts.size - 1]
        val lx = (worldX(last[1], z) - originX).toFloat()
        val ly = (worldY(last[0], z) - originY).toFloat()
        canvas.drawCircle(lx, ly, 6f, herePaint)
        canvas.drawCircle(lx, ly, 9f, hereRing)

        drawScaleBar(canvas, w, h, z, (minLat + maxLat) / 2)
        if (drewTiles) drawAttribution(canvas, w, h)
    }

    /** Largest zoom at which the whole track still fits the view. */
    private fun chooseZoom(
        minLat: Double, maxLat: Double, minLon: Double, maxLon: Double, availW: Float, availH: Float
    ): Int {
        for (z in 19 downTo 2) {
            val spanX = abs(worldX(maxLon, z) - worldX(minLon, z))
            val spanY = abs(worldY(minLat, z) - worldY(maxLat, z))
            if (spanX <= availW && spanY <= availH) return z
        }
        return 2
    }

    /** @return true if at least one real tile was painted. */
    private fun drawTiles(canvas: Canvas, z: Int, originX: Double, originY: Double, w: Float, h: Float): Boolean {
        val n = 1 shl z
        val t0x = Math.floorDiv(originX.toInt(), TileCache.TILE_SIZE)
        val t0y = Math.floorDiv(originY.toInt(), TileCache.TILE_SIZE)
        val t1x = Math.floorDiv((originX + w).toInt(), TileCache.TILE_SIZE)
        val t1y = Math.floorDiv((originY + h).toInt(), TileCache.TILE_SIZE)

        var any = false
        for (tx in t0x..t1x) for (ty in t0y..t1y) {
            if (tx < 0 || ty < 0 || tx >= n || ty >= n) continue
            val bmp = TileCache.get(context, z, tx, ty) { postInvalidate() } ?: continue
            canvas.drawBitmap(
                bmp,
                (tx.toDouble() * TileCache.TILE_SIZE - originX).toFloat(),
                (ty.toDouble() * TileCache.TILE_SIZE - originY).toFloat(),
                null
            )
            any = true
        }
        return any
    }

    /** Graph paper, so an offline route still reads as a shape in space. */
    private fun drawGrid(canvas: Canvas, w: Float, h: Float) {
        val step = w / 6f
        var x = step
        while (x < w) { canvas.drawLine(x, 0f, x, h, gridPaint); x += step }
        var y = step
        while (y < h) { canvas.drawLine(0f, y, w, y, gridPaint); y += step }
    }

    private fun drawAttribution(canvas: Canvas, w: Float, h: Float) {
        val text = "© OpenStreetMap"
        val tw = attribPaint.measureText(text)
        canvas.drawRect(w - tw - 8f, h - 22f, w, h - 8f, attribBg)
        canvas.drawText(text, w - 3f, h - 12f, attribPaint)
    }

    /** Scale bar snapped to a round distance, using the real metres-per-pixel at this latitude. */
    private fun drawScaleBar(canvas: Canvas, w: Float, h: Float, z: Int, lat: Double) {
        val metresPerPixel = 156543.03392 * cos(Math.toRadians(lat)) / (1 shl z)
        if (metresPerPixel <= 0 || !metresPerPixel.isFinite()) return

        val target = (w * 0.3) * metresPerPixel
        val nice = listOf(10, 25, 50, 100, 250, 500, 1000, 2000, 5000)
            .minByOrNull { abs(it - target) } ?: return
        val barPx = (nice / metresPerPixel).toFloat()
        if (barPx < 12f || barPx > w * 0.8f) return

        val y = h - 12f
        val x0 = 12f
        canvas.drawLine(x0, y, x0 + barPx, y, scalePaint)
        canvas.drawLine(x0, y - 3f, x0, y + 3f, scalePaint)
        canvas.drawLine(x0 + barPx, y - 3f, x0 + barPx, y + 3f, scalePaint)

        val label = if (nice >= 1000) "${(nice / 1000.0).roundToInt()} km" else "$nice m"
        hintPaint.textAlign = Paint.Align.LEFT
        hintPaint.color = Color.WHITE
        canvas.drawText(label, x0, y - 5f, hintPaint)
        hintPaint.color = Color.parseColor("#8A9099")
        hintPaint.textAlign = Paint.Align.CENTER
    }
}
