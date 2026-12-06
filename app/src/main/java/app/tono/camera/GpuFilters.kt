package app.tono.camera

import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLES31
import android.util.Log
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors

/**
 * The heavy image filters of the merge finish (box blurs and the guided filter), on the GPU with
 * OpenGL ES 3.1 compute shaders (built into every Android phone, so no extra download size).
 * Every call returns false if the GPU path can't run, and the caller uses its CPU version.
 * One GL context lives on its own thread.
 */
object GpuFilters {
    private const val TAG = "TonoGpu"
    private val thread = Executors.newSingleThreadExecutor { r -> Thread(r, "tono-gpu") }
    private val dispatcher = thread.asCoroutineDispatcher()

    @Volatile var enabled = true
    @Volatile var status = "not used yet"; private set

    private var ready: Boolean? = null
    private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var context: EGLContext = EGL14.EGL_NO_CONTEXT
    private var surface: EGLSurface = EGL14.EGL_NO_SURFACE
    private var maxBlock = 0L
    private var progBlurH = 0
    private var progBlurV = 0
    private var progSquare = 0
    private var progCoef = 0
    private var progApply = 0
    private val buffers = IntArray(5)
    private var capacity = 0L

    private const val HEADER = """#version 310 es
layout(local_size_x = 256) in;
uniform int W; uniform int H; uniform int R;
uniform float A; uniform float B;
"""

    private val BLUR_H = HEADER + """
layout(std430, binding = 0) readonly buffer Src { float s[]; };
layout(std430, binding = 1) writeonly buffer Dst { float d[]; };
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= W * H) return;
    int y = i / W; int x = i - y * W; int o = y * W;
    float acc = 0.0;
    for (int k = -R; k <= R; k++) acc += s[o + clamp(x + k, 0, W - 1)];
    d[i] = acc / float(2 * R + 1);
}"""

    private val BLUR_V = HEADER + """
layout(std430, binding = 0) readonly buffer Src { float s[]; };
layout(std430, binding = 1) writeonly buffer Dst { float d[]; };
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= W * H) return;
    int y = i / W; int x = i - y * W;
    float acc = 0.0;
    for (int k = -R; k <= R; k++) acc += s[clamp(y + k, 0, H - 1) * W + x];
    d[i] = acc / float(2 * R + 1);
}"""

    private val SQUARE = HEADER + """
layout(std430, binding = 0) readonly buffer Src { float s[]; };
layout(std430, binding = 1) writeonly buffer Dst { float d[]; };
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= W * H) return;
    d[i] = s[i] * s[i];
}"""

    /** mean in buffer 0, mean of squares in buffer 1 -> a in buffer 1, b in buffer 0. eps = (A*(B - m/255))^2, or B if A == 0. */
    private val COEF = HEADER + """
layout(std430, binding = 0) buffer M { float m[]; };
layout(std430, binding = 1) buffer Q { float q[]; };
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= W * H) return;
    float mean = m[i];
    float v = max(q[i] - mean * mean, 0.0);
    float e = A == 0.0 ? B : (A * (B - mean / 255.0)) * (A * (B - mean / 255.0));
    float a = v / (v + max(e, 1e-12));
    q[i] = a;
    m[i] = mean - a * mean;
}"""

    /** out = a * p + b (a in 1, b in 0, p in 2, out to 3). */
    private val APPLY = HEADER + """
layout(std430, binding = 0) readonly buffer Bb { float b[]; };
layout(std430, binding = 1) readonly buffer Aa { float a[]; };
layout(std430, binding = 2) readonly buffer P { float p[]; };
layout(std430, binding = 3) writeonly buffer O { float o[]; };
void main() {
    int i = int(gl_GlobalInvocationID.x);
    if (i >= W * H) return;
    o[i] = a[i] * p[i] + b[i];
}"""

    private fun setup(): Boolean {
        ready?.let { return it }
        val ok = try {
            display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
            val ver = IntArray(2)
            check(EGL14.eglInitialize(display, ver, 0, ver, 1)) { "eglInitialize" }
            val attrs = intArrayOf(EGL14.EGL_RENDERABLE_TYPE, 0x40 /* EGL_OPENGL_ES3_BIT */, EGL14.EGL_SURFACE_TYPE, EGL14.EGL_PBUFFER_BIT, EGL14.EGL_NONE)
            val configs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            check(EGL14.eglChooseConfig(display, attrs, 0, configs, 0, 1, n, 0) && n[0] > 0) { "no ES3 config" }
            context = EGL14.eglCreateContext(display, configs[0], EGL14.EGL_NO_CONTEXT,
                intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            check(context != EGL14.EGL_NO_CONTEXT) { "no context" }
            surface = EGL14.eglCreatePbufferSurface(display, configs[0], intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE), 0)
            check(EGL14.eglMakeCurrent(display, surface, surface, context)) { "makeCurrent" }
            val glVer = GLES20.glGetString(GLES20.GL_VERSION) ?: ""
            check(glVer.contains("OpenGL ES 3.") && !glVer.contains("OpenGL ES 3.0")) { "needs ES 3.1+, got $glVer" }
            val renderer = GLES20.glGetString(GLES20.GL_RENDERER) ?: ""
            // Software GL (emulators) is far slower than the CPU code.
            check(listOf("SwiftShader", "llvmpipe", "Software", "Emulator").none { renderer.contains(it, ignoreCase = true) }) { "software renderer $renderer" }
            val v = IntArray(1)
            GLES20.glGetIntegerv(GLES31.GL_MAX_SHADER_STORAGE_BLOCK_SIZE, v, 0)
            maxBlock = v[0].toLong() and 0xFFFFFFFFL
            progBlurH = program(BLUR_H); progBlurV = program(BLUR_V); progSquare = program(SQUARE)
            progCoef = program(COEF); progApply = program(APPLY)
            GLES20.glGenBuffers(buffers.size, buffers, 0)
            status = "GPU ready (${GLES20.glGetString(GLES20.GL_RENDERER)}, max block ${maxBlock / 1_000_000} MB)"
            true
        } catch (t: Throwable) {
            Log.w(TAG, "GPU filters unavailable", t)
            status = "CPU (GPU unavailable: ${t.message})"
            false
        }
        Log.i(TAG, status)
        ready = ok
        return ok
    }

    private fun program(src: String): Int {
        val sh = GLES20.glCreateShader(GLES31.GL_COMPUTE_SHADER)
        GLES20.glShaderSource(sh, src)
        GLES20.glCompileShader(sh)
        val ok = IntArray(1)
        GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { "compile: " + GLES20.glGetShaderInfoLog(sh) }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sh)
        GLES20.glLinkProgram(p)
        GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "link: " + GLES20.glGetProgramInfoLog(p) }
        return p
    }

    private fun ensure(n: Int) {
        val bytes = n.toLong() * 4
        check(bytes <= maxBlock) { "image too big for GPU buffers" }
        check((n + 255) / 256 <= 65535) { "image too big for one dispatch" }
        if (bytes <= capacity) return
        for (b in buffers) {
            GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, b)
            GLES20.glBufferData(GLES31.GL_SHADER_STORAGE_BUFFER, bytes.toInt(), null, GLES30.GL_DYNAMIC_COPY)
        }
        capacity = bytes
    }

    private fun upload(slot: Int, data: FloatArray) {
        val bb = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.nativeOrder())
        bb.asFloatBuffer().put(data)
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[slot])
        GLES20.glBufferSubData(GLES31.GL_SHADER_STORAGE_BUFFER, 0, data.size * 4, bb)
    }

    private fun download(slot: Int, out: FloatArray) {
        GLES31.glMemoryBarrier(GLES31.GL_BUFFER_UPDATE_BARRIER_BIT or GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
        GLES20.glBindBuffer(GLES31.GL_SHADER_STORAGE_BUFFER, buffers[slot])
        val mapped = GLES30.glMapBufferRange(GLES31.GL_SHADER_STORAGE_BUFFER, 0, out.size * 4, GLES30.GL_MAP_READ_BIT) as? ByteBuffer
            ?: error("map failed")
        mapped.order(ByteOrder.nativeOrder()).asFloatBuffer().get(out)
        GLES30.glUnmapBuffer(GLES31.GL_SHADER_STORAGE_BUFFER)
    }

    private fun run(prog: Int, w: Int, h: Int, r: Int, a: Float, b: Float, vararg slots: Int) {
        GLES20.glUseProgram(prog)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "W"), w)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "H"), h)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(prog, "R"), r)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "A"), a)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(prog, "B"), b)
        for ((binding, slot) in slots.withIndex()) GLES30.glBindBufferBase(GLES31.GL_SHADER_STORAGE_BUFFER, binding, buffers[slot])
        GLES31.glDispatchCompute((w * h + 255) / 256, 1, 1)
        GLES31.glMemoryBarrier(GLES31.GL_SHADER_STORAGE_BARRIER_BIT)
    }

    /** Two-pass box blur of [slot] in place (same as the CPU version), using [tmp]. */
    private fun blurSlot(slot: Int, tmp: Int, w: Int, h: Int, r: Int) {
        repeat(2) {
            run(progBlurH, w, h, r, 0f, 0f, slot, tmp)
            run(progBlurV, w, h, r, 0f, 0f, tmp, slot)
        }
    }

    private suspend fun <T> onGpu(block: () -> T): T? = if (!enabled) null else withContext(dispatcher) {
        if (!setup()) return@withContext null
        try {
            val t0 = System.nanoTime()
            val res = block()
            GLES20.glFinish()
            val err = GLES20.glGetError()
            check(err == GLES20.GL_NO_ERROR) { "GL error $err" }
            status = "GPU (last filter ${(System.nanoTime() - t0) / 1_000_000} ms)"
            res
        } catch (t: Throwable) {
            Log.w(TAG, "GPU filter failed, using CPU", t)
            status = "CPU (GPU filter failed: ${t.message})"
            null
        }
    }

    /** Two-pass box blur in place. False = not done (use the CPU). */
    suspend fun boxBlur(p: FloatArray, w: Int, h: Int, r: Int): Boolean = onGpu {
        ensure(p.size)
        upload(0, p)
        blurSlot(0, 1, w, h, r)
        download(0, p)
        true
    } ?: false

    /**
     * Self-guided filter, same maths as NightMerge.guided. eps = (epsA * (epsB - mean/255))^2,
     * or epsB when epsA == 0. Result in [out]. False = not done (use the CPU).
     */
    suspend fun guided(p: FloatArray, out: FloatArray, w: Int, h: Int, r: Int, epsA: Float, epsB: Float): Boolean = onGpu {
        ensure(p.size)
        upload(2, p)
        // mean -> 0, mean of squares -> 1
        GLES20.glBindBuffer(GLES30.GL_COPY_READ_BUFFER, buffers[2])
        GLES20.glBindBuffer(GLES30.GL_COPY_WRITE_BUFFER, buffers[0])
        GLES30.glCopyBufferSubData(GLES30.GL_COPY_READ_BUFFER, GLES30.GL_COPY_WRITE_BUFFER, 0, 0, p.size * 4)
        run(progSquare, w, h, 0, 0f, 0f, 2, 1)
        blurSlot(0, 4, w, h, r)
        blurSlot(1, 4, w, h, r)
        run(progCoef, w, h, 0, epsA, epsB, 0, 1)
        blurSlot(0, 4, w, h, r)
        blurSlot(1, 4, w, h, r)
        run(progApply, w, h, 0, 0f, 0f, 0, 1, 2, 3)
        download(3, out)
        true
    } ?: false
}
