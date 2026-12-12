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
 * The control dial under the viewfinder, dragged like a lens barrel: it clicks into each stop with a
 * haptic tick and the chosen stop sits, in gold, under the notch in the middle. It shows either the
 * aperture (f-stops) or the brightness (exposure in thirds of a stop); [labelFor] says which stops
 * get a printed label, the rest get a tick.
 *
 * Labels never touch each other or the edges: they fade out towards the ends and a label that would
 * be cut by an edge is not drawn (Darath, 2026-12-12: "f/" was cut off and the ring looked cramped).
 */
class ApertureWheel @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** Called when the dial settles on (or is dragged past) a new stop. */
    var onChange: ((Double) -> Unit)? = null

    /** Called when a finger touches the dial (to keep a temporary dial on screen). */
    var onTouched: (() -> Unit)? = null

    /** Dimmed look when the ring draws no blur (no lens style and set to Off). */
    var dimmed = false
        set(value) { field = value; invalidate() }

    /** Label for a stop, or null for a tick only. The chosen stop always uses [selectedLabel]. */
    var labelFor: (Double) -> String? = { apertureLabel(it) }
    var selectedLabel: (Double) -> String = { apertureLabel(it) }

    private var values: List<Double> = emptyList()
    private var position = 0f // fractional index under the marker
    private var lastIndex = 0
    private var downX = 0f
    private var downPos = 0f
    private var dragging = false
    private var anim: ValueAnimator? = null

    private val density = resources.displayMetrics.density
    private var spacing = 64f * density
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        textSize = 13f * density
        color = 0xFFFFFFFF.toInt()
        letterSpacing = 0.02f
        // Readable over the tall video frame, which runs under the dial.
        setShadowLayer(4f * resources.displayMetrics.density, 0f, 0.5f * resources.displayMetrics.density, 0x99000000.toInt())
    }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt()
        strokeWidth = 1f * density
        strokeCap = Paint.Cap.ROUND
    }
    private val accent = context.getColor(R.color.accent)
    private val marker = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = accent }
    private val markerPath = Path()

    /** The value under the notch. */
    val selected: Double? get() = values.getOrNull(lastIndex)

    fun setStops(stops: List<Double>, selected: Double, spacingDp: Float = 64f) {
        spacing = spacingDp * density
        values = stops
        var i = stops.indexOf(selected)
        if (i < 0) i = stops.indices.minByOrNull { abs(stops[it] - selected) } ?: 0
        anim?.cancel()
        position = i.toFloat()
        lastIndex = i
        contentDescription = context.getString(R.string.aperture) + " " + (stops.getOrNull(i)?.let(selectedLabel) ?: "")
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (values.isEmpty()) return
        val cx = width / 2f
        val cy = height / 2f + 3 * density
        val alphaBase = if (dimmed) 0.5f else 1f
        val chosenFrac = position
        // Selected label: bigger, gold, bold; measured so neighbours keep clear of it.
        label.textSize = 15f * density
        label.isFakeBoldText = true
        val chosenIdx = chosenFrac.roundToInt().coerceIn(0, values.size - 1)
        val chosenHalf = label.measureText(selectedLabel(values[chosenIdx])) / 2f + 10 * density

        for ((i, v) in values.withIndex()) {
            val x = cx + (i - position) * spacing
            if (x < -spacing || x > width + spacing) continue
            val near = 1f - abs(i - position).coerceAtMost(1f)
            val f = fade(x, cx)
            val text = if (near > 0.5f) selectedLabel(v) else labelFor(v)
            if (text == null) {
                // A tick for an unlabelled stop, kept clear of the chosen label.
                if (abs(x - cx) < chosenHalf && i != chosenIdx) continue
                tick.alpha = (f * 140 * alphaBase).toInt()
                canvas.drawLine(x, cy - 5 * density, x, cy + 3 * density, tick)
                continue
            }
            label.textSize = (13f + 2f * near) * density
            label.isFakeBoldText = near > 0.5f
            val half = label.measureText(text) / 2f
            // Never draw a label cut by an edge, or one crowding the chosen stop.
            if (x - half < 2 * density || x + half > width - 2 * density) continue
            if (near <= 0.5f && abs(x - cx) < chosenHalf + half) continue
            label.color = if (near > 0.5f && !dimmed) accent else 0xFFFFFFFF.toInt()
            label.alpha = ((if (near > 0.5f) 1f else 0.78f * f) * 255 * alphaBase).toInt().coerceIn(0, 255)
            canvas.drawText(text, x, cy + label.textSize / 2.8f, label)
        }
        // Small midpoint ticks between labelled stops, like a lens barrel.
        for (i in 0 until values.size - 1) {
            if (labelFor(values[i]) == null || labelFor(values[i + 1]) == null) continue
            val x = cx + (i + 0.5f - position) * spacing
            if (x < 0 || x > width || abs(x - cx) < chosenHalf) continue
            tick.alpha = (fade(x, cx) * 110 * alphaBase).toInt()
            canvas.drawLine(x, cy - 3 * density, x, cy + 3 * density, tick)
        }
        // Marker: a small notch at the top centre.
        markerPath.reset()
        markerPath.moveTo(cx - 4.5f * density, 0f)
        markerPath.lineTo(cx + 4.5f * density, 0f)
        markerPath.lineTo(cx, 5.5f * density)
        markerPath.close()
        marker.alpha = (255 * alphaBase).toInt()
        canvas.drawPath(markerPath, marker)
    }

    /** 1 in the middle, easing to 0 at the edges. */
    private fun fade(x: Float, cx: Float): Float {
        val t = (abs(x - cx) / (width / 2f + 1f)).coerceIn(0f, 1f)
        return (1f - t * t).coerceIn(0f, 1f)
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (values.isEmpty() || !isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                anim?.cancel()
                downX = e.x; downPos = position; dragging = false
                parent?.requestDisallowInterceptTouchEvent(true)
                onTouched?.invoke()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (abs(dx) > 6 * density) dragging = true
                if (dragging) {
                    onTouched?.invoke()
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

    /** Move to stop [i] (a tap on a label, or a test), with the same tick and callback as a drag. */
    fun settle(i: Int) {
        if (values.isEmpty()) return
        val j = i.coerceIn(0, values.size - 1)
        if (j != lastIndex) {
            lastIndex = j
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
            onChange?.invoke(values[j])
            contentDescription = context.getString(R.string.aperture) + " " + selectedLabel(values[j])
        }
        anim = ValueAnimator.ofFloat(position, j.toFloat()).apply {
            duration = 180
            interpolator = DecelerateInterpolator()
            addUpdateListener { position = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    /** Index of [v] among the stops (nearest), for tests. */
    fun indexOf(v: Double): Int = values.indices.minByOrNull { abs(values[it] - v) } ?: -1

    companion object {
        fun apertureLabel(v: Double): String = if (v <= 0.0) "Off" else "f/" + LensStyle.formatAperture(v)

        /** "0", "+⅓", "−1", "+1⅔" … */
        fun evLabel(ev: Double): String {
            val thirds = (ev * 3).roundToInt()
            if (thirds == 0) return "0"
            val sign = if (thirds > 0) "+" else "−"
            val whole = abs(thirds) / 3
            val frac = when (abs(thirds) % 3) { 1 -> "⅓"; 2 -> "⅔"; else -> "" }
            return sign + (if (whole > 0) whole.toString() else "") + frac
        }
    }
}
