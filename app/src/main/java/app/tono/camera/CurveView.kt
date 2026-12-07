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
 * Drag a point to move it, tap the box to add a point on the line, and drag a middle point out of
 * the box to remove it. [onChange] fires while dragging (done = false) and on release (done = true).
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

    private fun handleTouch(e: MotionEvent): Boolean {
        val x = (e.x / width); val y = 1f - (e.y / height)
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                // Nearest point within reach, else a new point on the curve at this x.
                var best = -1; var bd = 28f * density
                for (i in xs.indices) {
                    val d = hypot(px(xs[i]) - e.x, py(ys[i]) - e.y)
                    if (d < bd) { bd = d; best = i }
                }
                if (best < 0 && x > 0.02f && x < 0.98f && xs.none { abs(it - x) < 0.04f }) {
                    // The new point sits on the line as it is now: read it before changing the lists
                    // (reading it after adding x crashed: one more x than y).
                    val onLine = current().at(x)
                    val k = xs.indexOfFirst { it > x }.let { if (it < 0) xs.size else it }
                    xs.add(k, x.coerceIn(0f, 1f)); ys.add(k, onLine)
                    best = k
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                }
                active = best
                leaving = false
                invalidate()
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                val i = active
                if (i < 0) return true
                val last = xs.size - 1
                val lo = if (i == 0) 0f else xs[i - 1] + 0.02f
                val hi = if (i == last) 1f else xs[i + 1] - 0.02f
                // A middle point dragged well outside the box is on its way out.
                leaving = i != 0 && i != last && (y < -0.08f || y > 1.08f || x < -0.08f || x > 1.08f)
                xs[i] = x.coerceIn(lo, maxOf(lo, hi))
                ys[i] = y.coerceIn(0f, 1f)
                onChange?.invoke(current(), false)
                invalidate()
                return true
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (active >= 0 && leaving) { xs.removeAt(active); ys.removeAt(active); performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK) }
                active = -1; leaving = false
                val done = current()
                curve = done
                onChange?.invoke(done, true)
                return true
            }
        }
        return super.onTouchEvent(e)
    }
}
