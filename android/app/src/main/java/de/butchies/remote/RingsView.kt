package de.butchies.remote

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.*
import android.view.View
import android.view.animation.LinearInterpolator

/** Start-Animation: leuchtende blaue Ringe auf Weiß. Kein Bild, nur Zeichnen. */
class RingsView(ctx: Context) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND }
    private val cols = intArrayOf(0xFF1D4ED8.toInt(), 0xFF0EA5E9.toInt(), 0xFF38BDF8.toInt())
    private var t = 0f
    private val anim = ValueAnimator.ofFloat(0f, 1f).apply {
        duration = 2600; interpolator = LinearInterpolator(); repeatCount = ValueAnimator.INFINITE
        addUpdateListener { t = it.animatedFraction; invalidate() }
    }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); anim.start() }
    override fun onDetachedFromWindow() { anim.cancel(); super.onDetachedFromWindow() }
    override fun onDraw(c: Canvas) {
        c.drawColor(0xFFF8FBFF.toInt())
        val cx = width / 2f; val cy = height * 0.4f; val u = width / 360f
        for (i in 0..2) {
            p.color = cols[i]; p.strokeWidth = 9f * u
            p.setShadowLayer(14f * u, 0f, 0f, cols[i])
            val r = (110f - i * 30f) * u
            val rot = t * 360f * (if (i % 2 == 0) 1 else -1) * (1 + i * 0.5f)
            c.save(); c.rotate(rot, cx, cy)
            c.drawArc(cx - r, cy - r, cx + r, cy + r, 0f, 290f, false, p)
            c.restore()
        }
    }
}
