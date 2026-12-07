package app.tono.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * A horizontal aperture ring: drag it like a lens barrel, it clicks into each f-stop with a
 * haptic tick. The selected stop sits under the marker in the middle.
 */
class ApertureWheel @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Called when the ring settles on (or is dragged past) a new stop. */
    var onChange: ((Double) -> Unit)? = null

    /** Dimmed look when the ring draws no blur (no lens style and set to Off). */
    var dimmed = false
        set(value) { field = value; invalidate() }

    private var values: List<Double> = emptyList()
    private var position = 0f // fractional index under the marker
    private var lastIndex = 0
    private var downX = 0f
    private var downPos = 0f
    private var dragging = false
    private var anim: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private val spacing = 58f * density
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 14f * density
        color = 0xFFFFFFFF.toInt()
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x99FFFFFF.toInt()
        strokeWidth = 1.2f * density
    }
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent) }
    private val markerPath = Path()

    fun setStops(stops: List<Double>, selected: Double) {
        values = stops
        val i = stops.indexOf(selected).coerceAtLeast(0)
        anim?.cancel()
        position = i.toFloat()
        lastIndex = i
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.isEmpty()) return
        val cx = width / 2f
        val cy = height / 2f
        val alphaBase = if (dimmed) 0.45f else 1f
        // Minor ticks between stops, like a lens barrel.
        for (i in 0 until values.size - 1) {
            for (k in 1..2) {
                val x = cx + (i + k / 3f - position) * spacing
                if (x < 0 || x > width) continue
                tick.alpha = (fade(x, cx) * 150 * alphaBase).toInt()
                canvas.drawLine(x, cy - 4 * density, x, cy + 4 * density, tick)
            }
        }
        for ((i, v) in values.withIndex()) {
            val x = cx + (i - position) * spacing
            if (x < -spacing || x > width + spacing) continue
            val near = 1f - (abs(i - position)).coerceAtMost(1f)
            label.textSize = (13f + 3f * near) * density
            label.isFakeBoldText = near > 0.5f
            label.color = if (near > 0.5f && !dimmed) context.getColor(R.color.accent) else 0xFFFFFFFF.toInt()
            label.alpha = (fade(x, cx) * 255 * alphaBase).toInt().coerceIn(0, 255)
            canvas.drawText(if (v <= 0.0) "Off" else "f/" + LensStyle.formatAperture(v), x, cy + label.textSize / 2.6f, label)
        }
        // Marker: a small notch at the top centre.
        markerPath.reset()
        markerPath.moveTo(cx - 5 * density, 0f)
        markerPath.lineTo(cx + 5 * density, 0f)
        markerPath.lineTo(cx, 6 * density)
        markerPath.close()
        marker.alpha = (255 * alphaBase).toInt()
        canvas.drawPath(markerPath, marker)
    }

    private fun fade(x: Float, cx: Float): Float = (1f - abs(x - cx) / (width / 2f + 1f)).coerceIn(0.15f, 1f)

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (values.isEmpty()) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.cancel()
                downX = e.x; downPos = position; dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (abs(dx) > 6 * density) dragging = true
                if (dragging) {
                    position = (downPos - dx / spacing).coerceIn(-0.4f, values.size - 0.6f)
                    val i = position.roundToInt().coerceIn(0, values.size - 1)
                    if (i != lastIndex) {
                        lastIndex = i
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                        onChange?.invoke(values[i])
                    }
                    invalidate()
                }
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                val target = if (dragging) position.roundToInt()
                else (position + (e.x - width / 2f) / spacing).roundToInt()
                settle(target.coerceIn(0, values.size - 1))
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    private fun settle(i: Int) {
        if (i != lastIndex) {
            lastIndex = i
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(values[i])
        }
        anim = ValueAnimator.ofFloat(position, i.toFloat()).apply {
            duration = 160
            interpolator = DecelerateInterpolator()
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            start()
        }
    }
}
