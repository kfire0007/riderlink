package com.riderlink.intercom.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View
import kotlin.math.min

/**
 * The ring around the talk switch: it swells with the rider's own mic level, so a glance shows the
 * mic is hearing them. Thin and faint when quiet, thicker and brighter while they speak.
 */
class MicLevelRing @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private var shown = 0f
    private var color = 0

    /** [level] 0..1; [speaking] brightens it. Smoothed: rises fast, falls slowly. */
    fun show(level: Float, speaking: Boolean, ringColor: Int) {
        val target = level.coerceIn(0f, 1f)
        shown = if (target > shown) shown + (target - shown) * 0.6f else shown + (target - shown) * 0.15f
        color = ringColor
        paint.alpha = 0
        alphaFor = if (speaking) 1f else 0.45f
        invalidate()
    }

    private var alphaFor = 0.45f

    override fun onDraw(canvas: Canvas) {
        if (shown < 0.02f || color == 0) return
        val density = resources.displayMetrics.density
        val maxStroke = 12f * density
        val stroke = 2f * density + maxStroke * shown
        val r = min(width, height) / 2f - maxStroke / 2f - 2f * density
        paint.color = color
        paint.strokeWidth = stroke
        paint.alpha = (255 * alphaFor * (0.35f + 0.65f * shown)).toInt().coerceIn(0, 255)
        canvas.drawCircle(width / 2f, height / 2f, r, paint)
    }
}
