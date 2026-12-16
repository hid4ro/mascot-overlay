package jp.hiromu.myuchan.mascot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.os.Build
import android.view.View
import android.view.animation.LinearInterpolator

internal class GestureDiagram(context: Context, private val kind: Kind) : View(context) {
    enum class Kind(val duration: Long, val still: Float) {
        TAP(1600, .40f), DOUBLE_TAP(2000, .38f), DRAG(2600, .42f),
        PINCH(2200, .60f), HOLD(2400, .48f), EDGE(2300, .38f), BUBBLE(2200, .48f)
    }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var frame = kind.still
    private var playing = false
    private var animator: ValueAnimator? = null

    init {
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipToOutline = true
    }

    fun setPlaying(play: Boolean) {
        playing = play
        updateAnimation()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        updateAnimation()
    }

    override fun onDetachedFromWindow() {
        stopAnimation()
        super.onDetachedFromWindow()
    }

    private fun updateAnimation() {
        val motionEnabled = Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ValueAnimator.areAnimatorsEnabled()
        if (!playing || !isAttachedToWindow || !motionEnabled) {
            stopAnimation()
        } else if (animator == null) {
            animator = ValueAnimator.ofFloat(0f, 1f).apply {
                duration = kind.duration
                repeatCount = ValueAnimator.INFINITE
                interpolator = LinearInterpolator()
                addUpdateListener {
                    frame = it.animatedValue as Float
                    invalidate()
                }
                start()
            }
        }
    }

    private fun stopAnimation() {
        animator?.cancel()
        animator = null
        frame = kind.still
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.translate(width / 2f, height / 2f)
        val unit = minOf(resources.displayMetrics.density, width / 124f)
        canvas.scale(unit, unit)
        when (kind) {
            Kind.TAP -> {
                val hop = span(.50f, .60f) * (1f - span(.60f, .78f))
                mascot(canvas, y = -6f * hop, scale = 1f - .12f * pulse(.20f, .35f, .55f))
                finger(canvas, scale = 1.6f - .8f * span(.20f, .55f), opacity = pulse(.20f, .35f, .75f))
            }
            Kind.DOUBLE_TAP -> {
                val press = maxOf(pulse(.10f, .18f, .27f), pulse(.30f, .38f, .50f))
                mascot(canvas, scale = 1f - .16f * press)
                finger(canvas, scale = 1.4f - .55f * press, opacity = press)
            }
            Kind.DRAG -> {
                val x = -40f + 60f * span(.10f, .55f)
                val snap = span(.55f, .70f)
                mascot(canvas, x + 28f * snap, 16f * snap)
                finger(canvas, x, opacity = span(0f, .10f) * (1f - span(.55f, .62f)))
            }
            Kind.PINCH -> {
                val spread = span(.15f, .60f)
                mascot(canvas, scale = .7f + .65f * spread)
                finger(canvas, -8f - 22f * spread)
                finger(canvas, 8f + 22f * spread)
            }
            Kind.HOLD -> {
                val tuck = span(.50f, .75f) * (1f - span(.85f, 1f))
                mascot(canvas, y = 8f * tuck, scale = 1f - .45f * tuck)
                val ring = 1.4f - .4f * span(0f, .15f) + .5f * span(.15f, .50f)
                finger(canvas, scale = ring, opacity = span(0f, .15f) * (1f - span(.50f, .65f)))
            }
            Kind.EDGE -> {
                val edge = width / (2f * unit)
                val swipe = span(.15f, .45f) * (1f - span(.60f, .90f))
                mascot(canvas, edge - 25f + 29f * swipe, -12f)
                finger(canvas, edge - 35f + 31f * swipe, -12f, opacity = maxOf(
                    pulse(.08f, .35f, .52f), pulse(.58f, .78f, .96f)
                ))
            }
            Kind.BUBBLE -> {
                val x = -20f + 40f * span(.15f, .65f)
                mascot(canvas, x, 15f, .75f)
                paint.color = 0xFFC9B3F5.toInt()
                canvas.drawRoundRect(x - 38f, -23f, x + 38f, 3f, 13f, 13f, paint)
                paint.color = 0xFFF3EDFC.toInt()
                canvas.drawRoundRect(x - 36f, -21f, x + 36f, 1f, 11f, 11f, paint)
                finger(canvas, x, -10f, opacity = pulse(.08f, .25f, .75f))
            }
        }
        canvas.restore()
    }

    private fun span(start: Float, end: Float) = ((frame - start) / (end - start)).coerceIn(0f, 1f)

    private fun pulse(start: Float, peak: Float, end: Float) = span(start, peak) * (1f - span(peak, end))

    private fun mascot(canvas: Canvas, x: Float = 0f, y: Float = 0f, scale: Float = 1f) {
        paint.color = 0x55C9B3F5
        canvas.drawCircle(x, y, 17f * scale, paint)
        paint.color = 0xFF6A3FC9.toInt()
        canvas.drawCircle(x, y, 12f * scale, paint)
    }

    private fun finger(canvas: Canvas, x: Float = 0f, y: Float = 0f, scale: Float = 1f, opacity: Float = 1f) {
        paint.color = 0xFFF0A6C8.toInt()
        paint.alpha = (89 * opacity).toInt()
        canvas.drawCircle(x, y, 9f * scale, paint)
        paint.color = 0xFFE0679E.toInt()
        paint.alpha = (255 * opacity).toInt()
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 2f
        canvas.drawCircle(x, y, 9f * scale, paint)
        paint.style = Paint.Style.FILL
    }
}
