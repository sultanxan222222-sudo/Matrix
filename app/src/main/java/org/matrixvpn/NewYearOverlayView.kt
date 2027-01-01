package org.matrixvpn

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import kotlin.math.sin

/** Subtle New Year snow and evergreen corner decoration; never intercepts touches. */
class NewYearOverlayView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val snow = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(150, 235, 248, 255) }
    private val branch = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(175, 20, 105, 69)
        strokeWidth = 2.2f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val gold = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(232, 190, 104) }
    private val red = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(190, 55, 62) }
    private val flakes = Array(34) { i ->
        floatArrayOf(((i * 73) % 997) / 997f, ((i * 137) % 991) / 991f, (1.1f + (i % 3) * 0.65f) * density)
    }
    private var phase = 0f
    init { isClickable = false; isFocusable = false }
    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        flakes.forEachIndexed { index, p ->
            val y = (p[1] * h + phase * (18f + index % 9)) % h
            val x = p[0] * w + sin((phase + index) * 0.17f) * 5f * density
            canvas.drawCircle(x, y, p[2], snow)
        }
        val edge = 22f * density
        for (i in 0..5) {
            val x = edge + i * 17f * density
            val y = edge * 0.35f + i * 5f * density
            canvas.drawLine(x, y, x + 17f * density, y + 8f * density, branch)
            canvas.drawLine(x + 4f * density, y + 2f * density, x + 1f * density, y + 13f * density, branch)
            canvas.drawLine(x + 12f * density, y + 6f * density, x + 17f * density, y + 16f * density, branch)
            val rx = w - x
            canvas.drawLine(rx, y, rx - 17f * density, y + 8f * density, branch)
            canvas.drawLine(rx - 4f * density, y + 2f * density, rx - 1f * density, y + 13f * density, branch)
            canvas.drawLine(rx - 12f * density, y + 6f * density, rx - 17f * density, y + 16f * density, branch)
            if (i % 2 == 0) {
                canvas.drawCircle(x + 9f * density, y + 7f * density, 3f * density, if (i % 4 == 0) red else gold)
                canvas.drawCircle(rx - 9f * density, y + 7f * density, 3f * density, if (i % 4 == 0) gold else red)
            }
        }
        phase += 0.035f
        postInvalidateDelayed(55L)
    }
}
