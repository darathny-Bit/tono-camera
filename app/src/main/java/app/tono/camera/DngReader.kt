package app.tono.camera

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Reads the raw sensor data and colour metadata from a DNG file as Android's DngCreator writes it
 * (uncompressed 16-bit Bayer data in strips or tiles, TIFF in either byte order). Pure Kotlin.
 */
class RawImage(
    val width: Int,
    val height: Int,
    /** Colour of each position in the 2x2 Bayer block, row-major: 0 = red, 1 = green, 2 = blue. */
    val cfa: IntArray,
    /** Raw values, row-major, unsigned 16-bit stored in shorts. */
    val data: ShortArray,
    /** Black level per 2x2 Bayer position. */
    val black: FloatArray,
    val white: Float,
    /** XYZ -> camera, row-major 3x3, for each calibration illuminant. */
    val colorMatrix1: DoubleArray?,
    val colorMatrix2: DoubleArray?,
    /** Camera (white balanced) -> XYZ D50, row-major 3x3. */
    val forwardMatrix1: DoubleArray?,
    val forwardMatrix2: DoubleArray?,
    val illuminant1: Int,
    val illuminant2: Int,
    /** Camera values of a neutral grey under the scene light (the phone's auto white balance). */
    val asShotNeutral: DoubleArray?,
    val baselineExposure: Double,
    /** TIFF orientation: 1 normal, 3 = 180°, 6 = 90° clockwise, 8 = 270° clockwise. */
    val orientation: Int,
    val gainMaps: List<GainMap>,
    val warp: Warp?,
    /** Exposure of the frame, when the DNG says (seconds, ISO, f-number): how bright the scene really is. */
    val exposureTime: Double? = null,
    val iso: Double? = null,
    val fNumber: Double? = null,
) {
    /**
     * Scene brightness as EV at ISO 100 for a mid-grey of [meanLinear] (geometric mean of the
     * linear picture, 1 = sensor white): about 12 for daylight, 7 for a lit room, 0 for a dark room.
     */
    fun sceneEv(meanLinear: Double): Double? {
        val t = exposureTime?.takeIf { it > 0 } ?: return null
        val s = iso?.takeIf { it > 0 } ?: return null
        val n = fNumber?.takeIf { it > 0 } ?: 1.7
        if (meanLinear <= 0) return null
        return kotlin.math.ln(n * n / t * 100.0 / s * meanLinear / 0.12) / kotlin.math.ln(2.0)
    }

    fun colourAt(x: Int, y: Int) = cfa[((y and 1) shl 1) or (x and 1)]

    /** Lens shading gain for one Bayer position, as a coarse grid over the image. */
    class GainMap(
        val top: Int, val left: Int, val rowPitch: Int, val colPitch: Int,
        val pointsV: Int, val pointsH: Int,
        val spacingV: Double, val spacingH: Double, val originV: Double, val originH: Double,
        val gains: FloatArray,
    ) {
        /** Gain at a pixel (bilinear between map points; positions are fractions of the image). */
        fun gainAt(x: Int, y: Int, w: Int, h: Int): Float {
            val fv = ((y.toDouble() / h - originV) / spacingV).coerceIn(0.0, (pointsV - 1).toDouble())
            val fh = ((x.toDouble() / w - originH) / spacingH).coerceIn(0.0, (pointsH - 1).toDouble())
            val v0 = minOf(fv.toInt(), maxOf(0, pointsV - 2)); val h0 = minOf(fh.toInt(), maxOf(0, pointsH - 2))
            val v1 = minOf(v0 + 1, pointsV - 1); val h1 = minOf(h0 + 1, pointsH - 1)
            val dv = (fv - v0).toFloat(); val dh = (fh - h0).toFloat()
            val a = gains[v0 * pointsH + h0] * (1 - dh) + gains[v0 * pointsH + h1] * dh
            val b = gains[v1 * pointsH + h0] * (1 - dh) + gains[v1 * pointsH + h1] * dh
            return a * (1 - dv) + b * dv
        }

        fun applies(x: Int, y: Int) =
            y >= top && x >= left && (y - top) % rowPitch == 0 && (x - left) % colPitch == 0
    }

    /** Lens distortion correction (DNG WarpRectilinear), one set of coefficients for all planes. */
    class Warp(val kr: DoubleArray, val kt0: Double, val kt1: Double, val cx: Double, val cy: Double) {
        val isIdentity get() = kr[0] == 1.0 && kr[1] == 0.0 && kr[2] == 0.0 && kr[3] == 0.0 && kt0 == 0.0 && kt1 == 0.0
    }
}

class DngException(message: String) : Exception(message)

object DngReader {
    private const val NEW_SUBFILE_TYPE = 254
    private const val WIDTH = 256
    private const val HEIGHT = 257
    private const val BITS = 258
    private const val COMPRESSION = 259
    private const val PHOTOMETRIC = 262
    private const val STRIP_OFFSETS = 273
    private const val ORIENTATION = 274
    private const val SAMPLES = 277
    private const val ROWS_PER_STRIP = 278
    private const val STRIP_BYTES = 279
    private const val TILE_WIDTH = 322
    private const val TILE_LENGTH = 323
    private const val TILE_OFFSETS = 324
    private const val SUB_IFDS = 330
    private const val EXPOSURE_TIME = 33434
    private const val F_NUMBER = 33437
    private const val ISO = 34855
    private const val CFA_DIM = 33421
    private const val CFA_PATTERN = 33422
    private const val BLACK_DIM = 50713
    private const val BLACK = 50714
    private const val WHITE = 50717
    private const val CM1 = 50721
    private const val CM2 = 50722
    private const val AS_SHOT_NEUTRAL = 50728
    private const val BASELINE_EXPOSURE = 50730
    private const val ILLUM1 = 50778
    private const val ILLUM2 = 50779
    private const val FM1 = 50964
    private const val FM2 = 50965
    private const val OPCODES2 = 51009
    private const val OPCODES3 = 51022

    private class Entry(val type: Int, val count: Int, val valueOffset: Int)

    fun read(buf: ByteBuffer): RawImage {
        val b = buf.duplicate()
        b.order(
            when (val bo = b.getShort(0).toInt()) {
                0x4949 -> ByteOrder.LITTLE_ENDIAN
                0x4D4D -> ByteOrder.BIG_ENDIAN
                else -> throw DngException("not a TIFF file (%04x)".format(bo))
            }
        )
        if (b.getShort(2).toInt() != 42) throw DngException("bad TIFF magic")
        val ifds = mutableListOf<Map<Int, Entry>>()
        fun readIfd(offset: Int) {
            if (offset <= 0 || offset >= b.limit() || ifds.size > 16) return
            val n = b.getShort(offset).toInt() and 0xFFFF
            val m = HashMap<Int, Entry>()
            for (i in 0 until n) {
                val p = offset + 2 + i * 12
                val tag = b.getShort(p).toInt() and 0xFFFF
                val type = b.getShort(p + 2).toInt() and 0xFFFF
                val count = b.getInt(p + 4)
                val size = typeSize(type) * count
                m[tag] = Entry(type, count, if (size <= 4) p + 8 else b.getInt(p + 8))
            }
            ifds += m
            m[SUB_IFDS]?.let { e -> for (o in ints(b, e)) readIfd(o.toInt()) }
            val next = b.getInt(offset + 2 + n * 12)
            if (next != 0) readIfd(next)
        }
        readIfd(b.getInt(4))
        if (ifds.isEmpty()) throw DngException("no IFDs")

        val rawIfd = ifds.firstOrNull { (it[PHOTOMETRIC]?.let { e -> ints(b, e)[0] } ?: 0L) == 32803L }
            ?: throw DngException("no Bayer (CFA) image in DNG")
        // Colour tags live in IFD0; image-specific tags in the raw IFD win.
        val tags = HashMap(ifds[0]).apply { putAll(rawIfd) }
        fun num(tag: Int): DoubleArray? = tags[tag]?.let { nums(b, it) }

        val w = ints(b, rawIfd.getValue(WIDTH))[0].toInt()
        val h = ints(b, rawIfd.getValue(HEIGHT))[0].toInt()
        val bits = rawIfd[BITS]?.let { ints(b, it)[0].toInt() } ?: 16
        val comp = rawIfd[COMPRESSION]?.let { ints(b, it)[0].toInt() } ?: 1
        val spp = rawIfd[SAMPLES]?.let { ints(b, it)[0].toInt() } ?: 1
        if (comp != 1) throw DngException("compressed raw ($comp) not supported")
        if (bits != 16 || spp != 1) throw DngException("raw must be 16-bit single sample (got $bits bits, $spp samples)")

        val data = ShortArray(w * h)
        val src = b.duplicate().order(b.order())
        if (rawIfd.containsKey(TILE_OFFSETS)) {
            val tw = ints(b, rawIfd.getValue(TILE_WIDTH))[0].toInt()
            val tl = ints(b, rawIfd.getValue(TILE_LENGTH))[0].toInt()
            val offs = ints(b, rawIfd.getValue(TILE_OFFSETS))
            val across = (w + tw - 1) / tw
            for ((i, o) in offs.withIndex()) {
                val tx = (i % across) * tw; val ty = (i / across) * tl
                for (yy in 0 until tl) {
                    val y = ty + yy; if (y >= h) break
                    for (xx in 0 until tw) {
                        val x = tx + xx; if (x >= w) continue
                        data[y * w + x] = src.getShort(o.toInt() + (yy * tw + xx) * 2)
                    }
                }
            }
        } else {
            val offs = ints(b, rawIfd.getValue(STRIP_OFFSETS))
            val rps = rawIfd[ROWS_PER_STRIP]?.let { ints(b, it)[0].toInt() } ?: h
            var row = 0
            for (o in offs) {
                val rows = minOf(rps, h - row)
                val sb = src.duplicate().order(b.order())
                sb.position(o.toInt())
                sb.asShortBuffer().get(data, row * w, rows * w)
                row += rows
                if (row >= h) break
            }
        }

        val cfaDim = tags[CFA_DIM]?.let { ints(b, it) } ?: longArrayOf(2, 2)
        if (cfaDim[0] != 2L || cfaDim[1] != 2L) throw DngException("only 2x2 Bayer patterns supported")
        val cfa = tags[CFA_PATTERN]?.let { e -> ints(b, e).map { it.toInt() }.toIntArray() } ?: throw DngException("no CFA pattern")
        if (cfa.size != 4 || cfa.any { it !in 0..2 }) throw DngException("unsupported CFA pattern ${cfa.toList()}")

        val blackVals = num(BLACK) ?: doubleArrayOf(0.0)
        val blackDim = tags[BLACK_DIM]?.let { ints(b, it) } ?: longArrayOf(1, 1)
        val black = FloatArray(4) { i ->
            val ry = i shr 1; val rx = i and 1
            val idx = ((ry % blackDim[0].toInt()) * blackDim[1].toInt() + (rx % blackDim[1].toInt()))
            blackVals[idx.coerceAtMost(blackVals.size - 1)].toFloat()
        }
        val white = (num(WHITE)?.get(0) ?: 65535.0).toFloat()

        val gainMaps = mutableListOf<RawImage.GainMap>()
        var warp: RawImage.Warp? = null
        tags[OPCODES2]?.let { e -> parseOpcodes(bytes(b, e)) { id, p -> if (id == 9) gainMaps += parseGainMap(p) } }
        tags[OPCODES3]?.let { e -> parseOpcodes(bytes(b, e)) { id, p -> if (id == 1) warp = parseWarp(p) } }

        return RawImage(
            width = w, height = h, cfa = cfa, data = data, black = black, white = white,
            colorMatrix1 = num(CM1), colorMatrix2 = num(CM2),
            forwardMatrix1 = num(FM1), forwardMatrix2 = num(FM2),
            illuminant1 = num(ILLUM1)?.get(0)?.toInt() ?: 21, illuminant2 = num(ILLUM2)?.get(0)?.toInt() ?: 0,
            asShotNeutral = num(AS_SHOT_NEUTRAL),
            baselineExposure = num(BASELINE_EXPOSURE)?.get(0) ?: 0.0,
            orientation = tags[ORIENTATION]?.let { ints(b, it)[0].toInt() } ?: 1,
            gainMaps = gainMaps, warp = warp,
            exposureTime = num(EXPOSURE_TIME)?.get(0), iso = num(ISO)?.get(0), fNumber = num(F_NUMBER)?.get(0),
        )
    }

    private fun typeSize(type: Int) = when (type) {
        1, 2, 6, 7 -> 1
        3, 8 -> 2
        4, 9, 11, 13 -> 4
        5, 10, 12 -> 8
        else -> 1
    }

    private fun ints(b: ByteBuffer, e: Entry): LongArray = LongArray(e.count) { i ->
        when (e.type) {
            1, 7 -> (b.get(e.valueOffset + i).toLong() and 0xFF)
            6 -> b.get(e.valueOffset + i).toLong()
            3 -> (b.getShort(e.valueOffset + i * 2).toLong() and 0xFFFF)
            8 -> b.getShort(e.valueOffset + i * 2).toLong()
            4, 13 -> (b.getInt(e.valueOffset + i * 4).toLong() and 0xFFFFFFFFL)
            9 -> b.getInt(e.valueOffset + i * 4).toLong()
            else -> nums(b, e)[i].toLong()
        }
    }

    private fun nums(b: ByteBuffer, e: Entry): DoubleArray = DoubleArray(e.count) { i ->
        when (e.type) {
            5 -> {
                val n = b.getInt(e.valueOffset + i * 8).toLong() and 0xFFFFFFFFL
                val d = b.getInt(e.valueOffset + i * 8 + 4).toLong() and 0xFFFFFFFFL
                if (d == 0L) 0.0 else n.toDouble() / d
            }
            10 -> {
                val n = b.getInt(e.valueOffset + i * 8); val d = b.getInt(e.valueOffset + i * 8 + 4)
                if (d == 0) 0.0 else n.toDouble() / d
            }
            11 -> b.getFloat(e.valueOffset + i * 4).toDouble()
            12 -> b.getDouble(e.valueOffset + i * 8)
            else -> ints(b, e)[i].toDouble()
        }
    }

    private fun bytes(b: ByteBuffer, e: Entry) = ByteArray(e.count * typeSize(e.type)) { b.get(e.valueOffset + it) }

    /** DNG opcode lists are always big-endian, whatever the file's byte order. */
    private fun parseOpcodes(list: ByteArray, each: (Int, ByteBuffer) -> Unit) {
        val bb = ByteBuffer.wrap(list).order(ByteOrder.BIG_ENDIAN)
        if (bb.remaining() < 4) return
        val count = bb.getInt()
        repeat(count) {
            if (bb.remaining() < 16) return
            val id = bb.getInt(); bb.getInt() /* version */; bb.getInt() /* flags */
            val size = bb.getInt()
            if (size < 0 || size > bb.remaining()) return
            val params = bb.slice().order(ByteOrder.BIG_ENDIAN)
            params.limit(size)
            each(id, params)
            bb.position(bb.position() + size)
        }
    }

    private fun parseGainMap(p: ByteBuffer): RawImage.GainMap {
        val top = p.getInt(); val left = p.getInt(); p.getInt() /* bottom */; p.getInt() /* right */
        p.getInt() /* plane */; p.getInt() /* planes */
        val rowPitch = p.getInt(); val colPitch = p.getInt()
        val pv = p.getInt(); val ph = p.getInt()
        val sv = p.getDouble(); val sh = p.getDouble(); val ov = p.getDouble(); val oh = p.getDouble()
        val mapPlanes = p.getInt()
        val g = FloatArray(pv * ph)
        for (i in 0 until pv * ph) {
            g[i] = p.getFloat()
            repeat(mapPlanes - 1) { p.getFloat() }
        }
        return RawImage.GainMap(top, left, maxOf(1, rowPitch), maxOf(1, colPitch), pv, ph, sv, sh, ov, oh, g)
    }

    private fun parseWarp(p: ByteBuffer): RawImage.Warp {
        val planes = p.getInt()
        val kr = DoubleArray(4) { p.getDouble() }
        val kt0 = p.getDouble(); val kt1 = p.getDouble()
        // Further planes (if any) repeat the six coefficients; Android writes the same values.
        repeat((planes - 1) * 6) { p.getDouble() }
        val cx = p.getDouble(); val cy = p.getDouble()
        return RawImage.Warp(kr, kt0, kt1, cx, cy)
    }
}
