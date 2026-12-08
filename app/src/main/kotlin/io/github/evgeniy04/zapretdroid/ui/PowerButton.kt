package io.github.evgeniy04.zapretdroid.ui

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.view.MotionEvent
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator

/**
 * The big round on/off button of the main screen. Drawn in code: a coloured disc with a power
 * sign and soft rings around it that "breathe" while the bypass works and pulse while it starts.
 */
class PowerButton(ctx: Context) : View(ctx) {
    private val disc = Paint(Paint.ANTI_ALIAS_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG)
    private val glyph = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
    }
    private val arc = RectF()
    private var color = 0xFF94A3B8.toInt()
    private var phase = 0f
    private var mode = MODE_STILL
    private var colorAnim: ValueAnimator? = null
    private var pulse: ValueAnimator? = null
    private var gradientFor = 0
    private var gradientSize = 0
    private var active = false

    /** Animations run only while the screen is in front (call from onResume / onPause). */
    fun setActive(on: Boolean) {
        if (on == active) return
        active = on
        restartPulse()
    }

    init {
        isClickable = true
        isFocusable = true
    }

    /** [newMode]: [MODE_STILL] no motion, [MODE_BREATHE] slow rings, [MODE_PULSE] fast rings. */
    fun show(newColor: Int, newMode: Int) {
        if (newColor != color) {
            colorAnim?.cancel()
            if (!isAttachedToWindow) { color = newColor; invalidate() } else {
                colorAnim = ValueAnimator.ofObject(ArgbEvaluator(), color, newColor).apply {
                    duration = 350
                    addUpdateListener { color = it.animatedValue as Int; invalidate() }
                    start()
                }
            }
        }
        if (newMode != mode) {
            mode = newMode
            restartPulse()
        }
    }

    private fun restartPulse() {
        pulse?.cancel()
        pulse = null
        phase = 0f
        if (mode != MODE_STILL && active && isAttachedToWindow) {
            pulse = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = if (mode == MODE_PULSE) 1100 else 3200
                repeatCount = ValueAnimator.INFINITE
                repeatMode = ValueAnimator.REVERSE
                interpolator = AccelerateDecelerateInterpolator()
                addUpdateListener { phase = it.animatedValue as Float; invalidate() }
                start()
            }
        }
        invalidate()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        restartPulse()
    }

    override fun onDetachedFromWindow() {
        pulse?.cancel(); pulse = null
        colorAnim?.cancel(); colorAnim = null
        super.onDetachedFromWindow()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val want = (220 * resources.displayMetrics.density).toInt()
        val w = resolveSize(want, widthMeasureSpec)
        val h = resolveSize(want, heightMeasureSpec)
        val s = minOf(w, h)
        setMeasuredDimension(s, s)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> animate().scaleX(0.95f).scaleY(0.95f).setDuration(90).start()
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }
        return super.onTouchEvent(event)
    }

    private fun lighter(c: Int, by: Float): Int {
        fun ch(v: Int) = (v + (255 - v) * by).toInt().coerceIn(0, 255)
        return Color.rgb(ch(Color.red(c)), ch(Color.green(c)), ch(Color.blue(c)))
    }

    override fun onDraw(canvas: Canvas) {
        val size = width.toFloat()
        val cx = size / 2
        val cy = size / 2
        val r = size * 0.33f
        // rings
        ring.color = color
        val grow = if (mode == MODE_STILL) 0.5f else phase
        ring.alpha = (22 + 14 * (1 - grow)).toInt()
        canvas.drawCircle(cx, cy, r + size * (0.10f + 0.065f * grow), ring)
        ring.alpha = (44 + 20 * (1 - grow)).toInt()
        canvas.drawCircle(cx, cy, r + size * (0.045f + 0.035f * grow), ring)
        // disc
        if (gradientFor != color || gradientSize != width) {
            disc.shader = LinearGradient(0f, cy - r, 0f, cy + r, lighter(color, 0.22f), color, Shader.TileMode.CLAMP)
            gradientFor = color
            gradientSize = width
        }
        canvas.drawCircle(cx, cy, r, disc)
        // power sign
        val g = r * 0.40f
        glyph.strokeWidth = r * 0.115f
        arc.set(cx - g, cy - g + r * 0.04f, cx + g, cy + g + r * 0.04f)
        canvas.drawArc(arc, -60f, 300f, false, glyph)
        canvas.drawLine(cx, cy - g * 1.12f, cx, cy - g * 0.12f, glyph)
    }

    companion object {
        const val MODE_STILL = 0
        const val MODE_BREATHE = 1
        const val MODE_PULSE = 2
    }
}
