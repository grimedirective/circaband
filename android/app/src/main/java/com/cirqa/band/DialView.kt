/*  Copyright (C) 2026 the Cirqa app authors.
    Licensed under the GNU Affero General Public License v3 or later. See LICENSE. */
package com.cirqa.band

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** A ring filled to [fraction] (0-1) with [value] in the middle, [label] underneath and an optional [detail] line. */
class DialView(context: Context) : View(context) {
    var fraction: Float? = null
    var value = "–"
    var label = ""
    var detail = ""
    var color = 0xFFB388FF.toInt()

    private val density = resources.displayMetrics.density
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8 * density; color = 0xFF333333.toInt()
    }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 8 * density; strokeCap = Paint.Cap.ROUND
    }
    private val valuePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); textSize = 20 * density; textAlign = Paint.Align.CENTER; isFakeBoldText = true
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFB0B0B0.toInt(); textSize = 12 * density; textAlign = Paint.Align.CENTER
    }
    private val oval = RectF()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(MeasureSpec.getSize(widthMeasureSpec), ((if (detail.isEmpty()) 118 else 134) * density).toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val ring = 88 * density
        val cx = width / 2f
        val top = 6 * density
        oval.set(cx - ring / 2, top, cx + ring / 2, top + ring)
        canvas.drawArc(oval, 0f, 360f, false, track)
        fraction?.let {
            arc.color = color
            canvas.drawArc(oval, -90f, 360f * it.coerceIn(0f, 1f), false, arc)
        }
        canvas.drawText(value, cx, oval.centerY() + 7 * density, valuePaint)
        val labelY = top + ring + 20 * density
        canvas.drawText(label, cx, labelY, labelPaint)
        if (detail.isNotEmpty()) canvas.drawText(detail, cx, labelY + 16 * density, labelPaint)
    }
}
