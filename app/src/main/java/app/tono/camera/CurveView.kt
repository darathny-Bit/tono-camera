package app.tono.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

/**
 * A Photoshop-style Curves box: the grey diagonal is "no change", the gold line is the curve.
 * Drag a dot to move it, double-tap the line to add a dot, double-tap a middle dot (or drag it
 * off the box) to remove it. [onChange] fires while dragging (done = false) and on release (done = true).
 */
class CurveView(context: Context) : View(context) {
    var curve: ToneCurve.Curve = ToneCurve.Curve.DEFAULT
        set(value) { field = value; xs = value.xs.toMutableList(); ys = value.ys.toMutableList(); invalidate() }

    var onChange: ((ToneCurve.Curve, Boolean) -> Unit)? = null

    private var xs = curve.xs.toMutableList()
    private var ys = curve.ys.toMutableList()
    private var active = -1
    private var leaving = false

    private val density = resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x40FFFFFF; strokeWidth = density }
    private val diag = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF; strokeWidth = density }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = context.getColor(R.color.accent); strokeWidth = 2.5f * density; style = Paint.Style.STROKE
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = context.getColor(R.color.accent) }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFFFFFFF.toInt(); style = Paint.Style.STROKE; strokeWidth = 1.5f * density
    }
    private val path = Path()

    private fun current() = ToneCurve.Curve(xs.toFloatArray(), ys.toFloatArray())
    private fun px(x: Float) = x * width
    private fun py(y: Float) = (1f - y) * height

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat(); val h = height.toFloat()
        canvas.drawColor(0x33000000)
        for (i in 1..3) {
            canvas.drawLine(w * i / 4, 0f, w * i / 4, h, grid)
            canvas.drawLine(0f, h * i / 4, w, h * i / 4, grid)
        }
        canvas.drawLine(0f, h, w, 0f, diag)
        val lut = current().lut()
        path.reset()
        for (i in 0..128) {
            val x = i / 128f
            val y = lut[i * 2]
            if (i == 0) path.moveTo(px(x), py(y)) else path.lineTo(px(x), py(y))
        }
        canvas.drawPath(path, line)
        for (i in xs.indices) {
            val r = if (i == active) 8f else 6f
            canvas.drawCircle(px(xs[i]), py(ys[i]), r * density, dot)
            if (i == active) canvas.drawCircle(px(xs[i]), py(ys[i]), 13f * density, ring)
        }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean = try {
        handleTouch(e)
    } catch (t: Throwable) {
        // A bad edit must never close the camera: drop it and keep the last good curve.
        android.util.Log.e("TonoCurve", "touch failed", t)
        xs = curve.xs.toMutableList(); ys = curve.ys.toMutableList(); active = -1
        invalidate()
        true
    }

    // Touch state: the dot being dragged, where the finger and the dot started, the last tap.
    private var downX = 0f; private var downY = 0f
    private var dotX0 = 0f; private var dotY0 = 0f
    private var moved = false
    private var lastTapAt = 0L; private var lastTapX = 0f; private var lastTapY = 0f

    private fun nearestDot(ex: Float, ey: Float): Int {
        var best = -1; var bd = REACH_DP * density
        for (i in xs.indices) {
            val d = hypot(px(xs[i]) - ex, py(ys[i]) - ey)
            if (d < bd) { bd = d; best = i }
        }
        return best
    }

    /**
     * Touch, made for a finger (Darath found the first version "so hard to control"):
     * - a dot is grabbed anywhere within a large reach and moves with the finger's movement
     *   (relative), so it doesn't jump to where the finger landed;
     * - a single tap never adds anything; a double-tap on the line adds a dot there, and a
     *   double-tap on a middle dot removes it (dragging it off the box does too).
     */
    private fun handleTouch(e: MotionEvent): Boolean {
        val w = width.toFloat().coerceAtLeast(1f); val h = height.toFloat().coerceAtLeast(1f)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                downX = e.x; downY = e.y; moved = false; leaving = false
                active = nearestDot(e.x, e.y)
                if (active >= 0) { dotX0 = xs[active]; dotY0 = ys[active] }
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val i = active
                if (i < 0 || i >= xs.size) return true
                if (!moved && hypot(e.x - downX, e.y - downY) < SLOP_DP * density) return true
                moved = true
                val last = xs.size - 1
                val lo = if (i == 0) 0f else xs[i - 1] + 0.02f
                val hi = if (i == last) 1f else xs[i + 1] - 0.02f
                val fx = e.x / w; val fy = 1f - e.y / h
                // A middle dot dragged well outside the box is on its way out.
                leaving = i != 0 && i != last && (fy < -0.1f || fy > 1.1f || fx < -0.1f || fx > 1.1f)
                xs[i] = (dotX0 + (e.x - downX) / w).coerceIn(lo, maxOf(lo, hi))
                ys[i] = (dotY0 - (e.y - downY) / h).coerceIn(0f, 1f)
                onChange?.invoke(current(), false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP -> {
                val now = e.eventTime
                val doubleTap = !moved && now - lastTapAt < DOUBLE_TAP_MS &&
                    hypot(e.x - lastTapX, e.y - lastTapY) < REACH_DP * density
                var changed = moved
                val i = active
                if (i >= 0 && leaving) {
                    xs.removeAt(i); ys.removeAt(i); changed = true
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } else if (doubleTap && i > 0 && i < xs.size - 1) {
                    xs.removeAt(i); ys.removeAt(i); changed = true
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                } else if (doubleTap && i < 0) {
                    val fx = e.x / w
                    if (fx > 0.02f && fx < 0.98f && xs.none { abs(it - fx) < 0.04f } && xs.size < MAX_DOTS) {
                        // Read the line's height before changing the lists (x and y must stay paired).
                        val onLine = current().at(fx)
                        val k = xs.indexOfFirst { it > fx }.let { if (it < 0) xs.size else it }
                        xs.add(k, fx); ys.add(k, onLine); changed = true
                        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    }
                }
                lastTapAt = if (doubleTap || moved) 0L else now
                lastTapX = e.x; lastTapY = e.y
                active = -1; leaving = false; moved = false
                val done = current()
                curve = done
                if (changed) onChange?.invoke(done, true)
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                active = -1; leaving = false; moved = false
                curve = current()
                return true
            }
        }
        return super.onTouchEvent(e)
    }

    companion object {
        /** A dot can be grabbed this far from its centre. */
        const val REACH_DP = 40f
        /** Finger movement before a dot starts to move (so a tap doesn't nudge it). */
        const val SLOP_DP = 6f
        const val DOUBLE_TAP_MS = 350L
        const val MAX_DOTS = 12
    }
}
