package app.tono.camera

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.DecelerateInterpolator
import kotlin.math.abs

private fun View.dp(v: Float) = v * resources.displayMetrics.density

/**
 * Rule-of-thirds grid over the viewfinder: hairlines, and they stop short of the controls that sit
 * on the viewfinder ([avoid]) rather than cutting through them (Darath, 2026-12-12).
 */
class GridOverlay @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66FFFFFF
        strokeWidth = dp(0.8f)
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x26000000
        strokeWidth = dp(2f)
    }

    /** Views the lines must not cross (zoom pill, pickers, badges). */
    var avoid: List<View> = emptyList()

    private val here = IntArray(2)
    private val there = IntArray(2)
    private val rect = android.graphics.RectF()

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.save()
        getLocationInWindow(here)
        val pad = dp(6f)
        for (v in avoid) {
            if (!v.isShown || v.width == 0 || v.alpha < 0.05f) continue
            v.getLocationInWindow(there)
            rect.set(
                there[0] - here[0] - pad, there[1] - here[1] - pad,
                there[0] - here[0] + v.width * v.scaleX + pad, there[1] - here[1] + v.height * v.scaleY + pad,
            )
            canvas.clipOutRect(rect)
        }
        for (i in 1..2) {
            canvas.drawLine(w * i / 3, 0f, w * i / 3, h, shadow)
            canvas.drawLine(0f, h * i / 3, w, h * i / 3, shadow)
            canvas.drawLine(w * i / 3, 0f, w * i / 3, h, paint)
            canvas.drawLine(0f, h * i / 3, w, h * i / 3, paint)
        }
        canvas.restore()
    }
}

/** Focus ring that shrinks into place where you tap. */
class FocusRing @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = dp(2f)
    }
    private var cx = 0f
    private var cy = 0f
    private var radius = 0f
    private var alphaNow = 0f
    private var anim: ValueAnimator? = null

    fun show(x: Float, y: Float, locked: Boolean = false) {
        cx = x; cy = y
        paint.color = if (locked) context.getColor(R.color.accent) else Color.WHITE
        anim?.cancel()
        anim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1600
            interpolator = DecelerateInterpolator()
            addUpdateListener {
                val t = it.animatedValue as Float
                radius = dp(44f) - dp(10f) * minOf(1f, t * 4f)
                alphaNow = if (locked) 1f else if (t < 0.7f) 1f else (1f - t) / 0.3f
                invalidate()
            }
            start()
        }
    }

    fun hide() {
        anim?.cancel()
        alphaNow = 0f
        invalidate()
    }

    /** Spot metering: a faint fine circle where the spot is (null hides it). */
    private var spot: Pair<Float, Float>? = null
    private val spotPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        alpha = 110
        strokeWidth = dp(1f)
    }

    fun spotAt(p: Pair<Float, Float>?) {
        spot = p
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        spot?.let { (x, y) -> canvas.drawCircle(x, y, dp(14f), spotPaint) }
        if (alphaNow <= 0f) return
        paint.alpha = (alphaNow * 255).toInt()
        canvas.drawCircle(cx, cy, radius, paint)
        canvas.drawCircle(cx, cy, dp(2.5f), paint)
    }
}

/** Big round shutter: white for photos, red for video, a rounded square while recording. */
class ShutterButton @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    enum class Style { PHOTO, VIDEO, RECORDING }

    var style: Style = Style.PHOTO
        set(value) { field = value; invalidate() }

    /** Night capture progress, 0..1, drawn as a gold arc round the ring; negative hides it. */
    var progress: Float = -1f
        set(value) { field = value; invalidate() }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeWidth = dp(4f)
    }
    private val arcRect = RectF()

    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.WHITE
        strokeWidth = dp(4f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private var pressScale = 1f
    private val rect = RectF()

    init {
        isClickable = true
        isFocusable = true
    }

    override fun setPressed(pressed: Boolean) {
        super.setPressed(pressed)
        pressScale = if (pressed) 0.88f else 1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val cy = height / 2f
        val outer = minOf(cx, cy) - ring.strokeWidth
        canvas.drawCircle(cx, cy, outer, ring)
        if (progress >= 0f) {
            arc.color = context.getColor(R.color.accent)
            arcRect.set(cx - outer, cy - outer, cx + outer, cy + outer)
            canvas.drawArc(arcRect, -90f, 360f * progress.coerceIn(0f, 1f), false, arc)
        }
        val inner = (outer - dp(7f)) * pressScale
        when (style) {
            Style.PHOTO -> {
                fill.color = Color.WHITE
                canvas.drawCircle(cx, cy, inner, fill)
            }
            Style.VIDEO -> {
                fill.color = context.getColor(R.color.rec)
                canvas.drawCircle(cx, cy, inner, fill)
            }
            Style.RECORDING -> {
                fill.color = context.getColor(R.color.rec)
                val s = inner * 0.55f
                rect.set(cx - s, cy - s, cx + s, cy + s)
                canvas.drawRoundRect(rect, dp(6f), dp(6f), fill)
            }
        }
    }
}

/**
 * Horizon leveller: a line through the middle of the viewfinder that tilts with the phone and
 * turns into one solid accent line when the phone is level.
 */
class LevelIndicator @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = dp(1.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private var tiltDeg = 0f
    private var baseDeg = 0f
    private var shown = false

    /**
     * [deg] is how far the horizon is off level (canvas degrees, clockwise); [base] is 0 when the
     * phone is held upright and +-90 when it's held sideways. Null hides the leveller.
     */
    fun setTilt(deg: Float?, base: Float = 0f) {
        val wasLevel = shown && abs(tiltDeg) < LEVEL_DEG
        shown = deg != null
        baseDeg = base
        if (deg != null) tiltDeg = deg
        val isLevel = shown && abs(tiltDeg) < LEVEL_DEG
        if (isLevel && !wasLevel) performHapticFeedback(android.view.HapticFeedbackConstants.CLOCK_TICK)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        if (!shown) return
        val cx = width / 2f
        val cy = height / 2f
        val half = minOf(width, height) * 0.16f
        val level = abs(tiltDeg) < LEVEL_DEG
        canvas.save()
        canvas.rotate(baseDeg, cx, cy)
        if (level) {
            line.color = context.getColor(R.color.accent)
            canvas.drawLine(cx - half * 1.3f, cy, cx + half * 1.3f, cy, line)
            canvas.restore()
            return
        }
        // Fixed side marks show where level is; the middle bar tilts with the phone.
        line.color = 0xCCFFFFFF.toInt()
        canvas.drawLine(cx - half * 1.3f, cy, cx - half * 1.05f, cy, line)
        canvas.drawLine(cx + half * 1.05f, cy, cx + half * 1.3f, cy, line)
        canvas.save()
        canvas.rotate(tiltDeg, cx, cy)
        canvas.drawLine(cx - half * 0.9f, cy, cx + half * 0.9f, cy, line)
        canvas.restore()
        canvas.restore()
    }

    private companion object { const val LEVEL_DEG = 1.0f }
}

/**
 * Night capture guide: a ring in the middle of the viewfinder with the seconds left, a level line
 * through it that turns gold when straight, and a dot that drifts with hand shake (keep it centred).
 */
class NightGuide @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(2f) }
    private val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = dp(3f); strokeCap = Paint.Cap.ROUND }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1.6f); strokeCap = Paint.Cap.ROUND }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; color = Color.WHITE; textSize = dp(40f)
        setShadowLayer(dp(6f), 0f, 0f, 0x99000000.toInt())
    }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; color = Color.WHITE; textSize = dp(15f)
        setShadowLayer(dp(6f), 0f, 0f, 0x99000000.toInt())
    }
    private val box = RectF()

    var secondsLeft: Int? = null; set(v) { field = v; invalidate() }
    var progress = 0f; set(v) { field = v; invalidate() }
    var label = ""; set(v) { field = v; invalidate() }
    /** Level: tilt off horizontal in degrees (null = no horizon), and the 0/90 base. */
    private var tilt: Float? = null
    private var base = 0f
    /** Shake dot offset, -1..1 of the ring radius. */
    private var sx = 0f
    private var sy = 0f

    fun setTilt(deg: Float?, b: Float) { tilt = deg; base = b; if (visibility == VISIBLE) invalidate() }
    fun setShake(x: Float, y: Float) { sx = x.coerceIn(-1f, 1f); sy = y.coerceIn(-1f, 1f); if (visibility == VISIBLE) invalidate() }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f; val cy = height / 2f
        val r = dp(56f)
        ring.color = 0x99FFFFFF.toInt()
        canvas.drawCircle(cx, cy, r, ring)
        if (progress > 0f) {
            arc.color = context.getColor(R.color.accent)
            box.set(cx - r, cy - r, cx + r, cy + r)
            canvas.drawArc(box, -90f, 360f * progress.coerceIn(0f, 1f), false, arc)
        }
        // Level line through the ring.
        tilt?.let { t ->
            val level = abs(t) < 1f
            line.color = if (level) context.getColor(R.color.accent) else 0xCCFFFFFF.toInt()
            canvas.save()
            canvas.rotate(base + if (level) 0f else t, cx, cy)
            canvas.drawLine(cx - r * 1.9f, cy, cx - r * 1.15f, cy, line)
            canvas.drawLine(cx + r * 1.15f, cy, cx + r * 1.9f, cy, line)
            canvas.restore()
        }
        // Steadiness dot: centred = steady.
        val steady = sx * sx + sy * sy < 0.04f
        dot.color = if (steady) context.getColor(R.color.accent) else Color.WHITE
        canvas.drawCircle(cx + sx * r * 0.8f, cy + sy * r * 0.8f, dp(5f), dot)
        secondsLeft?.let { canvas.drawText(it.toString(), cx, cy - r * 0.25f, big) }
        if (label.isNotEmpty()) canvas.drawText(label, cx, cy + r + dp(26f), small)
    }
}
