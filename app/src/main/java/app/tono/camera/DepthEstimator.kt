package app.tono.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

/**
 * Estimates how far away everything in a photo is, from the photo alone, with the Depth
 * Anything V2 (small) model run on the phone. Pixels don't hand third-party apps a depth map,
 * so this stands in for the depth data an iPhone gives its camera apps.
 *
 * The model file lives in app/src/main/assets, with half-precision weights to keep the app small
 * (see scripts/depth_model_to_fp16.py).
 */
object DepthEstimator {
    private const val TAG = "TonoDepth"
    private const val MODEL = "depth_anything_v2.tflite"
    private const val SIZE = 518

    /** Shown in the settings dialog so a failure on the phone is visible. */
    @Volatile var status: String = "not used yet"
        private set

    private var interpreter: Interpreter? = null
    private var failed = false
    private val input: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    }
    private val output: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
    }

    /** Loads the model ahead of the first photo, off the main thread. */
    fun warmUp(context: Context) {
        Thread({ open(context.applicationContext) }, "tono-depth-warmup").start()
    }

    @Synchronized
    private fun open(context: Context): Interpreter? {
        interpreter?.let { return it }
        if (failed) return null
        return try {
            val started = SystemClock.elapsedRealtime()
            val model = context.assets.openFd(MODEL).use { fd ->
                FileInputStream(fd.fileDescriptor).channel.use { ch ->
                    ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
                }
            }
            val cores = Runtime.getRuntime().availableProcessors()
            val options = Interpreter.Options().setNumThreads(if (cores >= 8) 4 else 2)
            Interpreter(model, options).also {
                interpreter = it
                status = "model loaded in ${SystemClock.elapsedRealtime() - started} ms"
                Log.i(TAG, status)
            }
        } catch (t: Throwable) {
            failed = true
            status = "FAILED to load (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Depth model unavailable", t)
            null
        }
    }

    /**
     * Relative inverse depth for [photo] (any size; it is squeezed to the model's square input,
     * which the renderer stretches back). Null if the model can't run; the caller then skips blur.
     */
    @Synchronized
    fun estimate(context: Context, photo: Bitmap): LensRenderer.DepthMap? {
        val model = open(context.applicationContext) ?: return null
        return try {
            val started = SystemClock.elapsedRealtime()
            val small = Bitmap.createScaledBitmap(photo, SIZE, SIZE, true)
            val px = IntArray(SIZE * SIZE)
            small.getPixels(px, 0, SIZE, 0, 0, SIZE, SIZE)
            if (small !== photo) small.recycle()
            input.rewind()
            val floats = input.asFloatBuffer()
            val rgb = FloatArray(SIZE * SIZE * 3)
            var j = 0
            for (p in px) {
                rgb[j++] = ((p shr 16) and 0xFF) / 255f
                rgb[j++] = ((p shr 8) and 0xFF) / 255f
                rgb[j++] = (p and 0xFF) / 255f
            }
            floats.put(rgb)
            input.rewind()
            output.rewind()
            model.run(input, output)
            output.rewind()
            val depth = FloatArray(SIZE * SIZE)
            output.asFloatBuffer().get(depth)
            val ms = SystemClock.elapsedRealtime() - started
            status = "working, last photo took $ms ms"
            Log.i(TAG, "depth in $ms ms")
            LensRenderer.DepthMap(depth, SIZE, SIZE)
        } catch (t: Throwable) {
            status = "FAILED to run (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Depth estimate failed", t)
            null
        }
    }
}
