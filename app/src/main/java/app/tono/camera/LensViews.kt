package app.tono.camera

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Shows the active lens style's corner darkening over the viewfinder. The blur itself is only
 * drawn into the saved photo; this keeps the framing and mood honest while composing.
 */
class LensVignetteView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var stops = 0.0

    /** Corner darkening in stops; 0 hides the overlay. */
    fun setStops(value: Double) {
        stops = value
        rebuild()
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) = rebuild()

    private fun rebuild() {
        if (width == 0 || height == 0 || stops <= 0.0) { paint.shader = null; return }
        val n = 9
        val colours = IntArray(n)
        val positions = FloatArray(n)
        for (i in 0 until n) {
            val rho = i / (n - 1.0)
            val rho2 = rho * rho
            // Same falloff as LensRenderer; alpha of black that gives that brightness on screen.
            val gain = 2.0.pow(-stops * (0.35 * rho2 + 0.65 * rho2 * rho2))
            val alpha = ((1 - gain.pow(1 / 2.2)) * 255).toInt().coerceIn(0, 255)
            colours[i] = alpha shl 24
            positions[i] = rho.toFloat()
        }
        paint.shader = RadialGradient(
            width / 2f, height / 2f, hypot(width / 2f, height / 2f),
            colours, positions, Shader.TileMode.CLAMP,
        )
    }

    override fun onDraw(canvas: Canvas) {
        if (paint.shader != null) canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
    }
}
