/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import kotlin.math.abs

/**
 * Several X series against several Y series on one plot. Each observation (a day or an hour) has a
 * value per X and per Y. Every series is scaled to its own range: Y series get a color each, X
 * series a marker shape each, with their scales listed under the plot. A time X is drawn as lines.
 * Touching selects the nearest observation and reports it through [onSelect].
 */
class XYChartView(context: Context) : View(context) {
    class Obs(val label: String, val x: List<Float?>, val y: List<Float?>)

    var xNames: List<String> = emptyList()
    /** Per X: true when it's time, drawn as connected lines and labelled with [timeLabel]. */
    var xIsTime: List<Boolean> = emptyList()
    var yNames: List<String> = emptyList()
    var rows: List<Obs> = emptyList()
    var timeLabel: (Float) -> String = { it.toString() }
    var onSelect: ((Obs?) -> Unit)? = null

    private val density = resources.displayMetrics.density
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB0B0B0.toInt(); textSize = 11 * density }
    private val grid = Paint().apply { color = 0xFF404040.toInt(); strokeWidth = density }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val stroke = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * density }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * density; color = 0xFFFFFFFF.toInt() }
    private var selected: Int? = null

    private val plotTop get() = 6 * density
    private val plotBottom get() = (200 * density)
    private val left get() = 4 * density
    private val right get() = width - 4 * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val scaleRows = xNames.size
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), ((206 + 16 * scaleRows) * density).toInt())
    }

    private fun range(values: List<Float>): Pair<Float, Float> {
        if (values.isEmpty()) return 0f to 1f
        val lo = values.min()
        val hi = values.max()
        if (hi <= lo) return lo - 1 to hi + 1
        val pad = (hi - lo) * 0.05f
        return lo - pad to hi + pad
    }

    private val xRanges get() = xNames.indices.map { i -> range(rows.mapNotNull { it.x[i] }) }
    private val yRanges get() = yNames.indices.map { j -> range(rows.mapNotNull { it.y[j] }) }

    /** Visible part of every series' range, as fractions 0..1 (pinch zoom and two-finger pan). */
    private var vx0 = 0.0
    private var vx1 = 1.0
    private var vy0 = 0.0
    private var vy1 = 1.0

    private fun px(v: Float, r: Pair<Float, Float>) =
        left + (right - left) * (((v - r.first) / (r.second - r.first) - vx0) / (vx1 - vx0)).toFloat()
    private fun py(v: Float, r: Pair<Float, Float>) =
        plotBottom - (plotBottom - plotTop) * (((v - r.first) / (r.second - r.first) - vy0) / (vy1 - vy0)).toFloat()
    /** The visible slice of range [r]. */
    private fun visible(r: Pair<Float, Float>) =
        (r.first + (r.second - r.first) * vx0).toFloat() to (r.first + (r.second - r.first) * vx1).toFloat()

    override fun onDraw(canvas: Canvas) {
        canvas.drawLine(left, plotBottom, right, plotBottom, grid)
        canvas.drawLine(left, plotTop, left, plotBottom, grid)
        if (rows.isEmpty() || xNames.isEmpty() || yNames.isEmpty()) {
            canvas.drawText("No data", left + 8 * density, (plotTop + plotBottom) / 2, text)
            return
        }
        val xr = xRanges
        val yr = yRanges
        canvas.save()
        canvas.clipRect(left, plotTop - 8 * density, right, plotBottom)
        for (j in yNames.indices) {
            val color = COLORS[j % COLORS.size]
            fill.color = color
            stroke.color = color
            for (i in xNames.indices) {
                val pts = rows.mapNotNull { o -> val x = o.x[i] ?: return@mapNotNull null; val y = o.y[j] ?: return@mapNotNull null; x to y }
                if (xIsTime.getOrElse(i) { false }) {
                    val path = Path()
                    for ((k, p) in pts.sortedBy { it.first }.withIndex()) {
                        if (k == 0) path.moveTo(px(p.first, xr[i]), py(p.second, yr[j])) else path.lineTo(px(p.first, xr[i]), py(p.second, yr[j]))
                    }
                    canvas.drawPath(path, stroke)
                }
                for ((x, y) in pts) marker(canvas, i, px(x, xr[i]), py(y, yr[j]), 3.5f * density)
            }
        }
        selected?.let { s ->
            val o = rows.getOrNull(s) ?: return@let
            for (j in yNames.indices) for (i in xNames.indices) {
                val x = o.x[i] ?: continue
                val y = o.y[j] ?: continue
                canvas.drawCircle(px(x, xr[i]), py(y, yr[j]), 7 * density, ring)
            }
        }
        canvas.restore()
        // Scales: one row per X, its shape, name and range.
        var rowY = plotBottom + 14 * density
        for (i in xNames.indices) {
            fill.color = 0xFFB0B0B0.toInt()
            marker(canvas, i, left + 4 * density, rowY - 4 * density, 3.5f * density)
            val (vlo, vhi) = visible(xr[i])
            val lo = if (xIsTime[i]) timeLabel(vlo) else fmt(vlo)
            val hi = if (xIsTime[i]) timeLabel(vhi) else fmt(vhi)
            text.textAlign = Paint.Align.LEFT
            canvas.drawText("$lo", left + 12 * density, rowY, text)
            text.textAlign = Paint.Align.CENTER
            canvas.drawText(xNames[i], (left + right) / 2, rowY, text)
            text.textAlign = Paint.Align.RIGHT
            canvas.drawText(hi, right, rowY, text)
            text.textAlign = Paint.Align.LEFT
            rowY += 16 * density
        }
    }

    /** X series [i]'s marker: circle, square, triangle, diamond, then repeating. */
    private fun marker(canvas: Canvas, i: Int, x: Float, y: Float, r: Float) {
        when (i % 4) {
            0 -> canvas.drawCircle(x, y, r, fill)
            1 -> canvas.drawRect(x - r, y - r, x + r, y + r, fill)
            2 -> canvas.drawPath(Path().apply { moveTo(x, y - r * 1.2f); lineTo(x + r * 1.2f, y + r); lineTo(x - r * 1.2f, y + r); close() }, fill)
            else -> canvas.drawPath(Path().apply { moveTo(x, y - r * 1.3f); lineTo(x + r * 1.3f, y); lineTo(x, y + r * 1.3f); lineTo(x - r * 1.3f, y); close() }, fill)
        }
    }

    private var zoomed = false
    private var lastFocusX = 0f
    private var lastFocusY = 0f
    /** Closest zoom per axis, as a fraction of the range: the median gap between recorded values, widest series. */
    private var minX = 1.0
    private var minY = 1.0

    private fun minFraction(series: List<List<Float>>, ranges: List<Pair<Float, Float>>): Double =
        series.indices.maxOfOrNull { i ->
            val gaps = series[i].distinct().sorted().zipWithNext { a, b -> b - a }.sorted()
            if (gaps.isEmpty()) 1.0 else (gaps[gaps.size / 2] / (ranges[i].second - ranges[i].first)).toDouble()
        }?.coerceIn(0.0, 1.0) ?: 1.0

    // Pinch zooms both axes around the fingers; moving both fingers pans.
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            lastFocusX = d.focusX
            lastFocusY = d.focusY
            minX = minFraction(xNames.indices.map { i -> rows.mapNotNull { it.x[i] } }, xRanges)
            minY = minFraction(yNames.indices.map { j -> rows.mapNotNull { it.y[j] } }, yRanges)
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            fun fx(x: Float) = ((x - left) / (right - left)).coerceIn(0f, 1f).toDouble()
            fun fy(y: Float) = ((plotBottom - y) / (plotBottom - plotTop)).coerceIn(0f, 1f).toDouble()
            fun zoom(a: Double, b: Double, oldF: Double, newF: Double, min: Double): Pair<Double, Double> {
                val span = b - a
                val newSpan = (span / d.scaleFactor).coerceIn(min, 1.0)
                val anchor = a + span * oldF
                val start = (anchor - newSpan * newF).coerceIn(0.0, 1.0 - newSpan)
                return start to start + newSpan
            }
            zoom(vx0, vx1, fx(lastFocusX), fx(d.focusX), minX).let { vx0 = it.first; vx1 = it.second }
            zoom(vy0, vy1, fy(lastFocusY), fy(d.focusY), minY).let { vy0 = it.first; vy1 = it.second }
            lastFocusX = d.focusX
            lastFocusY = d.focusY
            invalidate()
            return true
        }
    })

    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> zoomed = false
            MotionEvent.ACTION_POINTER_DOWN -> zoomed = true
        }
        if (zoomed) return true // a pinch doesn't also select points
        if (e.actionMasked != MotionEvent.ACTION_DOWN && e.actionMasked != MotionEvent.ACTION_MOVE) return true
        if (e.actionMasked == MotionEvent.ACTION_DOWN) parent?.requestDisallowInterceptTouchEvent(true)
        val xr = xRanges
        val yr = yRanges
        var best: Int? = null
        var bestD = Float.MAX_VALUE
        for ((k, o) in rows.withIndex()) for (i in xNames.indices) for (j in yNames.indices) {
            val x = o.x[i] ?: continue
            val y = o.y[j] ?: continue
            val d = abs(px(x, xr[i]) - e.x) + abs(py(y, yr[j]) - e.y)
            if (d < bestD) { bestD = d; best = k }
        }
        if (best != selected) {
            selected = best
            invalidate()
            onSelect?.invoke(best?.let { rows[it] })
        }
        return true
    }

    private fun fmt(v: Float) = if (abs(v) >= 100) "%,d".format(v.toInt()) else "%.1f".format(v)

    companion object {
        val COLORS = intArrayOf(0xFFB388FF.toInt(), 0xFF4FC3F7.toInt(), 0xFFFFB74D.toInt(), 0xFF81C784.toInt(), 0xFFE57373.toInt(), 0xFF4DB6AC.toInt())
        val SHAPES = listOf("●", "■", "▲", "◆")
    }
}

object Stats {
    /** Pearson correlation, or null with fewer than 3 points or no spread. */
    fun r(p: List<Pair<Float, Float>>): Double? {
        if (p.size < 3) return null
        val mx = p.map { it.first.toDouble() }.average()
        val my = p.map { it.second.toDouble() }.average()
        val sxx = p.sumOf { (it.first - mx) * (it.first - mx) }
        val syy = p.sumOf { (it.second - my) * (it.second - my) }
        if (sxx == 0.0 || syy == 0.0) return null
        return p.sumOf { (it.first - mx) * (it.second - my) } / kotlin.math.sqrt(sxx * syy)
    }
}
