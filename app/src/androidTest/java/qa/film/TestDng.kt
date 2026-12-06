package qa.film

import app.tono.camera.RawDeveloper
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Makes small synthetic DNG files laid out like Android's DngCreator output, from a scene given
 * as linear sRGB per pixel. The fake sensor sees linear sRGB times [sensorGain] (so its own
 * colour matrices are exact), under a light of [sceneKelvin].
 */
class TestDng(
    val width: Int = 64,
    val height: Int = 48,
    val sensorGain: DoubleArray = doubleArrayOf(0.55, 1.0, 0.75),
    val black: Int = 64,
    val white: Int = 1023,
    val sceneKelvin: Double = 6504.0,
    val order: ByteOrder = ByteOrder.LITTLE_ENDIAN,
    val vignette: Double = 0.0,
    val withGainMap: Boolean = false,
    val asShotKelvin: Double? = null,
    val orientation: Int = 1,
) {
    /** XYZ (D65 white) -> camera. */
    val colorMatrix: DoubleArray = RawDeveloper.mul(
        doubleArrayOf(sensorGain[0], 0.0, 0.0, 0.0, sensorGain[1], 0.0, 0.0, 0.0, sensorGain[2]),
        XYZ_TO_SRGB,
    )
    /** White-balanced camera (= linear sRGB) -> XYZ D50. */
    val forwardMatrix: DoubleArray = RawDeveloper.mul(RawDeveloper.bradford(D65, D50), SRGB_TO_XYZ)

    /** Camera values for a grey under a light of this temperature (max channel = 1). */
    fun cameraNeutral(kelvin: Double): DoubleArray {
        val n = RawDeveloper.mul(colorMatrix, RawDeveloper.kelvinToXyz(kelvin))
        val mx = n.max(); return DoubleArray(3) { n[it] / mx }
    }

    /**
     * Builds the file. [scene] gives the linear sRGB reflectance (as seen under D65) at each pixel;
     * the light's colour tints it like a real sensor would see it, and [exposure] scales it
     * (1.0 = the sensor clips at reflectance 1).
     */
    fun build(exposure: Double = 1.0, scene: (Int, Int) -> DoubleArray): ByteArray {
        val light = cameraNeutral(sceneKelvin)
        val d65 = cameraNeutral(6504.0)
        val data = ShortArray(width * height)
        for (y in 0 until height) for (x in 0 until width) {
            val s = scene(x, y)
            val cam = DoubleArray(3) { c -> (s[c] * sensorGain[c]) / d65[c] * light[c] }
            val c = CFA[((y and 1) shl 1) or (x and 1)]
            var v = cam[c] * exposure
            if (vignette > 0) v *= vignetteAt(x, y)
            data[y * width + x] = (black + (v * (white - black)).coerceIn(0.0, (white - black).toDouble())).toInt().toShort()
        }
        val neutral = asShotKelvin?.let { cameraNeutral(it) } ?: light
        return write(data, neutral)
    }

    fun vignetteAt(x: Int, y: Int): Double {
        val dx = (x - (width - 1) / 2.0) / (width / 2.0); val dy = (y - (height - 1) / 2.0) / (height / 2.0)
        return 1 - vignette * (dx * dx + dy * dy) / 2
    }

    private class Tag(val id: Int, val type: Int, val count: Int, val payload: ByteArray)

    private fun write(data: ShortArray, neutral: DoubleArray): ByteArray {
        val tags = mutableListOf<Tag>()
        fun bb(n: Int) = ByteBuffer.allocate(n).order(order)
        fun short(id: Int, vararg v: Int) = tags.add(Tag(id, 3, v.size, bb(v.size * 2).apply { v.forEach { putShort(it.toShort()) } }.array()))
        fun long(id: Int, vararg v: Int) = tags.add(Tag(id, 4, v.size, bb(v.size * 4).apply { v.forEach { putInt(it) } }.array()))
        fun bytes(id: Int, vararg v: Int) = tags.add(Tag(id, 1, v.size, ByteArray(v.size) { v[it].toByte() }))
        fun srat(id: Int, v: DoubleArray) = tags.add(Tag(id, 10, v.size, bb(v.size * 8).apply { v.forEach { putInt((it * 1_000_000).toInt()); putInt(1_000_000) } }.array()))
        fun rat(id: Int, v: DoubleArray) = tags.add(Tag(id, 5, v.size, bb(v.size * 8).apply { v.forEach { putInt((it * 1_000_000).toInt()); putInt(1_000_000) } }.array()))
        fun undef(id: Int, v: ByteArray) = tags.add(Tag(id, 7, v.size, v))

        short(256, width); short(257, height); short(258, 16); short(259, 1); short(262, 32803)
        long(273, 0) // patched below
        short(274, orientation); short(277, 1); long(278, height); long(279, width * height * 2)
        short(33421, 2, 2); bytes(33422, *CFA)
        short(50713, 1, 1); rat(50714, doubleArrayOf(black.toDouble())); long(50717, white)
        srat(50721, colorMatrix); rat(50728, neutral); short(50778, 21); srat(50964, forwardMatrix)
        if (withGainMap) undef(51009, gainMapOpcodes())
        tags.sortBy { it.id }

        val out = ByteArrayOutputStream()
        val headerAndIfd = 8 + 2 + tags.size * 12 + 4
        var extra = headerAndIfd
        val extraOffsets = tags.map { t -> if (t.payload.size > 4) extra.also { extra += (t.payload.size + 1) and -2 } else -1 }
        val stripOffset = extra
        val head = bb(headerAndIfd)
        head.put(if (order == ByteOrder.LITTLE_ENDIAN) 'I'.code.toByte() else 'M'.code.toByte())
        head.put(if (order == ByteOrder.LITTLE_ENDIAN) 'I'.code.toByte() else 'M'.code.toByte())
        head.putShort(42); head.putInt(8); head.putShort(tags.size.toShort())
        for ((i, t) in tags.withIndex()) {
            head.putShort(t.id.toShort()); head.putShort(t.type.toShort()); head.putInt(t.count)
            if (t.id == 273) head.putInt(stripOffset)
            else if (t.payload.size > 4) head.putInt(extraOffsets[i])
            else { val p = t.payload.copyOf(4); head.put(p) }
        }
        head.putInt(0)
        out.write(head.array())
        for (t in tags) if (t.payload.size > 4) { out.write(t.payload); if (t.payload.size % 2 == 1) out.write(0) }
        val px = bb(data.size * 2); data.forEach { px.putShort(it) }
        out.write(px.array())
        return out.toByteArray()
    }

    /** One gain map per Bayer position that undoes [vignette] (opcode lists are always big-endian). */
    private fun gainMapOpcodes(): ByteArray {
        val pv = 9; val ph = 9
        val maps = (0 until 4).map { i ->
            val b = ByteBuffer.allocate(4 * 10 + 8 * 4 + 4 + pv * ph * 4).order(ByteOrder.BIG_ENDIAN)
            b.putInt(i shr 1); b.putInt(i and 1); b.putInt(height); b.putInt(width)
            b.putInt(0); b.putInt(1); b.putInt(2); b.putInt(2); b.putInt(pv); b.putInt(ph)
            b.putDouble(1.0 / (pv - 1)); b.putDouble(1.0 / (ph - 1)); b.putDouble(0.0); b.putDouble(0.0); b.putInt(1)
            for (v in 0 until pv) for (hh in 0 until ph) {
                val x = (hh.toDouble() / (ph - 1) * width).toInt().coerceAtMost(width - 1)
                val y = (v.toDouble() / (pv - 1) * height).toInt().coerceAtMost(height - 1)
                b.putFloat((1 / vignetteAt(x, y)).toFloat())
            }
            b.array()
        }
        val out = ByteBuffer.allocate(4 + maps.sumOf { 16 + it.size }).order(ByteOrder.BIG_ENDIAN)
        out.putInt(maps.size)
        for (m in maps) { out.putInt(9); out.putInt(0x01030000); out.putInt(0); out.putInt(m.size); out.put(m) }
        return out.array()
    }

    companion object {
        val CFA = intArrayOf(0, 1, 1, 2) // RGGB
        val D65 = doubleArrayOf(0.95047, 1.0, 1.08883)
        val D50 = doubleArrayOf(0.96422, 1.0, 0.82521)
        val SRGB_TO_XYZ = doubleArrayOf(
            0.4124564, 0.3575761, 0.1804375, 0.2126729, 0.7151522, 0.0721750, 0.0193339, 0.1191920, 0.9503041,
        )
        val XYZ_TO_SRGB = RawDeveloper.invert(SRGB_TO_XYZ)
    }
}
