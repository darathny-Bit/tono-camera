package app.tono.camera

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.pow

/**
 * The S-curve every plain (no lens style) RAW-stacked photo gets, at Darath's request: RAW
 * develops flat, so deeper shadows and brighter highlights around a fixed mid-grey give it
 * the snap of a camera JPEG. Black and white stay where they are, so nothing new clips.
 * Applied to brightness only; colour follows a little so it doesn't look washed out.
 */
object ToneCurve {
    /** S-curve on 0..1 brightness: a blend of the input with a normalised sigmoid round [pivot]. */
    fun s(x: Float, strength: Float, steep: Float = 6f, pivot: Float = 0.45f): Float {
        if (strength <= 0f) return x
        val v = x.coerceIn(0f, 1f)
        fun sig(t: Float) = 1f / (1f + exp(-steep * (t - pivot)))
        val lo = sig(0f); val hi = sig(1f)
        val c = (sig(v) - lo) / (hi - lo)
        return v + strength * (c - v)
    }

    /** In place on Y (0..255) and the colour differences. */
    fun applyYcc(y: FloatArray, cb: FloatArray, cr: FloatArray, strength: Float) {
        if (strength <= 0f) return
        for (i in y.indices) {
            val l = y[i] / 255f
            if (l <= 0.001f) continue
            val l2 = s(l, strength)
            y[i] = l2 * 255f
            val f = (l2 / l).pow(0.5f).coerceIn(0.6f, 1.6f)
            cb[i] *= f; cr[i] *= f
        }
    }

    /** The same on an ARGB bitmap (used for 25/50 MP, which skips the YCbCr finish). */
    fun applyBitmap(bmp: Bitmap, strength: Float) {
        if (strength <= 0f) return
        val w = bmp.width; val row = IntArray(w)
        val lut = FloatArray(256) { s(it / 255f, strength) * 255f }
        for (yy in 0 until bmp.height) {
            bmp.getPixels(row, 0, w, 0, yy, w, 1)
            for (x in 0 until w) {
                val c = row[x]
                val r = ((c shr 16) and 255).toFloat(); val g = ((c shr 8) and 255).toFloat(); val b = (c and 255).toFloat()
                val l = 0.299f * r + 0.587f * g + 0.114f * b
                if (l < 0.5f) continue
                val l2 = lut[l.toInt().coerceIn(0, 255)] + (lut[(l.toInt() + 1).coerceAtMost(255)] - lut[l.toInt().coerceIn(0, 255)]) * (l - l.toInt())
                val f = (l2 / l).pow(0.5f).coerceIn(0.6f, 1.6f)
                val k = l2 / l
                // Brightness scales by k, colour differences by f.
                fun ch(v: Float) = (l2 + (v - l) * f).let { it.coerceIn(0f, 255f) }
                val nr = ch(r); val ng = ch(g); val nb = ch(b)
                row[x] = (c and (0xFF shl 24)) or (nr.toInt() shl 16) or (ng.toInt() shl 8) or nb.toInt()
                if (k.isNaN()) row[x] = c
            }
            bmp.setPixels(row, 0, w, 0, yy, w, 1)
        }
    }
}
