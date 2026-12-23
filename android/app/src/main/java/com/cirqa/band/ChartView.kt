/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewConfiguration
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.SortedMap
import kotlin.math.abs

/**
 * A titled time chart from [x0] to [x1] (Unix seconds).
 *  - LINE: points joined unless more than [maxGapSec] apart.
 *  - BARS: one bar per point, [barSec] wide, starting at the point's time.
 *  - STAGES: sleep stages; each point's value holds from its time to the next point (or [x1]).
 * Touching or sliding sideways across the chart shows the time and value under the finger;
 * vertical swipes are left to the scrolling parent.
 */
class ChartView(context: Context) : View(context) {
    enum class Kind { LINE, BARS, STAGES }

    var title = ""
    var kind = Kind.LINE
    var points: SortedMap<Long, Float> = sortedMapOf()
    var x0 = 0L
    var x1 = 1L
    var yMin: Float? = null
    var yMax: Float? = null
    var maxGapSec = 30 * 60L
    var barSec = 3600L
    var color = 0xFF4FC3F7.toInt()
    /** Appended to values in the readout, e.g. " bpm". */
    var unit = ""
    /** A shaded value range drawn behind the data, e.g. the HRV baseline. */
    var band: Pair<Float, Float>? = null
    /** LINE only: name of [points] in the readout when [extra] lines are drawn too. */
    var name = ""
    /** LINE only: more lines on the same axes, named in the readout. */
    var extra: List<Series> = emptyList()

    class Series(val name: String, val points: SortedMap<Long, Float>, val color: Int)

    /** Time spans [start, end) shaded behind the data, e.g. days with a log entry. */
    var spans: List<Pair<Long, Long>> = emptyList()
    var heightDp = 150
    /** Called on a tap (not a sideways slide); used to open the chart full screen. */
    var onOpen: (() -> Unit)? = null
    /**
     * Dragging to reorder: after a hold, [onDragStart] gets the finger's screen Y, then [onDragMove]
     * follows it until [onDragEnd] on release.
     */
    var onDragStart: ((Float) -> Unit)? = null
    var onDragMove: ((Float) -> Unit)? = null
    var onDragEnd: (() -> Unit)? = null
    private var longPressed = false
    private var lastRawY = 0f
    private val longPress = Runnable {
        longPressed = true
        cursorTime = null
        invalidate()
        parent?.requestDisallowInterceptTouchEvent(true) // keep the scroll view from taking the drag
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
        onDragStart?.invoke(lastRawY)
    }

    private val density = resources.displayMetrics.density
    private val zone = ZoneId.systemDefault()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB0B0B0.toInt(); textSize = 11 * density }
    private val titlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE0E0E0.toInt(); textSize = 13 * density }
    private val readoutPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 13 * density; textAlign = Paint.Align.RIGHT
    }
    private val grid = Paint().apply { color = 0xFF404040.toInt(); strokeWidth = density }
    private val cursor = Paint().apply { color = 0xFFFFFFFF.toInt(); strokeWidth = density }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2 * density }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val connector = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = density }
    private val rect = RectF()
    private val hourFormat = DateTimeFormatter.ofPattern("h a", Locale.US).withZone(zone)
    private val minuteFormat = DateTimeFormatter.ofPattern("h:mm", Locale.US).withZone(zone)
    private val readoutTime = DateTimeFormatter.ofPattern("h:mm a", Locale.US).withZone(zone)
    private val weekdayFormat = DateTimeFormatter.ofPattern("EEE", Locale.US).withZone(zone)
    private val dateFormat = DateTimeFormatter.ofPattern("M/d", Locale.US).withZone(zone)
    private val readoutDate = DateTimeFormatter.ofPattern("EEE, MMM d", Locale.US).withZone(zone)
    private val multiDay get() = x1 - x0 > 2 * 86400

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private var downX = 0f
    private var downY = 0f
    private var scrubbing = false
    /** Time under the finger, or null when no readout is shown. */
    private var cursorTime: Long? = null

    private val left get() = 4 * density
    private val right get() = width - 36 * density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val subtitle = if (title.contains(" · ")) 14 else 0
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), ((heightDp + subtitle) * density).toInt())
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = e.x
                downY = e.y
                lastRawY = e.rawY
                scrubbing = false
                longPressed = false
                if (onDragStart != null) postDelayed(longPress, ViewConfiguration.getLongPressTimeout().toLong())
                showCursor(e.x)
            }
            MotionEvent.ACTION_MOVE -> {
                lastRawY = e.rawY
                if (longPressed) {
                    onDragMove?.invoke(e.rawY)
                    return true
                }
                if (abs(e.x - downX) > touchSlop || abs(e.y - downY) > touchSlop) removeCallbacks(longPress)
                if (!scrubbing && abs(e.x - downX) > touchSlop && abs(e.x - downX) > abs(e.y - downY)) {
                    scrubbing = true
                    parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (scrubbing) showCursor(e.x)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                removeCallbacks(longPress)
                if (longPressed) {
                    longPressed = false
                    parent?.requestDisallowInterceptTouchEvent(false)
                    onDragEnd?.invoke()
                    return true
                }
                val tapped = e.actionMasked == MotionEvent.ACTION_UP && !scrubbing && !zoomed &&
                    abs(e.x - downX) < touchSlop && abs(e.y - downY) < touchSlop
                scrubbing = false
                zoomed = false
                // Before onOpen: it re-renders the page and detaches this view.
                parent?.requestDisallowInterceptTouchEvent(false)
                if (tapped) onOpen?.invoke()
            }
        }
        return true
    }

    /** The span the chart was created with; zooming stays inside it. */
    private var fullX0 = 0L
    private var fullX1 = 0L
    /** Closest zoom: one recording interval, the median gap between this chart's readings. */
    private var minSpan = 1L

    private fun recordingInterval(): Long {
        val times = (points.subMap(fullX0, fullX1).keys + extra.flatMap { it.points.subMap(fullX0, fullX1).keys }).sorted()
        val gaps = times.zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        return if (gaps.isEmpty()) fullX1 - fullX0 else gaps[gaps.size / 2]
    }
    /** True from the second finger until all fingers lift, so the gesture isn't also a tap or scrub. */
    private var zoomed = false
    private var lastFocusX = 0f

    private fun fraction(x: Float) = ((x - left) / (right - left)).coerceIn(0f, 1f).toDouble()

    // Pinch zooms the time axis around the fingers; moving both fingers pans.
    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(d: ScaleGestureDetector): Boolean {
            if (fullX1 <= fullX0) {
                fullX0 = x0
                fullX1 = x1
                minSpan = recordingInterval()
            }
            lastFocusX = d.focusX
            return true
        }

        override fun onScale(d: ScaleGestureDetector): Boolean {
            val span = (x1 - x0).toDouble()
            val full = (fullX1 - fullX0).toDouble()
            val newSpan = (span / d.scaleFactor).coerceIn(minOf(minSpan.toDouble(), full), full)
            val focusT = x0 + span * fraction(lastFocusX)
            val start = (focusT - newSpan * fraction(d.focusX)).coerceIn(fullX0.toDouble(), fullX1 - newSpan)
            x0 = start.toLong()
            x1 = (start + newSpan).toLong()
            lastFocusX = d.focusX
            invalidate()
            return true
        }
    })

    override fun dispatchTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (e.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            zoomed = true
            scrubbing = false
            cursorTime = null
            removeCallbacks(longPress)
            parent?.requestDisallowInterceptTouchEvent(true)
            invalidate()
        }
        if (zoomed && e.actionMasked != MotionEvent.ACTION_UP && e.actionMasked != MotionEvent.ACTION_CANCEL) return true
        return super.dispatchTouchEvent(e)
    }

    private fun showCursor(x: Float) {
        val fraction = ((x - left) / (right - left)).coerceIn(0f, 1f)
        // Lookups use t + 1 on a map limited to [x0, x1), so keep t below x1 - 1.
        cursorTime = (x0 + ((x1 - x0) * fraction).toLong()).coerceIn(x0, x1 - 2)
        invalidate()
    }

    private fun x(t: Long) = left + (right - left) * (t - x0) / (x1 - x0).coerceAtLeast(1).toFloat()

    override fun onDraw(canvas: Canvas) {
        // "Name · numbers": the numbers go on a second, smaller line.
        val parts = title.split(" · ", limit = 2)
        val top = (if (parts.size > 1) 36 else 22) * density
        val bottom = height - 18 * density
        canvas.drawText(parts[0], left, 15 * density, titlePaint)
        if (parts.size > 1) canvas.drawText(parts[1], left, 30 * density, text)
        canvas.drawLine(left, bottom, right, bottom, grid)
        drawTimeAxis(canvas, top, bottom)

        // A bar that starts before x0 (a clock hour already under way) is still shown, clipped.
        val shown = points.subMap(if (kind == Kind.BARS) x0 - barSec + 1 else x0, x1)
        val extraShown = if (kind == Kind.LINE) extra.map { it to it.points.subMap(x0, x1) } else emptyList()
        if (shown.isEmpty() && extraShown.all { it.second.isEmpty() }) {
            canvas.drawText("No data", left, (top + bottom) / 2, text)
            return
        }

        if (kind == Kind.STAGES) {
            drawStages(canvas, shown, top, bottom)
        } else {
            val shade = band
            val all = shown.values + extraShown.flatMap { it.second.values }
            val lo = yMin ?: minOf(all.min(), shade?.first ?: Float.MAX_VALUE)
            val hi = (yMax ?: maxOf(all.max(), shade?.second ?: -Float.MAX_VALUE)).let { if (it <= lo) lo + 1 else it }
            fun y(v: Float) = bottom - (bottom - top) * ((v - lo) / (hi - lo)).coerceIn(0f, 1f)
            canvas.drawText(format(hi), right + 4 * density, top + 10 * density, text)
            canvas.drawText(format(lo), right + 4 * density, bottom, text)

            if (shade != null) {
                fill.color = (color and 0x00FFFFFF) or 0x33000000
                canvas.drawRect(left, y(shade.second), right, y(shade.first), fill)
            }
            fill.color = 0x33FFFFFF
            for ((s, e) in spans) {
                if (e <= x0 || s >= x1) continue
                canvas.drawRect(maxOf(x(s), left), top, minOf(x(e), right), bottom, fill)
            }
            line.color = color
            fill.color = color
            if (kind == Kind.BARS) {
                val w = ((right - left) * barSec / (x1 - x0).toFloat() - density).coerceAtLeast(density)
                for ((t, v) in shown) canvas.drawRect(maxOf(x(t), left), y(v), x(t) + w, bottom, fill)
            } else {
                for ((series, c) in listOf(shown to color) + extraShown.map { it.second to it.first.color }) {
                    line.color = c
                    fill.color = c
                    val path = Path()
                    var previous: Long? = null
                    for ((t, v) in series) {
                        if (previous == null || t - previous > maxGapSec) path.moveTo(x(t), y(v)) else path.lineTo(x(t), y(v))
                        previous = t
                    }
                    canvas.drawPath(path, line)
                    if (series.size < 60) for ((t, v) in series) canvas.drawCircle(x(t), y(v), 2.5f * density, fill)
                }
            }
        }
        drawReadout(canvas, shown, extraShown, top, bottom)
    }

    /** Grid lines and labels on whole local hours or minutes, as dense as fits about 8 labels. */
    private fun drawTimeAxis(canvas: Canvas, top: Float, bottom: Float) {
        val span = x1 - x0
        if (multiDay) {
            // Local midnights: every day for a week, every 7th day for longer spans.
            val every = if (span <= 8 * 86400) 1 else 7
            var day = Instant.ofEpochSecond(x0).atZone(zone).toLocalDate()
            var i = 0
            while (true) {
                val t = day.atStartOfDay(zone).toEpochSecond()
                if (t >= x1) break
                if (t >= x0 && i % every == 0) {
                    val px = x(t)
                    canvas.drawLine(px, top, px, bottom, grid)
                    val label = (if (every == 1) weekdayFormat else dateFormat).format(Instant.ofEpochSecond(t))
                    canvas.drawText(label, px + 2 * density, height - 4 * density, text)
                }
                day = day.plusDays(1)
                i++
            }
            return
        }
        val step = TICK_STEPS.firstOrNull { span / it <= 8 } ?: TICK_STEPS.last()
        val offset = zone.rules.getOffset(Instant.ofEpochSecond(x0)).totalSeconds
        var tick = Math.floorDiv(x0 + offset, step) * step - offset
        if (tick < x0) tick += step
        while (tick < x1) {
            val px = x(tick)
            canvas.drawLine(px, top, px, bottom, grid)
            val label = if ((tick + offset) % 3600 == 0L) hourFormat.format(Instant.ofEpochSecond(tick)).lowercase()
            else minuteFormat.format(Instant.ofEpochSecond(tick))
            canvas.drawText(label, px + 2 * density, height - 4 * density, text)
            tick += step
        }
    }

    /**
     * Hypnogram, rows from top: Awake, REM, Light, Deep (unmeasurable is left blank). Each stage is a
     * rounded bar in its row; thin lines join one stage to the next.
     */
    private fun drawStages(canvas: Canvas, shown: SortedMap<Long, Float>, top: Float, bottom: Float) {
        val rowH = (bottom - top) / 4
        val barH = rowH * 0.55f
        STAGE_ROW_NAMES.forEachIndexed { i, name -> canvas.drawText(name, right + 4 * density, top + rowH * i + rowH * 0.62f, text) }
        val entries = shown.entries.toList()
        connector.color = 0xFF606060.toInt()
        var previous: Pair<Float, Int>? = null // x and row where the last stage ended
        for ((i, e) in entries.withIndex()) {
            val row = STAGE_ROWS[e.value.toInt()]
            if (row == null) { previous = null; continue }
            val end = entries.getOrNull(i + 1)?.key ?: x1
            val xs = x(e.key)
            val mid = { r: Int -> top + rowH * r + rowH / 2 }
            previous?.let { (px, pr) -> if (pr != row) canvas.drawLine(px, mid(pr), xs, mid(row), connector) }
            fill.color = STAGE_COLORS[e.value.toInt()]
            rect.set(xs, mid(row) - barH / 2, maxOf(x(end), xs + density), mid(row) + barH / 2)
            canvas.drawRoundRect(rect, 3 * density, 3 * density, fill)
            previous = x(end) to row
        }
    }

    /** Cursor line plus "time  value" at the top right for the point under the finger. */
    private fun drawReadout(
        canvas: Canvas, shown: SortedMap<Long, Float>, extraShown: List<Pair<Series, SortedMap<Long, Float>>>, top: Float, bottom: Float,
    ) {
        val t = cursorTime ?: return
        val label: String
        val at: Long
        when (kind) {
            Kind.LINE -> {
                val all = listOf(name to shown) + extraShown.map { it.first.name to it.second }
                val nearest = all.flatMap { (_, m) ->
                    listOfNotNull(m.headMap(t + 1).let { if (it.isEmpty()) null else it.lastKey() },
                        m.tailMap(t).let { if (it.isEmpty()) null else it.firstKey() })
                }
                at = nearest.minByOrNull { abs(it - t) } ?: return
                val time = (if (multiDay) readoutDate else readoutTime).format(Instant.ofEpochSecond(at))
                label = if (extraShown.isEmpty()) "$time   ${format(shown.getValue(at))}$unit"
                else "$time   " + all.mapNotNull { (n, m) -> m[at]?.let { "$n ${format(it)}$unit" } }.joinToString("  ")
            }
            Kind.BARS -> {
                val head = shown.headMap(t + 1)
                at = if (head.isEmpty()) return else head.lastKey()
                if (t >= at + barSec) return
                val time = if (barSec >= 86400) readoutDate.format(Instant.ofEpochSecond(at))
                else "${hourFormat.format(Instant.ofEpochSecond(at)).lowercase()}–${hourFormat.format(Instant.ofEpochSecond(at + barSec)).lowercase()}"
                label = "$time   ${format(shown.getValue(at))}$unit"
            }
            Kind.STAGES -> {
                val head = shown.headMap(t + 1)
                if (head.isEmpty()) return
                val start = head.lastKey()
                val end = shown.tailMap(t + 1).let { if (it.isEmpty()) x1 else it.firstKey() }
                at = t
                label = "${minuteFormat.format(Instant.ofEpochSecond(start))}–${readoutTime.format(Instant.ofEpochSecond(end))}" +
                    "   ${BandData.SLEEP_STAGES.getOrElse(shown.getValue(start).toInt()) { "?" }}"
            }
        }
        val cx = maxOf(x(at), left)
        canvas.drawLine(cx, top, cx, bottom, cursor)
        canvas.drawText(label, width.toFloat(), 15 * density, readoutPaint)
    }

    private fun format(v: Float) = if (v >= 100 || v == v.toInt().toFloat()) v.toInt().toString() else "%.1f".format(v)

    companion object {
        /** Indexed by sleep_level: unmeasurable, awake, light, deep, REM. */
        val STAGE_COLORS = intArrayOf(0xFF606060.toInt(), 0xFFF48FB1.toInt(), 0xFF64B5F6.toInt(), 0xFF1A3C8F.toInt(), 0xFFB388FF.toInt())
        private val STAGE_ROWS = mapOf(1 to 0, 4 to 1, 2 to 2, 3 to 3)
        private val STAGE_ROW_NAMES = listOf("Awake", "REM", "Light", "Deep")
        /** Seconds between time labels: 5, 10, 15, 30 minutes, then 1, 2, 3, 6 hours. */
        private val TICK_STEPS = longArrayOf(300, 600, 900, 1800, 3600, 7200, 10800, 21600)
    }
}
