package jp.hiromu.myuchan.mascot

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.view.View

internal class SettingsIcon(context: Context, kind: Kind, color: Int) : View(context) {
    enum class Kind { MASCOT, SHOW, HIDE, CORNER, STOP, PLAY, CHECK, MISSING, UP, DOWN, RIGHT }

    private var icon = drawable(kind, color)

    fun setIcon(kind: Kind, color: Int) {
        icon = drawable(kind, color)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val inset = if (width > resources.displayMetrics.density * 32) (width * 0.16f).toInt() else 0
        icon.setBounds(inset, inset, width - inset, height - inset)
        icon.draw(canvas)
    }

    companion object {
        fun drawable(kind: Kind, color: Int): Drawable = object : Drawable() {
            private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                this.color = color
                style = Paint.Style.STROKE
                strokeWidth = 1.8f
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
            }
            private val path = Path()

            override fun draw(canvas: Canvas) {
                canvas.save()
                canvas.translate(bounds.left.toFloat(), bounds.top.toFloat())
                canvas.scale(bounds.width() / 24f, bounds.height() / 24f)
                fun lines(vararg points: Float) {
                    path.reset()
                    path.moveTo(points[0], points[1])
                    for (i in 2 until points.size step 2) path.lineTo(points[i], points[i + 1])
                    canvas.drawPath(path, paint)
                }
                when (kind) {
                    Kind.MASCOT -> {
                        lines(5f, 9f, 4f, 3f, 9f, 6f, 15f, 6f, 20f, 3f, 19f, 9f)
                        canvas.drawArc(5f, 2f, 19f, 16f, 0f, 180f, false, paint)
                        canvas.drawPoint(9.5f, 11.5f, paint)
                        canvas.drawPoint(14.5f, 11.5f, paint)
                    }
                    Kind.SHOW, Kind.HIDE -> {
                        path.reset()
                        path.moveTo(3f, 12f)
                        path.quadTo(12f, 0f, 21f, 12f)
                        path.quadTo(12f, 24f, 3f, 12f)
                        canvas.drawPath(path, paint)
                        if (kind == Kind.HIDE) lines(4f, 4f, 20f, 20f)
                        else canvas.drawCircle(12f, 12f, 2.5f, paint)
                    }
                    Kind.CORNER -> {
                        lines(6f, 6f, 20f, 20f, 14f, 20f)
                        lines(20f, 20f, 20f, 14f)
                        canvas.drawCircle(5f, 5f, 1.5f, paint)
                    }
                    Kind.STOP -> canvas.drawRoundRect(6f, 6f, 18f, 18f, 2.5f, 2.5f, paint)
                    Kind.PLAY -> lines(8f, 5f, 19f, 12f, 8f, 19f, 8f, 5f)
                    Kind.CHECK -> lines(5f, 12f, 9.5f, 16.5f, 19f, 7f)
                    Kind.MISSING -> {
                        canvas.drawCircle(12f, 12f, 8f, paint)
                        lines(12f, 8f, 12f, 12.5f)
                        canvas.drawPoint(12f, 16f, paint)
                    }
                    Kind.UP -> lines(6f, 15f, 12f, 9f, 18f, 15f)
                    Kind.DOWN -> lines(6f, 9f, 12f, 15f, 18f, 9f)
                    Kind.RIGHT -> lines(9f, 6f, 15f, 12f, 9f, 18f)
                }
                canvas.restore()
            }

            override fun setAlpha(alpha: Int) { paint.alpha = alpha }
            override fun setColorFilter(filter: ColorFilter?) { paint.colorFilter = filter }

            @Deprecated("Deprecated in Android")
            override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
        }
    }
}
