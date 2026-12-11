package app.tono.camera

import android.content.Context
import android.graphics.Bitmap
import android.os.SystemClock
import android.util.Log
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.CompatibilityList
import org.tensorflow.lite.gpu.GpuDelegate
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.concurrent.Executors
import kotlin.math.sqrt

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
    private const val SIZE = DepthFusion.SIZE

    /**
     * Long side of the upright copy callers pass to [estimate]. Larger than the model's input so the
     * close-ups in [DepthFusion] see real detail.
     */
    const val INPUT_LONG_SIDE = 2048

    /** Shown in the settings dialog so a failure on the phone is visible. */
    @Volatile var status: String = "not used yet"
        private set

    private var interpreter: Interpreter? = null
    private var failed = false
    /** "TPU", "GPU" or "CPU": where the model runs (shown on the info screen). */
    @Volatile var runsOn = "?"
        private set
    /**
     * The GPU delegate (OpenGL backend on Pixels) belongs to the thread that made it, so the model is
     * opened and run on one thread of its own.
     */
    private val thread = Executors.newSingleThreadExecutor { Thread(it, "tono-depth") }
    private fun <T> onDepthThread(block: () -> T): T = thread.submit(block).get()
    private val input: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(SIZE * SIZE * 3 * 4).order(ByteOrder.nativeOrder())
    }
    private val output: ByteBuffer by lazy {
        ByteBuffer.allocateDirect(SIZE * SIZE * 4).order(ByteOrder.nativeOrder())
    }

    /** Loads the model ahead of the first photo, off the main thread. */
    fun warmUp(context: Context) {
        val app = context.applicationContext
        thread.execute { open(app) }
    }

    private fun mapModel(context: Context) = context.assets.openFd(MODEL).use { fd ->
        FileInputStream(fd.fileDescriptor).channel.use { ch ->
            ch.map(FileChannel.MapMode.READ_ONLY, fd.startOffset, fd.declaredLength)
        }
    }

    private fun cpuInterpreter(context: Context): Interpreter {
        val cores = Runtime.getRuntime().availableProcessors()
        return Interpreter(mapModel(context), Interpreter.Options().setNumThreads(if (cores >= 8) 4 else 2))
    }

    /**
     * The fastest place on this phone to run the model whose depth map matches the CPU's on a test
     * scene (correlation >= [GPU_MATCH]), so quality never drops. Pixels' Tensor TPU is only reachable
     * through NNAPI (deprecated but still present); the Mali GPU through the GPU delegate. Each is
     * tried, checked against the CPU and timed once per app version; the winner is remembered.
     */
    private fun acceleratedInterpreter(context: Context): Interpreter? {
        if (!Tuning.depthAccelerated) return null
        // Emulators: no TPU or real GPU, and the extra CPU reference run would take minutes.
        if (isEmulator) return null
        val prefs = context.getSharedPreferences("tono_depth", Context.MODE_PRIVATE)
        val key = "accel_" + try {
            context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        } catch (_: Throwable) { 0L }
        val known = prefs.getString(key, null)
        if (known != null) accelReport = prefs.getString("report", "") ?: ""
        if (known == "CPU") return null
        if (known != null) return build(context, known)?.also { runsOn = known }
        // First launch of this version: try each, keep the fastest that matches the CPU.
        val scene = testScene()
        var best: String? = null; var bestMs = Long.MAX_VALUE
        val cpuMs: Long
        val reference: FloatArray
        cpuInterpreter(context).let { cpu ->
            val t0 = SystemClock.elapsedRealtime()
            reference = runOn(cpu, scene)
            cpuMs = SystemClock.elapsedRealtime() - t0
            cpu.close()
        }
        val report = StringBuilder("CPU ${cpuMs} ms")
        for (name in listOf("TPU", "GPU")) {
            val m = build(context, name) ?: run { report.append(", $name unavailable"); null } ?: continue
            try {
                runOn(m, scene) // first run compiles
                val t0 = SystemClock.elapsedRealtime()
                val out = runOn(m, scene)
                val ms = SystemClock.elapsedRealtime() - t0
                val r = correlation(out, reference)
                report.append(", $name ${ms} ms (match ${"%.4f".format(r)})")
                if (r >= GPU_MATCH && ms < bestMs && ms < cpuMs * 0.8) { best = name; bestMs = ms }
            } catch (t: Throwable) {
                report.append(", $name failed")
                Log.w(TAG, "$name depth failed", t)
            }
            closeModel(m)
        }
        accelReport = report.toString()
        Log.i(TAG, "Depth accelerators: $accelReport -> ${best ?: "CPU"}")
        prefs.edit().putString(key, best ?: "CPU").putString("report", accelReport).apply()
        val chosen = best ?: return null
        return build(context, chosen)?.also { runsOn = chosen }
    }

    /** What the one-time accelerator check measured (info screen). */
    @Volatile var accelReport = ""
        private set

    private val delegates = HashMap<Interpreter, org.tensorflow.lite.Delegate>()

    private fun closeModel(m: Interpreter) {
        m.close()
        delegates.remove(m)?.let { (it as? AutoCloseable)?.close() }
    }

    private fun build(context: Context, name: String): Interpreter? = try {
        val delegate: org.tensorflow.lite.Delegate = when (name) {
            "TPU" -> org.tensorflow.lite.nnapi.NnApiDelegate(
                org.tensorflow.lite.nnapi.NnApiDelegate.Options()
                    .setAllowFp16(true)
                    .setUseNnapiCpu(false)
                    .setExecutionPreference(org.tensorflow.lite.nnapi.NnApiDelegate.Options.EXECUTION_PREFERENCE_SUSTAINED_SPEED)
                    .setCacheDir(context.cacheDir.absolutePath)
                    .setModelToken("depth_v2"))
            else -> {
                val compat = CompatibilityList()
                if (!compat.isDelegateSupportedOnThisDevice) return null
                GpuDelegate(compat.bestOptionsForThisDevice
                    .setPrecisionLossAllowed(false)
                    .setSerializationParams(context.cacheDir.absolutePath, "depth_v2"))
            }
        }
        try {
            Interpreter(mapModel(context), Interpreter.Options().addDelegate(delegate)).also { delegates[it] = delegate }
        } catch (t: Throwable) { (delegate as? AutoCloseable)?.close(); throw t }
    } catch (t: Throwable) {
        Log.w(TAG, "$name delegate unavailable", t)
        null
    }

    private fun open(context: Context): Interpreter? {
        interpreter?.let { return it }
        if (failed) return null
        return try {
            val started = SystemClock.elapsedRealtime()
            val g = acceleratedInterpreter(context)
            runsOn = if (g != null) "GPU" else "CPU"
            (g ?: cpuInterpreter(context)).also {
                interpreter = it
                status = "model loaded on the $runsOn in ${SystemClock.elapsedRealtime() - started} ms"
                Log.i(TAG, status)
            }
        } catch (t: Throwable) {
            failed = true
            status = "FAILED to load (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Depth model unavailable", t)
            null
        }
    }

    /** A synthetic room: floor gradient, a near box and a far wall, enough to tell a sane depth map. */
    private fun testScene(): FloatArray {
        val rgb = FloatArray(SIZE * SIZE * 3)
        for (y in 0 until SIZE) for (x in 0 until SIZE) {
            val i = (y * SIZE + x) * 3
            val floor = y > SIZE / 2
            val box = x in SIZE / 5 until SIZE / 2 && y in SIZE / 3 until SIZE * 4 / 5
            val v = when {
                box -> 0.75f - 0.2f * (x - SIZE / 5f) / SIZE
                floor -> 0.25f + 0.5f * (y - SIZE / 2f) / SIZE + 0.05f * ((x / 16 + y / 16) % 2)
                else -> 0.55f + 0.02f * ((x / 40) % 2)
            }
            rgb[i] = v; rgb[i + 1] = v * 0.95f; rgb[i + 2] = v * 0.85f
        }
        return rgb
    }

    private fun runOn(model: Interpreter, rgb: FloatArray): FloatArray {
        input.rewind(); input.asFloatBuffer().put(rgb); input.rewind()
        output.rewind()
        model.run(input, output)
        output.rewind()
        val depth = FloatArray(SIZE * SIZE)
        output.asFloatBuffer().get(depth)
        return depth
    }

    private fun correlation(a: FloatArray, b: FloatArray): Double {
        var ma = 0.0; var mb = 0.0
        for (i in a.indices) { ma += a[i]; mb += b[i] }
        ma /= a.size; mb /= b.size
        var sab = 0.0; var saa = 0.0; var sbb = 0.0
        for (i in a.indices) { val da = a[i] - ma; val db = b[i] - mb; sab += da * db; saa += da * da; sbb += db * db }
        return if (saa <= 0 || sbb <= 0) 0.0 else sab / sqrt(saa * sbb)
    }

    /**
     * Relative inverse depth for [photo] (upright, long side about [INPUT_LONG_SIDE]): the whole frame
     * plus close-ups fused by [DepthFusion], at the photo's own shape. Null if the model can't run;
     * the caller then skips blur.
     */
    fun estimate(context: Context, photo: Bitmap): LensRenderer.DepthMap? {
        val app = context.applicationContext
        return onDepthThread { estimateHere(app, photo) }
    }

    private fun estimateHere(context: Context, photo: Bitmap): LensRenderer.DepthMap? {
        if (open(context) == null) return null
        return try {
            val started = SystemClock.elapsedRealtime()
            // A full-size photo is brought down to the working input size first.
            val k = INPUT_LONG_SIDE.toFloat() / maxOf(photo.width, photo.height)
            val src = if (k < 0.8f) Bitmap.createScaledBitmap(photo, (photo.width * k).toInt().coerceAtLeast(1),
                (photo.height * k).toInt().coerceAtLeast(1), true) else photo
            val w = src.width; val h = src.height
            val px = IntArray(w * h)
            src.getPixels(px, 0, w, 0, 0, w, h)
            if (src !== photo) src.recycle()
            // Close-ups for sharper outlines, except on emulators (CPU only, minutes per run).
            val grid = if (Tuning.depthDetail && !isEmulator) 2 else 0
            var runs = 0
            val map = DepthFusion.estimate(px, w, h, grid) { argb -> runs++; runModel(context, argb) }
            val ms = SystemClock.elapsedRealtime() - started
            status = "working on the $runsOn, last photo took $ms ms ($runs runs)"
            Log.i(TAG, "depth in $ms ms ($runsOn, $runs runs)")
            map
        } catch (t: Throwable) {
            status = "FAILED to run (${t.javaClass.simpleName}: ${t.message})"
            Log.e(TAG, "Depth estimate failed", t)
            null
        }
    }

    private val isEmulator get() = android.os.Build.HARDWARE.let { it == "ranchu" || it == "goldfish" }

    /** One run of the model on a SIZE x SIZE ARGB picture; falls back to the CPU if the accelerator fails. */
    private fun runModel(context: Context, argb: IntArray): FloatArray {
        val model = interpreter ?: throw IllegalStateException("model not loaded")
        val rgb = FloatArray(SIZE * SIZE * 3)
        var j = 0
        for (p in argb) {
            rgb[j++] = ((p shr 16) and 0xFF) / 255f
            rgb[j++] = ((p shr 8) and 0xFF) / 255f
            rgb[j++] = (p and 0xFF) / 255f
        }
        return try { runOn(model, rgb) } catch (t: Throwable) {
            if (runsOn == "CPU") throw t
            Log.w(TAG, "$runsOn run failed, back to the CPU", t)
            closeModel(model)
            runsOn = "CPU"
            val cpu = cpuInterpreter(context).also { interpreter = it }
            runOn(cpu, rgb)
        }
    }

    /** At least this correlation with the CPU's depth map on the test scene, or the GPU isn't used. */
    private const val GPU_MATCH = 0.995
}
