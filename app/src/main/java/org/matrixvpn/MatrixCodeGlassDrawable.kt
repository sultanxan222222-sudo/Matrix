package org.matrixvpn

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.os.SystemClock
import kotlin.random.Random

/**
 * Animated glass button background. Matrix glyphs are clipped to the rounded
 * glass surface and remain decorative; they never intercept button touches.
 */
class MatrixCodeGlassDrawable(
    private val tint: Int,
    private val stroke: Int,
    private val cornerRadiusPx: Float
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyphPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = android.graphics.Typeface.MONOSPACE
        textSize = 10f
    }
    private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.15f
    }
    private val symbols = "01アイウエオカキクケコサシスセソタチツテト"
    private val random = Random(731)
    private var frame = 0L
    private var lastFrameAt = 0L
    private val density = 1f

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.isEmpty) return
        val rect = RectF(b)
        val save = canvas.save()
        val path = Path().apply { addRoundRect(rect, cornerRadiusPx, cornerRadiusPx, Path.Direction.CW) }
        fillPaint.color = Color.argb(156, 8, 24, 19)
        canvas.drawPath(path, fillPaint)
        fillPaint.color = Color.argb(92, Color.red(tint), Color.green(tint), Color.blue(tint))
        canvas.drawPath(path, fillPaint)

        canvas.clipPath(path)
        val columnGap = 18f
        val glyphSize = 9f
        val columns = (b.width() / columnGap).toInt().coerceAtLeast(1)
        val rows = (b.height() / 12f).toInt().coerceAtLeast(2)
        glyphPaint.textSize = glyphSize
        for (column in 0 until columns) {
            val x = b.left + column * columnGap + 3f
            val offset = (frame * (0.32f + (column % 4) * 0.11f) + column * 7.3f) % (rows * 12f + 28f)
            for (row in -1..rows) {
                val y = b.top + row * 12f + offset
                if (y < b.top - 10f || y > b.bottom + 10f) continue
                val alpha = if ((row + column + frame.toInt() / 5) % 4 == 0) 220 else 92
                glyphPaint.color = Color.argb(alpha, 80, 255, 142)
                val code = symbols[(column * 11 + row * 7 + frame.toInt() / 3).mod(symbols.length)]
                canvas.drawText(code.toString(), x, y, glyphPaint)
            }
        }
        canvas.restoreToCount(save)
        borderPaint.color = stroke
        canvas.drawPath(path, borderPaint)
        frame++
        val now = SystemClock.uptimeMillis()
        if (now - lastFrameAt >= 45L) {
            lastFrameAt = now
            scheduleSelf({ invalidateSelf() }, now + 45L)
        }
    }

    override fun setAlpha(alpha: Int) { fillPaint.alpha = alpha }
    override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
        fillPaint.colorFilter = colorFilter
        glyphPaint.colorFilter = colorFilter
    }
    @Deprecated("Deprecated in Java")
    override fun getOpacity(): Int = android.graphics.PixelFormat.TRANSLUCENT
}
