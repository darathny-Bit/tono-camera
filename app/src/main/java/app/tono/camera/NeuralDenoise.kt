package app.tono.camera

import android.content.Context
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Tono's own small low-light denoiser (trained by us on generated scenes with realistic sensor
 * noise; no outside photos or models). A residual CNN that works on 2x2 pixel blocks, so it is
 * cheap enough for 12 MP on the phone's CPU. Runs in 512x512 tiles with overlap. Used only for very
 * dark Night shots; if anything fails, the normal filters do the job.
 */
object NeuralDenoise {
    private const val TAG = "TonoNeural"
    private const val MODEL = "tono_denoise.tflite"
    private const val T = 512
    private const val OVERLAP = 16

    @Volatile var status = "not used yet"; private set
    private var appContext: Context? = null
    private var interpreter: Interpreter? = null
    private var failed = false

    fun init(context: Context) { appContext = context.applicationContext }

    @Synchronized
    private fun open(): Interpreter? {
        interpreter?.let { return it }
        if (failed) return null
        val ctx = appContext ?: return null
        return try {
            val model = ctx.assets.openFd(MODEL).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            val cores = Runtime.getRuntime().availableProcessors()
            Interpreter(model, Interpreter.Options().setNumThreads(if (cores >= 8) 4 else 2)).also { interpreter = it }
        } catch (t: Throwable) {
            failed = true
            status = "unavailable (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Denoiser unavailable", t)
            null
        }
    }

    /**
     * Denoises Y/Cb/Cr (0..255 units, Cb = B - Y, Cr = R - Y) in place; sigma is the residual luma noise. Returns false if it didn't run.
     */
    @Synchronized
    fun denoiseYcc(yP: FloatArray, cb: FloatArray, cr: FloatArray, w: Int, h: Int, sigma: Float): Boolean {
        val itp = open() ?: return false
        return try {
            val t0 = SystemClock.elapsedRealtime()
            val inBuf = ByteBuffer.allocateDirect(T * T * 4 * 4).order(ByteOrder.nativeOrder())
            val outBuf = ByteBuffer.allocateDirect(T * T * 3 * 4).order(ByteOrder.nativeOrder())
            val inF = inBuf.asFloatBuffer(); val outF = outBuf.asFloatBuffer()
            val step = T - 2 * OVERLAP
            // The model is told the noise level (0..255 units / 10) and holds back on clean shots.
            val sigmaIn = sigma / 10f
            val res = FloatArray(T * T * 3)
            var tiles = 0
            var ty = 0
            while (ty < h) {
                var tx = 0
                while (tx < w) {
                    // Tile origin: OVERLAP before the region it writes, clamped into the picture.
                    val x0 = (tx - OVERLAP).coerceIn(0, maxOf(0, w - T)); val y0 = (ty - OVERLAP).coerceIn(0, maxOf(0, h - T))
                    inF.clear()
                    for (y in 0 until T) {
                        val sy = (y0 + y).coerceAtMost(h - 1)
                        for (x in 0 until T) {
                            val i = sy * w + (x0 + x).coerceAtMost(w - 1)
                            val yy = yP[i]; val r = yy + cr[i]; val b = yy + cb[i]
                            val g = (yy - 0.299f * r - 0.114f * b) / 0.587f
                            inF.put(r / 255f); inF.put(g / 255f); inF.put(b / 255f); inF.put(sigmaIn)
                        }
                    }
                    inBuf.rewind(); outBuf.rewind()
                    itp.run(inBuf, outBuf)
                    outF.rewind(); outF.get(res)
                    // Write back only this tile's own region [tx, tx+step) x [ty, ty+step).
                    for (y in ty until minOf(h, ty + step)) {
                        val ly = y - y0; if (ly < 0 || ly >= T) continue
                        for (x in tx until minOf(w, tx + step)) {
                            val lx = x - x0; if (lx < 0 || lx >= T) continue
                            val o = (ly * T + lx) * 3
                            val r = res[o] * 255f; val g = res[o + 1] * 255f; val b = res[o + 2] * 255f
                            val yy = 0.299f * r + 0.587f * g + 0.114f * b
                            val i = y * w + x
                            yP[i] = yy; cb[i] = b - yy; cr[i] = r - yy
                        }
                    }
                    tiles++
                    tx += step
                }
                ty += step
            }
            status = "ran: $tiles tiles in ${SystemClock.elapsedRealtime() - t0} ms"
            Log.i(TAG, status)
            true
        } catch (t: Throwable) {
            status = "failed (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Denoiser failed", t)
            false
        }
    }
}
