package qa.colour

import app.tono.camera.Look
import app.tono.camera.Looks

/**
 * The only file that touches app code. Maps each test spec to the app's look, and copies the
 * two real rendering paths (33-point cube) so tests also cover what the phone actually does.
 */
object LooksUnderTest {
    val pairs: List<Pair<LookSpec, Look>> = Look.ALL.map { look ->
        (LookSpec.byName[look.label] ?: error("No LookSpec for look '${look.label}': add one in LookSpec.kt")) to look
    }

    fun pure(look: Look): LookFn = { rgb -> Looks.apply(look, rgb) }

    private val floatCubes = HashMap<String, FloatArray>()
    private val intCubes = HashMap<String, Array<Array<IntArray>>>()

    /** Saved-photo path: 8-bit pixel, trilinear lookup in the float cube, 8-bit out (mirrors PhotoDeveloper.lookup). */
    fun photoPath(look: Look, n: Int = 33): LookFn {
        if (look.identity) return { rgb -> quantise(rgb) }
        val cube = floatCubes.getOrPut(look.id) { look.floatCube(n) }
        return { rgb -> unpack(lookupArgb(pack(rgb), cube, n)) }
    }

    /** Preview path: 8-bit cube (what Media3 SingleColorLut gets), trilinear sampling like the GPU. */
    fun previewPath(look: Look, n: Int = 33): LookFn {
        if (look.identity) return { rgb -> quantise(rgb) }
        val cube = intCubes.getOrPut(look.id) { look.cube(n) }
        return { rgb ->
            val s = n - 1f
            val f = FloatArray(3) { (rgb[it].coerceIn(0f, 1f) * 255f + 0.5f).toInt() / 255f * s }
            val i0 = IntArray(3) { minOf(f[it].toInt(), n - 2) }
            val d = FloatArray(3) { f[it] - i0[it] }
            val out = FloatArray(3)
            for (i in 0..1) for (j in 0..1) for (k in 0..1) {
                val w = (if (i == 0) 1 - d[0] else d[0]) * (if (j == 0) 1 - d[1] else d[1]) * (if (k == 0) 1 - d[2] else d[2])
                val c = cube[i0[0] + i][i0[1] + j][i0[2] + k]
                out[0] += w * ((c shr 16) and 0xFF) / 255f
                out[1] += w * ((c shr 8) and 0xFF) / 255f
                out[2] += w * (c and 0xFF) / 255f
            }
            quantise(out)
        }
    }

    fun pack(rgb: FloatArray): Int =
        (0xFF shl 24) or (to255(rgb[0]) shl 16) or (to255(rgb[1]) shl 8) or to255(rgb[2])

    fun unpack(c: Int) = floatArrayOf(((c shr 16) and 0xFF) / 255f, ((c shr 8) and 0xFF) / 255f, (c and 0xFF) / 255f)

    private fun quantise(rgb: FloatArray) = unpack(pack(rgb))
    private fun to255(v: Float) = (v * 255f + 0.5f).toInt().coerceIn(0, 255)

    /** Same maths as PhotoDeveloper.lookup (private there). Keep the two in step. */
    fun lookupArgb(argb: Int, cube: FloatArray, n: Int): Int {
        val scale = (n - 1) / 255f
        val fr = ((argb shr 16) and 0xFF) * scale
        val fg = ((argb shr 8) and 0xFF) * scale
        val fb = (argb and 0xFF) * scale
        val r0 = minOf(fr.toInt(), n - 2); val dr = fr - r0
        val g0 = minOf(fg.toInt(), n - 2); val dg = fg - g0
        val b0 = minOf(fb.toInt(), n - 2); val db = fb - b0
        var r = 0f; var g = 0f; var b = 0f
        for (i in 0..1) {
            val wr = if (i == 0) 1 - dr else dr
            for (j in 0..1) {
                val wg = if (j == 0) 1 - dg else dg
                for (k in 0..1) {
                    val wb = if (k == 0) 1 - db else db
                    val w = wr * wg * wb
                    val idx = (((r0 + i) * n + (g0 + j)) * n + (b0 + k)) * 3
                    r += w * cube[idx]; g += w * cube[idx + 1]; b += w * cube[idx + 2]
                }
            }
        }
        return (0xFF shl 24) or (to255(r) shl 16) or (to255(g) shl 8) or to255(b)
    }
}

/** Negative control: what punchy stock phone processing does (big saturation, hard contrast, cool greys). */
val stockLikeLook: LookFn = { rgb ->
    val lab = ColourScience.srgbToLab(rgb)
    val l = 50 + (lab.l - 50) * 1.25
    ColourScience.labToSrgb(Lab(l.coerceIn(0.0, 100.0), lab.a * 1.4, lab.b * 1.4 - 2.0))
}
