package com.fundacionjd10.jd10cam

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator

/**
 * Spring-loaded zoom rocker, like the T/W rocker on a broadcast lens.
 *
 * Touch anywhere on it and slide up (tele) or down (wide): the further from the touch-down point,
 * the faster the zoom. Releasing springs the thumb back to the centre, which stops the zoom.
 * The rocker only reports [deflection]; the activity turns it into a zoom speed.
 */
class ZoomRocker @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** -1 (full wide) .. +1 (full tele); 0 at rest. */
    var deflection = 0f
        private set

    var onDeflection: ((Float) -> Unit)? = null

    /** Where the current zoom sits in its range, 0 (widest) .. 1 (tightest); drawn on the track. */
    var zoomPosition = 0f
        set(value) {
            field = value.coerceIn(0f, 1f)
            invalidate()
        }

    private val density = resources.displayMetrics.density
    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(140, 0, 0, 0) }
    private val outlinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(110, 255, 255, 255); style = Paint.Style.STROKE; strokeWidth = 1.5f * density
    }
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(120, 255, 255, 255); strokeWidth = 2 * density
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 193, 7); strokeWidth = 4 * density; strokeCap = Paint.Cap.ROUND
    }
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textSize = 18 * density; textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val rect = RectF()

    private var downY = 0f
    private var springBack: ValueAnimator? = null

    /** Finger travel (px) for full deflection. */
    private val travel get() = height * 0.32f

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = w / 2
        rect.set(0f, 0f, w, h)
        canvas.drawRoundRect(rect, r, r, trackPaint)
        rect.inset(outlinePaint.strokeWidth, outlinePaint.strokeWidth)
        canvas.drawRoundRect(rect, r, r, outlinePaint)

        val cx = w / 2
        val cy = h / 2
        canvas.drawText("T", cx, r + textPaint.textSize / 2.5f, textPaint)
        canvas.drawText("W", cx, h - r + textPaint.textSize / 2.5f, textPaint)
        canvas.drawLine(cx - r * 0.5f, cy, cx + r * 0.5f, cy, linePaint)

        // Current zoom within the range, as a short amber bar along the left edge.
        val top = r * 1.6f
        val bottom = h - r * 1.6f
        val my = bottom - (bottom - top) * zoomPosition
        canvas.drawLine(6 * density, my, 6 * density + r * 0.35f, my, markerPaint)

        val thumbY = cy - deflection * travel
        canvas.drawCircle(cx, thumbY, r * 0.62f, thumbPaint)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                springBack?.cancel()
                parent?.requestDisallowInterceptTouchEvent(true)
                downY = event.y
                performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                setDeflection(0f)
            }
            MotionEvent.ACTION_MOVE -> setDeflection(((downY - event.y) / travel).coerceIn(-1f, 1f))
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                springBack = ValueAnimator.ofFloat(deflection, 0f).apply {
                    duration = 140
                    interpolator = DecelerateInterpolator()
                    addUpdateListener { setDeflection(it.animatedValue as Float) }
                    start()
                }
            }
        }
        return true
    }

    private fun setDeflection(value: Float) {
        // Small dead zone around the centre so resting a thumb on it doesn't creep.
        val v = if (kotlin.math.abs(value) < 0.06f) 0f else value
        if (v == deflection) return
        deflection = v
        onDeflection?.invoke(v)
        invalidate()
    }
}
